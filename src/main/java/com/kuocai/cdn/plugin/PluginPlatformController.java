package com.kuocai.cdn.plugin;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.service.CdnDomainService;
import com.kuocai.cdn.service.CdnDomainCacheService;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.JwtUtil;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Controller;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.IDN;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Native admin gate for the out-of-process plugin kernel.
 * All identity and product context is derived here, never forwarded from browser input.
 * No uploaded classes, Spring beans or code are loaded into this JVM.
 */
@Controller
public class PluginPlatformController {
    private final Environment environment;
    private final SysUserService users;
    private final CdnDomainService domains;
    private final PluginProductPolicy policy;
    private CdnDomainCacheService cacheService;
    private PluginNativeBroker nativeBroker;
    private com.kuocai.cdn.plugin.message.NativeInboxService nativeInbox;
    private com.kuocai.cdn.plugin.message.NativeInboxBatchService nativeInboxBatch;
    private final Map<String,HostTicket> hostTickets=new ConcurrentHashMap<>();
    private static class HostTicket { final Long actor; final boolean admin; final JSONObject request; final long expires;final PluginNativeBroker.NativeSession session;final String domainScope;
        HostTicket(Long actor,boolean admin,JSONObject request,PluginNativeBroker.NativeSession session,String domainScope){this.actor=actor;this.admin=admin;this.request=request;this.session=session;this.domainScope=domainScope;this.expires=System.currentTimeMillis()+45000;}
    }
    @Autowired public void setCacheService(CdnDomainCacheService service){this.cacheService=service;}
    @Autowired public void setNativeInbox(com.kuocai.cdn.plugin.message.NativeInboxService service){this.nativeInbox=service;}
    @Autowired public void setNativeInboxBatch(com.kuocai.cdn.plugin.message.NativeInboxBatchService service){this.nativeInboxBatch=service;}
    @Autowired public void setNativeBroker(PluginNativeBroker broker){this.nativeBroker=broker;}
    public PluginPlatformController(Environment environment, SysUserService users, CdnDomainService domains, PluginProductPolicy policy) {
        this.environment=environment;this.users=users;this.domains=domains;this.policy=policy;
    }
    /** v1 agent identity is fixed when the local gateway is paired with the market. */
    private void gatewayIdentity(JSONObject context){
        String version=policy.productBuild();
        String build=PluginProductPolicy.gatewayBuild(environment,policy);
        if(!"public".equals(context.getString("principal")))context.put("hostVersion",version);
        context.put("productBuild",build);
    }
    @RequestMapping(value={"/plugin-platform/v1/admin/**","/plugin-platform/v1/view/**"},method={RequestMethod.GET,RequestMethod.POST})
    public void gateway(HttpServletRequest request,HttpServletResponse response) throws Exception {
        response.setHeader("Cache-Control","no-store");
        response.setHeader("X-Content-Type-Options","nosniff");
        try {
            Map<String,String> claims=JwtUtil.claimsFormRequest(request);
            if(claims==null||claims.get("userId")==null){error(response,401,"AUTH_REQUIRED","请先登录");return;}
            Long userId;
            try{userId=Long.valueOf(claims.get("userId"));}catch(Exception e){error(response,401,"AUTH_REQUIRED","登录标识无效");return;}
            SysUser actor=users.queryById(userId);
            String path=request.getRequestURI().substring(request.getContextPath().length());
            boolean admin=actor!=null&&actor.getRoleId()!=null&&actor.getRoleId().longValue()==1L;
            boolean view=path.startsWith("/plugin-platform/v1/view/");
            if(!active(actor)||actor.getRoleId()==null||(!admin&&!view)){error(response,403,"ADMIN_REQUIRED","仅有效站点账号可访问扩展，管理操作需要管理员");return;}
            String token=environment.getProperty("plugin-platform.agent-token","");
            String rawUrl=environment.getProperty("plugin-platform.agent-url","");
            String siteHost=environment.getProperty("plugin-platform.site-host","");
            if(token.length()<32||rawUrl.isEmpty()||siteHost.isEmpty()){error(response,503,"PLUGIN_PLATFORM_UNCONFIGURED","请配置本地插件网关、独立令牌和站点域名");return;}
            URI endpoint=URI.create(rawUrl);
            if(!"http".equals(endpoint.getScheme())||!("127.0.0.1".equals(endpoint.getHost())||"::1".equals(endpoint.getHost()))||endpoint.getUserInfo()!=null||endpoint.getQuery()!=null||endpoint.getFragment()!=null||!(endpoint.getPath().isEmpty()||"/".equals(endpoint.getPath())))throw new IllegalArgumentException("插件网关必须是固定环回地址");
            if(!siteHost.matches("[\\p{L}\\p{N}.-]+")||siteHost.startsWith(".")||siteHost.endsWith("."))throw new IllegalArgumentException("站点域名配置无效");
            siteHost=IDN.toASCII(siteHost).toLowerCase(Locale.ROOT);
            if(!siteHost.equals(canonicalRequestHost(request))){error(response,403,"SITE_HOST_MISMATCH","当前访问域名不是此插件实例配置的站点域名");return;}
            policy.requireValid(siteHost);
            HttpSession session=request.getSession(true);
            String csrf;
            synchronized(session){csrf=(String)session.getAttribute("pluginPlatformCsrf");if(csrf==null){csrf=UUID.randomUUID().toString()+UUID.randomUUID().toString();session.setAttribute("pluginPlatformCsrf",csrf);}}
            if("POST".equals(request.getMethod())){
                String supplied=request.getHeader("X-CSRF-Token");
                if(supplied==null||!MessageDigest.isEqual(csrf.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))){error(response,403,"CSRF_REQUIRED","请求校验失败，请刷新页面");return;}
                if(request.getContentType()==null||!request.getContentType().startsWith("application/json")){error(response,415,"JSON_REQUIRED","请求须为JSON");return;}
            }
            JSONObject context=new JSONObject();
            context.put("actorId",String.valueOf(userId));context.put("admin",admin);
            context.put("edition",policy.edition());gatewayIdentity(context);context.put("host",siteHost);
            context.put("csrfToken",csrf);context.put("csrfVerified",true);
            List<String> actorCapabilities=new ArrayList<>(Arrays.asList("cdn.domain.read","plugin.data.read","plugin.data.write","ui.slot.register","events.subscribe","jobs.schedule","public.content.read"));
            if(admin)actorCapabilities.addAll(Arrays.asList("public.content.publish","ui.presentation.manage"));
            if("true".equals(environment.getProperty("plugin-platform.native-business-enabled"))&&nativeBroker!=null)actorCapabilities.addAll(Arrays.asList("cdn.domain.create","cdn.config.write","cdn.usage.read","provider.upstream.invoke","provider.self-hosted.invoke"));
            if("true".equals(environment.getProperty("plugin-platform.cache-purge-enabled"))&&cacheService!=null)actorCapabilities.add("cdn.cache.purge");
            if(!"channel".equals(policy.edition())&&"true".equals(environment.getProperty("plugin-platform.provider-monitor-enabled")))actorCapabilities.add("provider.direct.invoke");
            if("true".equals(environment.getProperty("plugin-platform.message-inbox-enabled"))&&nativeInbox!=null)actorCapabilities.addAll(Arrays.asList("message.inbox.read","message.inbox.mark-read"));
            if(inboxBatchEnabled())actorCapabilities.addAll(Arrays.asList("message.inbox.bulk-mark-read","message.inbox.mark-all-read","message.inbox.delete","message.inbox.bulk-delete"));
            context.put("actorCapabilities",actorCapabilities);
            context.put("productAllows",true);context.put("routeAllows",true);
            // First bridge is read-only: query the real native domain service, not synthetic usage.
            Map<String,Integer> routeCounts=new TreeMap<>();
            List<CdnDomain> list=admin?domains.queryAll():domains.queryByUserId(userId);
            String domainId=request.getParameter("domainId"),viewName=request.getParameter("view");
            if(viewName!=null&&!Arrays.asList("dashboard","domains","domain","settings","extension").contains(viewName))throw new IllegalArgumentException("页面类型无效");
            if(domainId!=null){List<CdnDomain> filtered=new ArrayList<>();for(CdnDomain domain:list)if(domainId.equals(domainKey(domain)))filtered.add(domain);if(filtered.isEmpty()){error(response,403,"DOMAIN_ACCESS_DENIED","当前账号无权查看此域名");return;}list=filtered;context.put("domainId",domainId);}
            context.put("view",viewName==null?"dashboard":viewName);
            List<JSONObject> safeDomains=new ArrayList<>();
            for(CdnDomain domain:list){JSONObject item=new JSONObject();item.put("id",domainKey(domain));item.put("domain",domain.getDomainName());item.put("route",domain.getRoute());item.put("status",domain.getDomainStatus());safeDomains.add(item);}
            for(CdnDomain domain:list){String route=domain.getRoute()==null?"legacy":domain.getRoute();routeCounts.put(route,routeCounts.getOrDefault(route,0)+1);}
            JSONObject snapshot=new JSONObject();snapshot.put("domainCount",list.size());snapshot.put("routeCounts",routeCounts);snapshot.put("scope",admin?"site-admin":"own-domains");snapshot.put("domains",safeDomains);
            JSONObject headerSnapshot=new JSONObject(snapshot);
            if("POST".equals(request.getMethod())||domainId==null)headerSnapshot.remove("domains");
            context.put("snapshot",headerSnapshot);context.put("routeIds",new ArrayList<>(routeCounts.keySet()));
            if((!path.startsWith("/plugin-platform/v1/admin/")&&!view)||path.contains("\r")||path.contains("\n"))throw new IllegalArgumentException("插件管理路径无效");
            byte[] body=null;String hostTicket=null;
            if("POST".equals(request.getMethod())){
                body=readLimited(request.getInputStream(),20*1024*1024);
                if(path.endsWith("/invoke")){
                    JSONObject submitted=JSONObject.parseObject(new String(body,StandardCharsets.UTF_8));
                    String cap=submitted.getString("capability");
                    if(actorCapabilities.contains(cap)&&(Objects.equals(cap,inboxActionCapability(submitted.getString("action")))||Arrays.asList("cdn.cache.purge","cdn.domain.create","cdn.config.write","cdn.usage.read","provider.upstream.invoke","provider.self-hosted.invoke").contains(cap))){
                        long now=System.currentTimeMillis();hostTickets.entrySet().removeIf(entry->entry.getValue().expires<now);
                        if(hostTickets.size()>1000){error(response,503,"PLUGIN_HOST_BUSY","扩展操作繁忙");return;}
                        PluginNativeBroker.NativeSession nativeSession=("cdn.cache.purge".equals(cap)||cap.startsWith("message.inbox."))?null:PluginNativeBroker.session(request,environment.getProperty("plugin-platform.native-loopback-url",""),siteHost);
                        hostTicket=UUID.randomUUID().toString();hostTickets.put(hostTicket,new HostTicket(userId,admin,submitted,nativeSession,domainId));context.put("hostTicket",hostTicket);
                    }
                }
                // Large trusted business DTOs travel in the authenticated body, never HTTP headers.
                JSONObject forwarded=JSONObject.parseObject(new String(body,StandardCharsets.UTF_8));
                forwarded.put("_kuocaiHostSnapshot",snapshot);context.put("bodySnapshot",true);body=forwarded.toJSONString().getBytes(StandardCharsets.UTF_8);
                if(body.length>20*1024*1024){error(response,413,"HOST_SNAPSHOT_LIMIT","当前域名投影与插件请求总量超限");return;}
            }
            HttpURLConnection connection=openConnection(endpoint.resolve(path+(request.getQueryString()==null?"":"?"+request.getQueryString())));
            try {
                connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(3000);connection.setReadTimeout(40000);
                connection.setRequestMethod(request.getMethod());connection.setRequestProperty("Authorization","Bearer "+token);
                connection.setRequestProperty("X-Kuocai-Context",Base64.getUrlEncoder().withoutPadding().encodeToString(context.toJSONString().getBytes(StandardCharsets.UTF_8)));
                String idempotency=request.getHeader("Idempotency-Key");if(idempotency!=null)connection.setRequestProperty("Idempotency-Key",idempotency);
                if("POST".equals(request.getMethod())){
                    connection.setDoOutput(true);connection.setRequestProperty("Content-Type","application/json");
                    try(OutputStream output=connection.getOutputStream()){output.write(body);}
                }
                int status=connection.getResponseCode();response.setStatus(status);
                for(String name:Arrays.asList("Content-Type","Content-Security-Policy","Referrer-Policy")){String value=connection.getHeaderField(name);if(value!=null)response.setHeader(name,value);}
                InputStream stream=status>=400?connection.getErrorStream():connection.getInputStream();
                if(stream!=null)try(InputStream input=stream){response.getOutputStream().write(readLimited(input,20*1024*1024));}
            }finally{connection.disconnect();if(hostTicket!=null)hostTickets.remove(hostTicket);}
        } catch(IllegalArgumentException exception){error(response,400,"PLUGIN_CONFIG_INVALID","插件配置或请求无效");}
        catch(Exception exception){if(!response.isCommitted())error(response,503,"PLUGIN_GATEWAY_UNAVAILABLE","插件网关暂不可用；原有CDN与计费服务继续由原内核运行");}
    }
    /** Narrow server-to-server broker. Original /api/** login exclusion applies; own loopback/token/ticket authentication is mandatory. */
    @RequestMapping(value="/api/plugin-platform-host/v1/execute",method=RequestMethod.POST)
    public void executeHost(HttpServletRequest request,HttpServletResponse response) throws Exception {
        response.setHeader("Cache-Control","no-store");response.setContentType("application/json;charset=UTF-8");
        String token=environment.getProperty("plugin-platform.agent-token","");String supplied=request.getHeader("Authorization");
        if(!Arrays.asList("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())||token.length()<32||supplied==null||!MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))){error(response,403,"HOST_AUTH_REQUIRED","宿主能力鉴权失败");return;}
        String siteHost=IDN.toASCII(environment.getProperty("plugin-platform.site-host","")).toLowerCase(Locale.ROOT);if(!siteHost.equals(canonicalRequestHost(request))){error(response,403,"SITE_HOST_MISMATCH","宿主域名不匹配");return;}
        policy.requireValid(siteHost);
        JSONObject body;try{body=JSONObject.parseObject(new String(readLimited(request.getInputStream(),32768),StandardCharsets.UTF_8));}catch(Exception e){error(response,400,"HOST_INPUT_INVALID","宿主请求无效");return;}
        HostTicket ticket=hostTickets.remove(body.getString("hostTicket"));
        if(ticket==null||ticket.expires<System.currentTimeMillis()){error(response,403,"HOST_TICKET_INVALID","宿主操作票据失效或已消费");return;}
        SysUser actor=users.queryById(ticket.actor);
        if(!active(actor)||actor.getRoleId()==null||(actor.getRoleId().longValue()==1L)!=ticket.admin){error(response,403,"HOST_ACTOR_CHANGED","操作者权限已变化");return;}
        JSONObject input=body.getJSONObject("input");
        String capability=body.getString("capability"),action=body.getString("action");
        if(!Objects.equals(ticket.request.getString("capability"),capability)||!Objects.equals(ticket.request.getString("action"),action)||!Objects.equals(ticket.request.getString("resource"),body.getString("resource"))||!Objects.equals(ticket.request.getJSONObject("input"),input)||input==null){error(response,403,"HOST_MUTATION_SCOPE","宿主操作与本次原始请求不符");return;}
        if(capability!=null&&capability.startsWith("message.inbox.")){
            if(!"self".equals(body.getString("resource"))||ticket.domainScope!=null){error(response,403,"NATIVE_INBOX_SCOPE","本人消息不接受域名或其它用户范围");return;}
            if(!"true".equals(environment.getProperty("plugin-platform.message-inbox-enabled"))||nativeInbox==null){error(response,503,"NATIVE_INBOX_DISABLED","本人站内消息扩展尚未启用");return;}
            if(!capability.equals(inboxActionCapability(action))){error(response,403,"NATIVE_INBOX_SCOPE","消息能力与动作不符");return;}
            boolean batch=com.kuocai.cdn.plugin.message.NativeInboxBatchService.supports(action);
            if(batch&&!inboxBatchEnabled()){error(response,503,"NATIVE_INBOX_BATCH_DISABLED","本人消息批量操作尚未启用");return;}
            if(input.toJSONString().getBytes(StandardCharsets.UTF_8).length>(batch?16384:4096)){error(response,413,"NATIVE_INBOX_INPUT_LIMIT","消息参数超限");return;}
            try{JSONObject result=batch?nativeInboxBatch.execute(ticket.actor,ticket.admin,action,input):nativeInbox.execute(ticket.actor,ticket.admin,action,input);String json=com.alibaba.fastjson.JSON.toJSONString(result,com.alibaba.fastjson.serializer.SerializerFeature.WriteMapNullValue);if(json.getBytes(StandardCharsets.UTF_8).length>(batch?16384:65536))throw new IllegalStateException("NATIVE_INBOX_OUTPUT_LIMIT");response.getWriter().write(json);}
            catch(com.kuocai.cdn.plugin.message.NativeInboxException e){error(response,e.getStatus(),e.getCode(),e.getMessage());}
            catch(Exception e){error(response,503,"NATIVE_INBOX_UNAVAILABLE","原消息操作未能核实，请重新读取原消息状态");}
            return;
        }
        boolean mutation=Arrays.asList("cdn.cache.purge","cdn.domain.create","cdn.config.write").contains(capability)&&!"domain.prepare".equals(action);
        if(mutation&&!Boolean.TRUE.equals(input.getBoolean("confirmMutation"))){error(response,403,"HOST_MUTATION_SCOPE","须明确确认宿主写操作");return;}
        if(!"cdn.cache.purge".equals(capability)&&(!"true".equals(environment.getProperty("plugin-platform.native-business-enabled"))||nativeBroker==null)){error(response,503,"HOST_CAPABILITY_DISABLED","原生业务扩展尚未启用");return;}
        if("cdn.domain.create".equals(capability)){
            if(!"assigned-routes".equals(body.getString("resource"))||ticket.domainScope!=null){error(response,403,"HOST_RESOURCE_SCOPE","域名创建只能使用账号分配线路");return;}
            executeNative(response,capability,action,input,null,ticket.session);return;
        }
        String domainId=input.getString("domainId");CdnDomain target=null;
        List<CdnDomain> accessible=ticket.admin?domains.queryAll():domains.queryByUserId(ticket.actor);
        for(CdnDomain domain:accessible)if(Objects.equals(domainKey(domain),domainId))target=domain;
        if(target==null||ticket.domainScope!=null&&!ticket.domainScope.equals(domainId)||!("domain:"+domainId).equals(body.getString("resource"))&&!"assigned-routes".equals(body.getString("resource"))){error(response,403,"DOMAIN_ACCESS_DENIED","域名不属于当前操作者或当前页面范围");return;}
        if(!"cdn.cache.purge".equals(capability)){executeNative(response,capability,action,input,target,ticket.session);return;}
        if(!"cache.purge".equals(action)||!"true".equals(environment.getProperty("plugin-platform.cache-purge-enabled"))||cacheService==null){error(response,503,"HOST_CAPABILITY_DISABLED","缓存操作尚未启用");return;}
        String type=input.getString("type");com.alibaba.fastjson.JSONArray urls=input.getJSONArray("urls");
        if(!Arrays.asList("file","directory").contains(type)||urls==null||urls.isEmpty()||urls.size()>20){error(response,400,"HOST_INPUT_INVALID","缓存操作参数无效");return;}
        List<String> checked=new ArrayList<>();
        try{for(Object value:urls){if(!(value instanceof String)||((String)value).length()>2048)throw new IllegalArgumentException();URI url=URI.create((String)value);if(!Arrays.asList("http","https").contains(url.getScheme())||url.getUserInfo()!=null||url.getFragment()!=null||url.getHost()==null||!IDN.toASCII(url.getHost()).equalsIgnoreCase(target.getDomainName()))throw new IllegalArgumentException();checked.add((String)value);}}
        catch(Exception e){error(response,400,"HOST_URL_SCOPE","仅允许当前域名的HTTP/HTTPS缓存地址");return;}
        try{String result=cacheService.purchaseTicket("file".equals(type)?"cache_refresh_url":"cache_refresh_folder",checked,"refresh",type,ticket.actor,null);
            JSONObject answer=new JSONObject();answer.put("submitted",true);answer.put("status",result==null||result.isEmpty()?"ACCEPTED":"PARTIAL_FAILURE");answer.put("domainId",domainId);response.getWriter().write(answer.toJSONString());
        }catch(Exception e){error(response,502,"HOST_OPERATION_UNKNOWN","缓存操作未获得明确完成结果，请核对原缓存任务记录，勿重复提交");}
    }
    private void executeNative(HttpServletResponse response,String cap,String action,JSONObject input,CdnDomain domain,PluginNativeBroker.NativeSession session) throws Exception {
        try{response.getWriter().write(nativeBroker.execute(cap,action,input,domain,session).toJSONString());}
        catch(IllegalArgumentException e){error(response,400,"HOST_INPUT_INVALID","原生参数或实际资源线路不允许此操作");}
        catch(Exception e){error(response,502,"HOST_OPERATION_UNKNOWN","原生业务未返回可核实结果，请查看原业务记录后再决定是否提交");}
    }
    private static boolean active(SysUser actor){return actor!=null&&!Arrays.asList("banned","cancellation").contains(actor.getStatus());}
    private boolean inboxBatchEnabled(){return nativeInbox!=null&&nativeInboxBatch!=null&&"true".equals(environment.getProperty("plugin-platform.message-inbox-enabled"))&&"true".equals(environment.getProperty("plugin-platform.message-inbox-batch-enabled"));}
    private static String inboxActionCapability(String action){
        if(action==null)return null;
        switch(action){
            case "inbox.list":case "inbox.get":return "message.inbox.read";
            case "inbox.mark-read":return "message.inbox.mark-read";
            case "inbox.mark-read-batch":return "message.inbox.bulk-mark-read";
            case "inbox.delete":return "message.inbox.delete";
            case "inbox.delete-batch":return "message.inbox.bulk-delete";
            case "inbox.read-all.prepare":case "inbox.read-all.step":case "inbox.read-all.state":case "inbox.read-all.cancel":return "message.inbox.mark-all-read";
            default:return null;
        }
    }
    /** Anonymous path has its own principal: no session creation, cookies, actor data or CSRF context. */
    @RequestMapping(value="/plugin-platform/v1/public/**",method=RequestMethod.GET)
    public void publicGateway(HttpServletRequest request,HttpServletResponse response) throws Exception {
        response.setHeader("Cache-Control","no-store");response.setHeader("X-Content-Type-Options","nosniff");
        try{
            String token=environment.getProperty("plugin-platform.agent-token",""),raw=environment.getProperty("plugin-platform.agent-url",""),host=IDN.toASCII(environment.getProperty("plugin-platform.site-host","")).toLowerCase(Locale.ROOT);
            URI endpoint=URI.create(raw);if(token.length()<32||!"http".equals(endpoint.getScheme())||!Arrays.asList("127.0.0.1","::1").contains(endpoint.getHost())||endpoint.getUserInfo()!=null||endpoint.getQuery()!=null||endpoint.getFragment()!=null||!(endpoint.getPath().isEmpty()||"/".equals(endpoint.getPath())))throw new IllegalArgumentException();
            if(!host.equals(canonicalRequestHost(request))){error(response,403,"SITE_HOST_MISMATCH","公开扩展站点域名不匹配");return;}policy.requireValid(host);
            String path=request.getRequestURI().substring(request.getContextPath().length());if(!path.startsWith("/plugin-platform/v1/public/")||!"GET".equals(request.getMethod())){error(response,405,"PUBLIC_READ_ONLY","公开扩展只允许GET");return;}
            JSONObject context=new JSONObject();context.put("principal","public");context.put("host",host);context.put("edition",policy.edition());gatewayIdentity(context);context.put("productAllows",true);context.put("routeAllows",false);
            HttpURLConnection connection=openConnection(endpoint.resolve(path+(request.getQueryString()==null?"":"?"+request.getQueryString())));
            try{connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(3000);connection.setReadTimeout(10000);connection.setRequestMethod("GET");connection.setRequestProperty("Authorization","Bearer "+token);connection.setRequestProperty("X-Kuocai-Context",Base64.getUrlEncoder().withoutPadding().encodeToString(context.toJSONString().getBytes(StandardCharsets.UTF_8)));
                int status=connection.getResponseCode();response.setStatus(status);for(String name:Arrays.asList("Content-Type","Content-Security-Policy","Referrer-Policy")){String value=connection.getHeaderField(name);if(value!=null)response.setHeader(name,value);}InputStream stream=status>=400?connection.getErrorStream():connection.getInputStream();if(stream!=null)try(InputStream input=stream){response.getOutputStream().write(readLimited(input,20*1024*1024));}
            }finally{connection.disconnect();}
        }catch(IllegalArgumentException e){error(response,400,"PLUGIN_CONFIG_INVALID","公开扩展配置无效");}catch(Exception e){if(!response.isCommitted())error(response,503,"PUBLIC_UNAVAILABLE","公开扩展暂不可用，请使用内置页面");}
    }
    /** Short-lived grants are stored by the kernel. Every dispatch resolves current native role and domain scope here. */
    @RequestMapping(value="/api/plugin-platform-host/v1/background-context",method=RequestMethod.POST)
    public void backgroundContext(HttpServletRequest request,HttpServletResponse response) throws Exception {
        response.setHeader("Cache-Control","no-store");response.setContentType("application/json;charset=UTF-8");
        String token=environment.getProperty("plugin-platform.agent-token",""),supplied=request.getHeader("Authorization");
        if(!Arrays.asList("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())||token.length()<32||supplied==null||!MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))){error(response,403,"HOST_AUTH_REQUIRED","后台权限复核鉴权失败");return;}
        if(!"true".equals(environment.getProperty("plugin-platform.background-enabled"))){error(response,503,"BACKGROUND_DISABLED","后台授权执行尚未启用");return;}
        String host=IDN.toASCII(environment.getProperty("plugin-platform.site-host","")).toLowerCase(Locale.ROOT);if(!host.equals(canonicalRequestHost(request))){error(response,403,"SITE_HOST_MISMATCH","宿主域名不匹配");return;}policy.requireValid(host);
        JSONObject input;try{input=JSONObject.parseObject(new String(readLimited(request.getInputStream(),4096),StandardCharsets.UTF_8));}catch(Exception e){error(response,400,"HOST_INPUT_INVALID","后台上下文参数无效");return;}
        if(input==null||input.getString("actorId")==null||!input.getString("actorId").matches("[1-9][0-9]{0,17}")||!(input.get("admin") instanceof Boolean)||input.getString("backgroundGrantId")==null){error(response,400,"HOST_INPUT_INVALID","后台上下文参数无效");return;}
        Long actorId=Long.valueOf(input.getString("actorId"));SysUser actor=users.queryById(actorId);boolean admin=actor!=null&&actor.getRoleId()!=null&&actor.getRoleId().longValue()==1L;
        if(!active(actor)||actor.getRoleId()==null||admin!=input.getBooleanValue("admin")){error(response,403,"BACKGROUND_ACTOR_CHANGED","后台操作者账号或角色已变化");return;}
        List<CdnDomain> accessible=admin?domains.queryAll():domains.queryByUserId(actorId);List<JSONObject> safe=new ArrayList<>();Set<String> routeIds=new TreeSet<>();
        if(nativeBroker==null){error(response,503,"BACKGROUND_DISABLED","原生后台权限适配器不可用");return;}
        for(CdnDomain domain:accessible){if(!nativeBroker.mayRead(domain))continue;JSONObject item=new JSONObject();item.put("id",domainKey(domain));item.put("domain",domain.getDomainName());item.put("route",domain.getRoute());item.put("status",domain.getDomainStatus());safe.add(item);if(domain.getRoute()!=null)routeIds.add(domain.getRoute());}
        JSONObject snapshot=new JSONObject();snapshot.put("domains",safe);snapshot.put("domainCount",safe.size());snapshot.put("scope",admin?"site-admin":"own-domains");
        JSONObject context=new JSONObject();context.put("actorId",String.valueOf(actorId));context.put("admin",admin);context.put("productAllows",true);context.put("routeAllows",true);context.put("actorCapabilities",Arrays.asList("cdn.domain.read","plugin.data.read","plugin.data.write","events.subscribe","jobs.schedule"));context.put("snapshot",snapshot);context.put("routeIds",routeIds);response.getWriter().write(context.toJSONString());
    }
    private static String domainKey(CdnDomain domain){return domain.getId()!=null?String.valueOf(domain.getId()):domain.getDomainId();}
    protected HttpURLConnection openConnection(URI endpoint) throws Exception {return (HttpURLConnection)endpoint.toURL().openConnection();}
    static String canonicalRequestHost(HttpServletRequest request) {
        String raw=request.getHeader("Host");if(raw==null)raw=request.getServerName();
        if(raw==null||raw.length()>260||!raw.matches("[\\p{L}\\p{N}.:-]+"))throw new IllegalArgumentException("Host无效");
        String[] parts=raw.split(":",-1);if(parts.length>2)throw new IllegalArgumentException("Host无效");
        if(parts.length==2&&(!parts[1].matches("[0-9]{1,5}")||Integer.parseInt(parts[1])>65535))throw new IllegalArgumentException("端口无效");
        String host=parts[0];if(host.endsWith("."))host=host.substring(0,host.length()-1);
        return IDN.toASCII(host).toLowerCase(Locale.ROOT);
    }
    static byte[] readLimited(InputStream input,int maximum) throws Exception {
        ByteArrayOutputStream output=new ByteArrayOutputStream();byte[] chunk=new byte[8192];int count;
        while((count=input.read(chunk))!=-1){if(output.size()+count>maximum)throw new IllegalArgumentException("响应超限");output.write(chunk,0,count);}return output.toByteArray();
    }
    static void error(HttpServletResponse response,int status,String code,String message) throws Exception {
        response.setStatus(status);response.setContentType("application/json;charset=utf-8");
        JSONObject body=new JSONObject();body.put("code",code);body.put("message",message);response.getWriter().write(body.toJSONString());
    }
}
