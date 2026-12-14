package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import javax.servlet.http.HttpServletRequest;
import java.io.*;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Private host bridge; trusted agent admin surface must supply its authenticated actor, never package input. */
@RestController
public class ProviderHostController {
    private final Environment env;private final PluginProductPolicy product;private final ProviderRegistry registry;private final ProviderBindingStore store;private final SysUserService users;
    public ProviderHostController(Environment env,PluginProductPolicy product,ProviderRegistry registry,ProviderBindingStore store,SysUserService users){this.env=env;this.product=product;this.registry=registry;this.store=store;this.users=users;}
    @PostMapping("/api/plugin-platform-host/v1/provider-resource-refs") public JSONObject refs(HttpServletRequest request)throws IOException{JSONObject body=auth(request);return store.refs(body.getString("routeId"));}
    @PostMapping("/api/plugin-platform-host/v1/provider-accounts/list") public JSONObject accounts(HttpServletRequest request)throws IOException{JSONObject body=auth(request);admin(body);JSONObject out=new JSONObject();out.put("accounts",store.accounts());return out;}
    @PostMapping("/api/plugin-platform-host/v1/provider-accounts/configure") public JSONObject configure(HttpServletRequest request)throws IOException{JSONObject body=auth(request);Long actor=admin(body);String route=body.getString("routeId");ResolvedRoute r=registry.resolve(route);r.require("domain.create");return "direct".equals(r.connectorKind)?store.configure(actor,route,body.getString("credentialRef")):registry.configureAccount(actor,r,body.getString("credentialRef"));}
    @PostMapping("/api/plugin-platform-host/v1/provider-accounts/bind") public JSONObject bind(HttpServletRequest request)throws IOException{JSONObject body=auth(request);admin(body);Long target=body.getLong("userId");SysUser user=users.queryById(target);if(!active(user))throw denied("Target user unavailable");ResolvedRoute route=registry.resolve(body.getString("routeId"));route.require("domain.create");registry.requireAccount(route,target,body.getLong("accountId"));store.bind(target,body.getString("routeId"),body.getLong("accountId"));if(Boolean.TRUE.equals(body.getBoolean("setDefaultRoute"))){user.setRoute(body.getString("routeId"));users.save(user);}JSONObject out=new JSONObject();out.put("bound",true);return out;}
    @PostMapping("/api/plugin-platform-host/v1/provider-accounts/unbind")
    @org.springframework.transaction.annotation.Transactional(rollbackFor=Exception.class)
    public JSONObject unbind(HttpServletRequest request)throws IOException{
        JSONObject body=auth(request);admin(body);Long id=body.getLong("userId");SysUser user=users.queryById(id);if(!active(user))throw denied("Target user unavailable");String route=body.getString("routeId");
        if(route!=null&&route.equals(user.getRoute())){String fallback=body.getString("fallbackRoute");if(fallback==null||fallback.equals(route))throw denied("Explicit authorized fallback route required");com.kuocai.cdn.service.factory.CdnPlatformFactory.getCdnPlatform(fallback);if(ResolvedRoute.isPlugin(fallback))store.userAccount(id,fallback);user.setRoute(fallback);users.save(user);}
        store.unbind(id,route);JSONObject result=new JSONObject();result.put("unbound",true);return result;
    }
    private Long admin(JSONObject body){Long id=body.getLong("actorId");if(id==null)throw denied("Authenticated actor required");SysUser actor=users.queryById(id);if(!active(actor)||actor.getRoleId()==null||actor.getRoleId()!=1L)throw denied("Current native administrator required");return id;}
    private static boolean active(SysUser user){return user!=null&&!Arrays.asList("banned","cancellation").contains(user.getStatus());}
    private JSONObject auth(HttpServletRequest request)throws IOException{
        String token=env.getProperty("plugin-platform.agent-token","");String header=request.getHeader("Authorization");
        if(!"true".equals(env.getProperty("plugin-platform.dynamic-providers-enabled"))||!Arrays.asList("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())||token.length()<32||header==null||!MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),header.getBytes(StandardCharsets.UTF_8)))throw denied("Trusted host bridge authentication required");
        String host=IDN.toASCII(env.getProperty("plugin-platform.site-host","")).toLowerCase(Locale.ROOT);
        if(host.isEmpty()||!host.equalsIgnoreCase(request.getServerName()))throw denied("Native site host mismatch");product.requireValid(host);
        if(request.getContentType()==null||!request.getContentType().startsWith("application/json"))throw denied("JSON required");
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();byte[] block=new byte[1024];int n;try(InputStream in=request.getInputStream()){while((n=in.read(block))!=-1){if(buffer.size()+n>16384)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Host input limit");buffer.write(block,0,n);}}
        JSONObject body=JSONObject.parseObject(new String(buffer.toByteArray(),StandardCharsets.UTF_8));if(body==null)throw denied("Host input required");return body;
    }
    private static ResponseStatusException denied(String reason){return new ResponseStatusException(HttpStatus.FORBIDDEN,reason);}
}
