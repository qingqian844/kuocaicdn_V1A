package com.kuocai.cdn.plugin.adapter;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import javax.servlet.http.HttpServletRequest;
import java.io.*;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Independent authenticated loopback endpoint, never a plugin capability. */
@RestController
public class ProviderCertificateHostController {
    private final Environment env;private final PluginProductPolicy product;private final ProviderCertificateOwner owner;
    public ProviderCertificateHostController(Environment env,PluginProductPolicy product,ProviderCertificateOwner owner){this.env=env;this.product=product;this.owner=owner;}
    @PostMapping("/api/plugin-platform-host/v1/provider-certificate/resolve")
    public JSONObject resolve(HttpServletRequest request)throws IOException{
        try{
            String token=env.getProperty("plugin-platform.agent-token",""),auth=request.getHeader("Authorization");
            if(!env.getProperty("plugin-platform.dynamic-providers-enabled",Boolean.class,false)||!Arrays.asList("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())||token.length()<32||auth==null||!MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),auth.getBytes(StandardCharsets.UTF_8)))throw new IllegalArgumentException();
            String host=IDN.toASCII(env.getProperty("plugin-platform.site-host","")).toLowerCase(Locale.ROOT);if(host.isEmpty()||!host.equalsIgnoreCase(request.getServerName()))throw new IllegalArgumentException();product.requireValid(host);
            if(request.getContentType()==null||!request.getContentType().startsWith("application/json"))throw new IllegalArgumentException();
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] block=new byte[1024];try(InputStream in=request.getInputStream()){int n;while((n=in.read(block))!=-1){if(bytes.size()+n>16384)throw new IllegalArgumentException();bytes.write(block,0,n);}}
            return owner.resolve(JSONObject.parseObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8)));
        }catch(RuntimeException failure){throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Certificate host authorization denied");}
    }
}
