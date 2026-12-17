package com.kuocai.cdn.relay;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.JwtUtil;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Native marketplace shell. Ordinary extension API calls remain on the original v1 gateway. */
@Controller
public class RelayMarketController {
    private static final String BASE="/plugin-platform/v1/admin/";
    private static final String TOKEN_KEY="kuocai.market.relay.csrf.";
    private static final ObjectMapper JSON=new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final RelayRuntime runtime;
    private final SysUserService users;
    private final RelaySiteBinding binding;

    public RelayMarketController(RelayRuntime runtime,SysUserService users,Environment env,com.kuocai.cdn.plugin.PluginProductPolicy product){
        this.runtime=runtime;this.users=users;this.binding=new RelaySiteBinding(env,product);
    }
    @GetMapping({BASE+"ui",BASE+"app.js",BASE+"style.css"})
    public void page(HttpServletRequest req,HttpServletResponse res)throws IOException{
        serve(req,res,false);
    }
    @RequestMapping(value=BASE+"official-relay",method={RequestMethod.GET,RequestMethod.POST})
    public void relay(HttpServletRequest req,HttpServletResponse res)throws IOException{
        serve(req,res,true);
    }
    private void serve(HttpServletRequest req,HttpServletResponse res,boolean endpoint)throws IOException{
        res.setHeader("Cache-Control","private, no-store");
        res.setHeader("X-Content-Type-Options","nosniff");
        res.setHeader("X-Frame-Options","SAMEORIGIN");
        res.setHeader("Referrer-Policy","no-referrer");
        res.setHeader("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; frame-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'self'");
        try{
            String path=req.getRequestURI().substring(req.getContextPath().length());
            boolean post="POST".equals(req.getMethod());
            require(post||"GET".equals(req.getMethod()),405,"METHOD");
            require(endpoint?path.equals(BASE+"official-relay"):Arrays.asList(BASE+"ui",BASE+"app.js",BASE+"style.css").contains(path),404,"PATH");
            require(!endpoint||req.getQueryString()==null,400,"INPUT");
            Long id=admin(req);
            String host=host(req);
            if(!endpoint){
                runtime.status(host);
                String name=path.substring(BASE.length());
                if("ui".equals(name))name="index.html";
                res.setContentType((name.equals("app.js")?"application/javascript":name.equals("style.css")?"text/css":"text/html")+";charset=UTF-8");
                try(InputStream in=getClass().getResourceAsStream("/kuocai-market/"+name)){
                    if(in==null)throw new RelayRuntime.Rejected(503,"BUNDLE");
                    byte[] buf=new byte[16384];int n;
                    while((n=in.read(buf))!=-1)res.getOutputStream().write(buf,0,n);
                }
                return;
            }
            String csrf=csrf(req,id,host,post);
            if(post){
                origin(req);
                require(req.getContentType()!=null&&"application/json".equalsIgnoreCase(req.getContentType().split(";",2)[0].trim())
                    &&req.getHeader("Content-Encoding")==null,415,"JSON");
                require(req.getContentLengthLong()<=1024,413,"INPUT");
                ByteArrayOutputStream data=new ByteArrayOutputStream();
                byte[] chunk=new byte[1024];int n;
                InputStream input=req.getInputStream();
                while((n=input.read(chunk))!=-1){
                    require(n+data.size()<=1024,413,"INPUT");data.write(chunk,0,n);
                }
                JsonNode command;
                try{command=JSON.readTree(data.toByteArray());}catch(IOException malformed){throw new RelayRuntime.Rejected(400,"INPUT");}
                require(command!=null&&command.isObject()&&command.size()==2&&command.path("action").isTextual()&&command.path("revision").isTextual(),400,"INPUT");
                String action=command.get("action").textValue(),rev=command.get("revision").textValue();
                require(action.matches("install|enable|disable|uninstall")&&rev.matches("0|[0-9a-f-]{36}"),400,"INPUT");
                runtime.preflight(host,rev,action);
                String receipt=null;
                if("install".equals(action)||"enable".equals(action)){
                    receipt=binding.verify(host,id);
                    require(id.equals(admin(req)),403,"ADMIN");
                }
                runtime.change(host,rev,action,receipt);
            }
            Map<String,Object> value=runtime.status(host);
            value.put("csrfToken",csrf);
            value.put("gatewayConfigured",binding.configured());
            value.put("requiresLinkedSite",true);
            json(res,200,value);
        }catch(RelayRuntime.Rejected expected){
            if(!res.isCommitted())json(res,expected.status,Collections.singletonMap("code",expected.code));
        }catch(Exception unavailable){
            if(!res.isCommitted())json(res,503,Collections.singletonMap("code","UNAVAILABLE"));
        }
    }
    private Long admin(HttpServletRequest req){
        Map<String,String> claims=JwtUtil.claimsFormRequest(req);
        String raw=claims==null?null:claims.get("userId");
        require(raw!=null&&raw.matches("[1-9][0-9]{0,18}"),401,"LOGIN");
        Long id;
        try{id=Long.valueOf(raw);}catch(NumberFormatException e){throw new RelayRuntime.Rejected(401,"LOGIN");}
        require(id.equals(req.getAttribute("userId")),401,"LOGIN");
        SysUser actor=users.queryById(id);
        require(actor!=null&&id.equals(actor.getId())&&actor.getRoleId()!=null&&actor.getRoleId().longValue()==1L&&
                Arrays.asList("register_not_certified","certified").contains(actor.getStatus()),403,"ADMIN");
        return id;
    }
    private static String single(HttpServletRequest req,String name){
        Enumeration<String> entries=req.getHeaders(name);
        if(entries==null||!entries.hasMoreElements())return null;
        String value=entries.nextElement();
        require(!entries.hasMoreElements(),400,"INPUT");
        return value;
    }
    private static String host(HttpServletRequest req){
        String header=single(req,"Host");
        require(header!=null&&header.matches("[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?"),403,"SITE");
        String[] parts=header.split(":");
        if(parts.length==2)require(Integer.parseInt(parts[1])>0&&Integer.parseInt(parts[1])<=65535,403,"SITE");
        String value;
        try{value=IDN.toASCII(parts[0],IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);}
        catch(IllegalArgumentException e){throw new RelayRuntime.Rejected(403,"SITE");}
        require(!value.startsWith(".")&&!value.endsWith(".")&&!value.contains(".."),403,"SITE");
        return value;
    }
    private static String csrf(HttpServletRequest req,Long id,String host,boolean post){
        HttpSession session=req.getSession(!post);
        require(session!=null,403,"CSRF");
        String name=TOKEN_KEY+id+"@"+host;
        synchronized(session){
            String value=(String)session.getAttribute(name);
            if(post){
                String given=single(req,"X-CSRF-Token");
                require(value!=null&&given!=null&&MessageDigest.isEqual(value.getBytes(StandardCharsets.UTF_8),given.getBytes(StandardCharsets.UTF_8)),403,"CSRF");
            }else if(value==null){
                value=UUID.randomUUID().toString()+UUID.randomUUID();session.setAttribute(name,value);
            }
            return value;
        }
    }
    private static void origin(HttpServletRequest req){
        String fetch=single(req,"Sec-Fetch-Site"),origin=single(req,"Origin");
        require(fetch==null||"same-origin".equals(fetch),403,"ORIGIN");
        if(origin==null)return; // Non-browser clients still need the session and CSRF token.
        String host=single(req,"Host");
        require(origin.equalsIgnoreCase("https://"+host)||(!req.isSecure()&&origin.equalsIgnoreCase("http://"+host)),403,"ORIGIN");
    }
    private static void json(HttpServletResponse res,int status,Object value)throws IOException{
        res.setStatus(status);res.setContentType("application/json;charset=UTF-8");
        res.getOutputStream().write(JSON.writeValueAsBytes(value));
    }
    private static void require(boolean ok,int status,String code){
        if(!ok)throw new RelayRuntime.Rejected(status,code);
    }
}
