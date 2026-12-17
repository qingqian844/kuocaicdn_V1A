package com.kuocai.cdn.relay;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import org.springframework.core.env.Environment;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Uses the installed v1 agent. Neither a browser claim nor the local site ID is proof.
 * The agent signs GET /sites/purchases with its machine key. The center authenticates
 * that exact machine, checks the active site and its revision even on a cached token.
 * This free bundled module requires association only, never a checkout or paid order. */
final class RelaySiteBinding {
    private static final ObjectMapper JSON=new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Environment env;
    private final PluginProductPolicy product;
    RelaySiteBinding(Environment env,PluginProductPolicy product){this.env=env;this.product=product;}

    boolean configured(){
        return !env.getProperty("plugin-platform.agent-url","").isEmpty()&&
               !env.getProperty("plugin-platform.site-host","").isEmpty()&&
               env.getProperty("plugin-platform.agent-token","").length()>=32;
    }
    String verify(String host,Long actor){
        if(!configured())throw new RelayRuntime.Rejected(409,"LINK_REQUIRED");
        try{
            if(!host.equalsIgnoreCase(IDN.toASCII(env.getProperty("plugin-platform.site-host",""))))
                throw new RelayRuntime.Rejected(403,"SITE");
            URI endpoint=URI.create(env.getProperty("plugin-platform.agent-url",""));
            if(!"http".equals(endpoint.getScheme())||!Arrays.asList("127.0.0.1","[::1]","::1").contains(endpoint.getHost())
               ||endpoint.getUserInfo()!=null||endpoint.getQuery()!=null||endpoint.getFragment()!=null
               ||!Arrays.asList("","/").contains(endpoint.getPath()))throw new RelayRuntime.Rejected(503,"GATEWAY");
            String abi=PluginProductPolicy.gatewayBuild(env,product);
            Map<String,Object> context=new LinkedHashMap<>();
            context.put("host",host);context.put("actorId",actor.toString());context.put("admin",true);
            context.put("edition",product.edition());context.put("productBuild",abi);context.put("hostVersion",product.productBuild());
            context.put("productAllows",true);context.put("routeAllows",false);
            String header=Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(context));
            JsonNode before=read(endpoint,header,"identity",16384);
            if(!before.path("configured").asBoolean(false)||!before.path("siteId").isTextual())
                throw new RelayRuntime.Rejected(409,"LINK_REQUIRED");
            String id=before.path("siteId").asText(),key=before.path("keyThumbprint").asText();
            if(!id.matches("site_[a-zA-Z0-9_-]{8,100}")||!key.matches("[0-9a-f]{64}")||
               !host.equals(before.path("canonicalHost").asText())||!product.edition().equals(before.path("edition").asText())||
               !abi.equals(before.path("productBuild").asText())||!"https://license.kuocai.net".equals(before.path("marketUrl").asText()))
                throw new RelayRuntime.Rejected(403,"LINK_MISMATCH");
            JsonNode live=read(endpoint,header,"purchases",20*1024*1024);
            if(!live.path("purchases").isArray()||!before.equals(read(endpoint,header,"identity",16384)))
                throw new RelayRuntime.Rejected(403,"LINK_MISMATCH");
            byte[] digest=MessageDigest.getInstance("SHA-256").digest((host+"\n"+id+"\n"+key).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        }catch(RelayRuntime.Rejected denied){throw denied;}
        catch(Exception unavailable){throw new RelayRuntime.Rejected(503,"GATEWAY");}
    }
    private JsonNode read(URI base,String header,String resource,int limit)throws IOException{
        HttpURLConnection c=(HttpURLConnection)base.resolve("/plugin-platform/v1/admin/market/"+resource).toURL().openConnection(Proxy.NO_PROXY);
        try{
            c.setRequestMethod("GET");c.setInstanceFollowRedirects(false);c.setUseCaches(false);
            c.setConnectTimeout(2000);c.setReadTimeout("purchases".equals(resource)?45000:3500);
            c.setRequestProperty("Authorization","Bearer "+env.getProperty("plugin-platform.agent-token",""));
            c.setRequestProperty("X-Kuocai-Context",header);
            c.setRequestProperty("Cache-Control","no-store");
            int status=c.getResponseCode();
            if(status==401||status==403||status==409)throw new RelayRuntime.Rejected(403,"LINK_INVALID");
            if(status!=200||c.getContentType()==null||!"application/json".equalsIgnoreCase(c.getContentType().split(";",2)[0].trim())
                ||c.getContentLengthLong()>limit)throw new RelayRuntime.Rejected(503,"GATEWAY");
            try(InputStream in=c.getInputStream()){
                ByteArrayOutputStream data=new ByteArrayOutputStream();
                byte[] block=new byte[8192];int n;
                while((n=in.read(block))!=-1){
                    if(data.size()+n>limit)throw new RelayRuntime.Rejected(503,"GATEWAY");
                    data.write(block,0,n);
                }
                JsonNode body=JSON.readTree(data.toByteArray());
                if(body==null||!body.isObject()||body.has("error"))throw new RelayRuntime.Rejected(503,"GATEWAY");
                return body;
            }
        }finally{c.disconnect();}
    }
}
