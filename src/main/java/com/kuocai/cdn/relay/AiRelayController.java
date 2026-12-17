package com.kuocai.cdn.relay;

import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.entity.SysUserAccount;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import com.kuocai.cdn.service.SysUserAccountService;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.JedisUtil;
import com.kuocai.cdn.util.JwtUtil;
import org.springframework.stereotype.Controller;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.*;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/** Optional first-party Spring MVC bridge. No balance updates, order creation or SQL. */
@Controller
public class AiRelayController {
    private static final String UI="/ai-relay", API="/api/ai-relay";
    private static final Pattern CALL=Pattern.compile("/v1/(chat/completions|responses|embeddings|images/generations|messages)|/mj/submit/(imagine|change)");
    private static final Pattern READ=Pattern.compile("/v1/(models|usage)|/mj/task/[A-Za-z0-9_-]{12,64}/fetch");
    private static final Pattern BEARER=Pattern.compile("Bearer sk-kc-[A-Za-z0-9_-]{43}");
    private static final int MAX_REQUEST=4*1024*1024;
    private final RelayRuntime runtime;
    private final PluginProductPolicy product;
    private final SysUserService users;
    private final SysUserAccountService accounts;
    // Work is bounded. No model calls or native writes are performed by the scheduled pass.
    @Scheduled(initialDelay=15000L, fixedDelay=10000L)
    public void checkDrawings() {
        try {
            RelayWorker peer=runtime.current();
            if(peer==null)return;
            product.requireValid(peer.site);
            HttpURLConnection list=peer.connect("/internal/due",false);
            String due;
            try {
                list.setConnectTimeout(600);list.setReadTimeout(1100);
                if (list.getResponseCode()!=200) return;
                try(InputStream in=list.getInputStream()){due=new String(read(in,512),StandardCharsets.US_ASCII);}
            } finally {list.disconnect();}
            if(due.isEmpty())return;
            String[] rows=due.split(",");
            if (rows.length>12)return;
            List<String> allowed=new ArrayList<>();
            for (String row:rows) {
                if(!row.matches("[1-9][0-9]{0,18}"))continue;
                Long id=Long.valueOf(row);
                SysUser current=users.queryById(id);
                if(active(current,id) && !isBanned(id))allowed.add(row);
            }
            if (allowed.isEmpty())return;
            if(peer!=runtime.current())return;
            HttpURLConnection probe=peer.connect("/internal/follow",true);
            try {
                probe.setConnectTimeout(600);probe.setReadTimeout(1100);
                probe.setRequestProperty("X-KC-Owners",String.join(",",allowed));
                probe.setDoOutput(true);probe.setFixedLengthStreamingMode(0);
                probe.getOutputStream().close();
                probe.getResponseCode();
            } finally { probe.disconnect(); }
        } catch(Exception unavailable) {
            // The service may be restarting. Never execute a new submission as a retry.
        }
    }
    private static boolean active(SysUser user,Long id) {
        return user!=null && id.equals(user.getId()) && user.getRoleId()!=null
           && Arrays.asList("register_not_certified","certified").contains(user.getStatus());
    }
    private final Semaphore lanes=new Semaphore(32,true);

    public AiRelayController(RelayRuntime runtime, SysUserService users, SysUserAccountService accounts, PluginProductPolicy policy) {
        this.users=users;
        this.accounts=accounts;
        this.product=policy;
        this.runtime=runtime;
    }

    @RequestMapping(value={UI+"/state", UI+"/manage", API+"/**"}, method={RequestMethod.GET,RequestMethod.POST})
    public void relay(HttpServletRequest req,HttpServletResponse res) throws IOException {
        res.setHeader("Cache-Control","no-store, private");
        res.setHeader("X-Content-Type-Options","nosniff");
        res.setHeader("X-Frame-Options","SAMEORIGIN");
        res.setHeader("Referrer-Policy","no-referrer");
        res.setHeader("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'self'; base-uri 'none'; form-action 'self'");
        if (!lanes.tryAcquire()) { reject(res,429,"relay_busy");return; }
        try {
            handle(req,res);
        } catch (Fault f) {
            if (!res.isCommitted()) reject(res,f.status,f.code);
        } catch (Exception ex) {
            if (res.isCommitted()) throw new IOException("中转响应中断");
            reject(res,503,"relay_unavailable");
        } finally {lanes.release();}
    }

    private RelayWorker requireSite(HttpServletRequest req) {
        RelayWorker peer=runtime.current();
        require(peer!=null,404,"not_found");
        String site=peer.site;
        String host=single(req,"Host");
        require(host!=null && host.toLowerCase(Locale.ROOT).matches(Pattern.quote(site)+"(?::[0-9]{1,5})?"),403,"site_mismatch");
        try { product.requireValid(site); } catch (Exception invalid){throw new Fault(403,"license_required");}
        return peer;
    }
    private Long requireLogin(HttpServletRequest req) {
        Map<String,String> claims=JwtUtil.claimsFormRequest(req);
        require(claims!=null && claims.get("userId")!=null && claims.get("userId").matches("[1-9][0-9]{0,18}"),401,"login_required");
        Long id=Long.valueOf(claims.get("userId"));
        require(id.equals(req.getAttribute("userId")),401,"login_required");
        return id;
    }
    // Only the native dashboard controller can render HTML. Recheck the cached
    // role against the current account before rendering privileged menu entries.
    boolean allowPage(HttpServletRequest req,HttpServletResponse res,Long cachedId,String cachedRole) throws IOException {
        try {
            requireSite(req);
            Long id=requireLogin(req);
            require(id.equals(cachedId),401,"login_required");
            SysUser user=users.queryById(id);
            require(active(user,id),403,"user_unavailable");
            require((user.getRoleId().longValue()==1L?"admin":"user").equals(cachedRole),403,"role_changed");
            return true;
        } catch(Fault f) {
            res.sendError(f.status);
        } catch(Exception e) {
            res.sendError(503);
        }
        return false;
    }

    private void handle(HttpServletRequest req,HttpServletResponse res) throws Exception {
        RelayWorker peer=requireSite(req);
        String uri=req.getRequestURI().substring(req.getContextPath().length());
        boolean post="POST".equals(req.getMethod());
        require("GET".equals(req.getMethod())||post,405,"method_not_allowed");
        boolean api=uri.startsWith(API+"/");
        String path=api?uri.substring(API.length()):uri;
        require(req.getQueryString()==null || req.getQueryString().isEmpty(),400,"unexpected_query");
        String auth=null;
        Long id;
        if (api) {
            require((post?CALL:READ).matcher(path).matches(),404,"not_found");
            auth=single(req,"Authorization");
            String alternate=single(req,"x-api-key");
            if (alternate!=null && path.equals("/v1/messages") && auth==null) auth="Bearer "+alternate;
            require(auth!=null && BEARER.matcher(auth).matches(),401,"invalid_api_key");
            id=resolveToken(peer,auth);
        } else {
            require(path.equals(UI+(post?"/manage":"/state")),404,"not_found");
            id=requireLogin(req);
            String csrf=csrf(req.getSession(true));
            if (post) {
                String got=single(req,"X-CSRF-Token");
                require(got!=null&&equal(csrf,got),403,"csrf_required");
            } else if (path.equals(UI+"/state")) res.setHeader("X-CSRF-Token",csrf);
        }
        SysUser user=users.queryById(id);
        require(active(user,id),403,"user_unavailable");
        if (api) require(!isBanned(id),403,"user_unavailable");
        boolean admin=user.getRoleId().longValue()==1L;
        String balance="unavailable";
        if (api||post||path.equals(UI+"/state")) {
            // Native account_balance is DECIMAL(20,6). Keep its precision and never use bonus/credits.
            SysUserAccount account=accounts.getSysUserAccountByUserId(id);
            if (account!=null && id.equals(account.getUserId()) && account.getAccountBalance()!=null) {
                BigDecimal value=account.getAccountBalance().setScale(6,java.math.RoundingMode.UNNECESSARY);
                require(value.precision()<=20,503,"account_out_of_range");
                balance=value.toPlainString();
            }
        }
        byte[] body=null;
        if (post) {
            require(req.getContentType()!=null && req.getContentType().split(";")[0].trim().equalsIgnoreCase("application/json")
                    && req.getHeader("Content-Encoding")==null,415,"json_required");
            int max=api?MAX_REQUEST:64*1024;
            require(req.getContentLengthLong()<=max,413,"request_too_large");
            body=read(req.getInputStream(),max);
        }
        require(peer==runtime.current(),503,"relay_unavailable");
        HttpURLConnection c=peer.connect(path,post);
        try {
            c.setRequestProperty("X-KC-Actor",id.toString());
            c.setRequestProperty("X-KC-Admin",admin?"1":"0");
            c.setRequestProperty("X-KC-Balance",balance);
            if (api) c.setRequestProperty("Authorization",auth);
            String key=single(req,"Idempotency-Key");
            if (key!=null) {
                require(key.matches("[a-zA-Z0-9_.:-]{1,96}"),400,"invalid_idempotency_key");
                c.setRequestProperty("Idempotency-Key",key);
            }
            if (post) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type","application/json");
                c.setFixedLengthStreamingMode(body.length);
                try(OutputStream out=c.getOutputStream()){out.write(body);}
            }
            int status=c.getResponseCode();
            require(status>=200 && status<=599 && (status<300||status>=400),502,"relay_error");
            String type=c.getContentType();
            require(type!=null,502,"invalid_relay_response");
            String base=type.split(";")[0].trim();
            boolean stream="text/event-stream".equals(base);
            require("application/json".equals(base)||(api && post && stream),502,"invalid_relay_response");
            res.setStatus(status);
            res.setContentType(base+";charset=UTF-8");
            for(String header:Arrays.asList("X-Request-Id","Retry-After","X-Kuocai-Settlement")) {
                String v=c.getHeaderField(header);
                if (v!=null&&v.matches("[A-Za-z0-9_-]{1,96}")) res.setHeader(header,v);
            }
            if(stream) res.setHeader("X-Accel-Buffering","no");
            try (InputStream input=status>=400?c.getErrorStream():c.getInputStream()) {
                if (input==null) return;
                OutputStream out=res.getOutputStream();
                byte[] chunk=new byte[16384];
                int length;
                while ((length=input.read(chunk))!=-1) {
                    out.write(chunk,0,length);
                    if (stream) out.flush();
                }
                out.flush();
            }
        } finally {c.disconnect();}
    }

    protected boolean isBanned(Long id) {return JedisUtil.exists("banned:"+id);}
    private Long resolveToken(RelayWorker peer,String auth) throws Exception {
        HttpURLConnection c=peer.connect("/internal/owner",false);
        try {
            c.setReadTimeout(4000);
            c.setRequestProperty("Authorization",auth);
            int status=c.getResponseCode();
            require(status!=401,401,"invalid_api_key");
            require(status==200,503,"token_lookup_unavailable");
            String number;
            try(InputStream in=c.getInputStream()){number=new String(read(in,24),StandardCharsets.US_ASCII);}
            require(number.matches("[1-9][0-9]{0,18}"),502,"invalid_account");
            return Long.valueOf(number);
        } finally {c.disconnect();}
    }
    private static String single(HttpServletRequest req,String header){
        Enumeration<String> values=req.getHeaders(header);
        if (values==null||!values.hasMoreElements()) return null;
        String v=values.nextElement();
        require(!values.hasMoreElements(),400,"duplicate_header");
        return v;
    }
    private static String csrf(HttpSession session) {
        synchronized(session) {
            String slot="kuocai.relay.csrf";
            String value=(String)session.getAttribute(slot);
            if (value==null) {value=UUID.randomUUID().toString()+UUID.randomUUID();session.setAttribute(slot,value);}
            return value;
        }
    }
    private static boolean equal(String one,String two) {
        return MessageDigest.isEqual(one.getBytes(StandardCharsets.UTF_8),two.getBytes(StandardCharsets.UTF_8));
    }
    private static byte[] read(InputStream in,int max) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        byte[] chunk=new byte[8192];
        int len;
        while((len=in.read(chunk))>=0) {
            require(bytes.size()+len<=max,413,"request_too_large");
            bytes.write(chunk,0,len);
        }
        return bytes.toByteArray();
    }
    private static void require(boolean value,int status,String code) {
        if (!value) throw new Fault(status,code);
    }
    private static final class Fault extends RuntimeException {
        final int status;final String code;
        Fault(int status,String code){this.status=status;this.code=code;}
    }
    private static void reject(HttpServletResponse res,int status,String code) throws IOException {
        res.resetBuffer();
        res.setStatus(status);res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write("{\"error\":{\"message\":\""+code+"\",\"type\":\"relay_error\",\"code\":\""+code+"\"}}");
    }
}
