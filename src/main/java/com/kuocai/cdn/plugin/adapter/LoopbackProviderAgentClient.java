package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Fixed loopback only. No browser actor header, network URL or secret comes from a package. */
@Component
public class LoopbackProviderAgentClient implements ProviderAgentClient {
    private final Environment env;
    public LoopbackProviderAgentClient(Environment env){this.env=env;}
    public boolean enabled(){return "true".equals(env.getProperty("plugin-platform.dynamic-providers-enabled"));}
    @Override public List<ResolvedRoute> registrations(){
        if(!enabled())return Collections.emptyList();
        JSONObject result=exchange("GET","/plugin-platform/v1/native/providers",null);
        if(!"1.1".equals(result.getString("schemaVersion")))throw new IllegalArgumentException("Provider registry version mismatch");
        JSONArray entries=result.getJSONArray("providers"); if(entries==null||entries.size()>64)throw new IllegalArgumentException("Provider registry limit");
        List<ResolvedRoute> routes=new ArrayList<>();Set<String> ids=new HashSet<>();
        for(Object entry:entries){ResolvedRoute route=new ResolvedRoute((JSONObject)entry);if(!ids.add(route.routeId))throw new IllegalArgumentException("Duplicate provider route");routes.add(route);}return routes;
    }
    @Override public JSONObject invoke(JSONObject request){if(!enabled())throw new IllegalArgumentException("Dynamic providers disabled");return exchange("POST","/plugin-platform/v1/native/provider-invoke",request);}
    private JSONObject exchange(String method,String path,JSONObject body){
        HttpURLConnection c=null;
        try{
            URI base=URI.create(env.getProperty("plugin-platform.agent-url",""));
            String token=env.getProperty("plugin-platform.agent-token","");
            if(!"http".equals(base.getScheme())||!("127.0.0.1".equals(base.getHost())||"::1".equals(base.getHost())||"[::1]".equals(base.getHost()))||base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null||!(base.getPath().isEmpty()||"/".equals(base.getPath()))||token.length()<32)throw new IllegalArgumentException("Trusted loopback provider configuration required");
            c=(HttpURLConnection)base.resolve(path).toURL().openConnection();c.setInstanceFollowRedirects(false);c.setConnectTimeout(3000);c.setReadTimeout(40000);c.setRequestMethod(method);c.setRequestProperty("Authorization","Bearer "+token);c.setRequestProperty("X-KC-Native-Producer","java-provider-v1");
            if(body!=null){byte[] bytes=body.toJSONString().getBytes(StandardCharsets.UTF_8);if(bytes.length>262144)throw new IllegalArgumentException("Provider request limit");c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");try(OutputStream out=c.getOutputStream()){out.write(bytes);}}
            if(c.getResponseCode()!=200)throw new IllegalArgumentException("Provider agent rejected request; reconciliation required (HTTP "+c.getResponseCode()+")");
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();try(InputStream in=c.getInputStream()){byte[] block=new byte[4096];int n;while((n=in.read(block))!=-1){if(bytes.size()+n>262144)throw new IllegalArgumentException("Provider response limit");bytes.write(block,0,n);}}
            return JSON.parseObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
        }catch(IOException e){throw new IllegalArgumentException("Provider source unavailable; reconciliation required",e);}finally{if(c!=null)c.disconnect();}
    }
}
