package com.kuocai.cdn.plugin.events;

import com.alibaba.fastjson.JSONObject;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** HTTP ACK confirms agent inbox persistence, never arbitrary plugin side effects or a distributed transaction. */
@Component
@ConditionalOnProperty(name="plugin-platform.native-events-enabled",havingValue="true")
public class NativeEventRelay {
    private final NativeEventStore store;private final TransactionTemplate tx;private final Environment environment;
    public NativeEventRelay(NativeEventStore store,PlatformTransactionManager manager,Environment environment){this.store=store;this.tx=new TransactionTemplate(manager);this.environment=environment;}
    static URI endpoint(String value){
        URI uri=URI.create(value);if(!"http".equals(uri.getScheme())||!Arrays.asList("127.0.0.1","[::1]","::1").contains(uri.getHost())||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null||!("".equals(uri.getPath())||"/".equals(uri.getPath()))||uri.getPort()<1)throw new IllegalArgumentException("Native relay requires fixed numeric loopback HTTP agent");
        return uri.resolve("/internal/native-events");
    }
    @Scheduled(fixedDelayString="${plugin-platform.native-events-relay-delay-ms:5000}")
    public void tick(){
        String token=environment.getProperty("plugin-platform.agent-token","");String raw=environment.getProperty("plugin-platform.agent-url","");
        if(token.length()<32||token.indexOf('\r')>=0||token.indexOf('\n')>=0||raw.isEmpty())return;
        final URI target;try{target=endpoint(raw);}catch(IllegalArgumentException invalid){return;}
        // One bounded batch. No row lock/Java transaction is held over HTTP.
        for(int i=0;i<10;i++){
            Map<String,Object> row=tx.execute(status->store.claim(60000,3));if(row==null)return;
            try{deliver(target,token,row);if(!store.ack(row))return;}
            catch(RelayFailure rejected){store.fail(row,rejected.code,rejected.permanent,3);}
            catch(Exception unavailable){store.fail(row,"AGENT_UNAVAILABLE",false,3);}
        }
    }
    private static void deliver(URI target,String token,Map<String,Object> row) throws Exception {
        RequestConfig timeouts=RequestConfig.custom().setConnectTimeout(3000).setSocketTimeout(5000).setConnectionRequestTimeout(3000).setRedirectsEnabled(false).build();
        try(CloseableHttpClient client=HttpClients.custom().disableRedirectHandling().setDefaultRequestConfig(timeouts).build()){
            HttpPost request=new HttpPost(target);request.setHeader("Authorization","Bearer "+token);request.setHeader("X-KC-Native-Producer","java-domain-v1");request.setHeader("Content-Type","application/json");request.setEntity(new StringEntity((String)row.get("envelope_json"),StandardCharsets.UTF_8));
            try(CloseableHttpResponse response=client.execute(request)){
                int code=response.getStatusLine().getStatusCode();if(code<200||code>=300)throw new RelayFailure("AGENT_HTTP_"+code,code>=400&&code<500&&code!=408&&code!=429);
                ByteArrayOutputStream body=new ByteArrayOutputStream();if(response.getEntity()==null)throw new RelayFailure("AGENT_ACK_MISSING",false);
                try(InputStream input=response.getEntity().getContent()){byte[] chunk=new byte[1024];int count;while((count=input.read(chunk))!=-1){if(body.size()+count>8192)throw new RelayFailure("AGENT_ACK_TOO_LARGE",false);body.write(chunk,0,count);}}
                JSONObject ack=JSONObject.parseObject(new String(body.toByteArray(),StandardCharsets.UTF_8));if(ack==null||!Boolean.TRUE.equals(ack.getBoolean("accepted"))||!row.get("event_id").equals(ack.getString("eventId")))throw new RelayFailure("AGENT_ACK_INVALID",false);
            }
        }
    }
    private static class RelayFailure extends Exception {final String code;final boolean permanent;RelayFailure(String code,boolean permanent){this.code=code;this.permanent=permanent;}}
}
