package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DuplicateKeyException;
import java.util.*;

/** A separate durable transaction records remote intent, including when the caller's business transaction rolls back. */
@Service
public class ProviderOperationJournal {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    public ProviderOperationJournal(ProviderBindingStore store,PlatformTransactionManager manager){jdbc=store.jdbc();tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_birth_marker (request_id VARCHAR(64) PRIMARY KEY,user_id BIGINT NOT NULL,route_id VARCHAR(64) NOT NULL,account_id BIGINT NOT NULL,domain_name VARCHAR(253) NOT NULL,fingerprint VARCHAR(64) NOT NULL,created_at BIGINT NOT NULL)");}
    public JSONObject reserve(ResolvedRoute route,String operation,JSONObject context,JSONObject params){
        String scope=ProviderUsageStore.hash(route.routeId+":"+context.getString("accountId")+":"+context.getString("domain"));
        String fingerprint=ProviderUsageStore.hash(route.revision+":"+operation+":"+canonical(context)+":"+canonical(params));
        for(int attempt=0;attempt<3;attempt++)try{return tx.execute(status->{
            List<Map<String,Object>> guards=jdbc.queryForList("SELECT * FROM kc_plugin_provider_operation_guard WHERE scope_key=? FOR UPDATE",scope);
            if(guards.isEmpty()){jdbc.update("INSERT INTO kc_plugin_provider_operation_guard(scope_key,last_request_id,fingerprint) VALUES(?,'','')",scope);guards=jdbc.queryForList("SELECT * FROM kc_plugin_provider_operation_guard WHERE scope_key=? FOR UPDATE",scope);}
            String last=ProviderBindingStore.text(guards.get(0),"last_request_id");
            if(!last.isEmpty()){
                Map<String,Object> prior=jdbc.queryForMap("SELECT * FROM kc_plugin_provider_operation WHERE request_id=?",last);
                String priorState=ProviderBindingStore.text(prior,"state");if(!"completed".equals(priorState)&&!("remote-completed".equals(priorState)&&fingerprint.equals(ProviderBindingStore.text(guards.get(0),"fingerprint"))))throw new IllegalArgumentException("PROVIDER_OPERATION_PENDING_RECONCILIATION: "+last);
                if(fingerprint.equals(ProviderBindingStore.text(guards.get(0),"fingerprint"))){JSONObject replay=new JSONObject();replay.put("requestId",last);replay.put("result",JSON.parseObject(ProviderBindingStore.text(prior,"result_json")));return replay;}
            }
            String id=ProviderUsageStore.hash(scope+":"+last+":"+fingerprint);
            long createdAt=System.currentTimeMillis();
            jdbc.update("INSERT INTO kc_plugin_provider_operation(request_id,route_id,account_id,domain_name,operation_name,state,created_at) VALUES(?,?,?,?,?,'started',?)",id,route.routeId,Long.valueOf(context.getString("accountId")),context.getString("domain"),operation,createdAt);
            // Only a new R8 physical-provider create receives this marker; old journal replays never do.
            if("domain.create".equals(operation)&&"direct".equals(route.connectorKind)){
                String user=context.getString("userId");if(user==null||!user.matches("[1-9][0-9]{0,18}"))throw new IllegalArgumentException("PROVIDER_CREATE_REAL_USER_REQUIRED");
                jdbc.update("INSERT INTO kc_plugin_provider_birth_marker VALUES(?,?,?,?,?,?,?)",id,Long.valueOf(user),route.routeId,Long.valueOf(context.getString("accountId")),context.getString("domain"),fingerprint,createdAt);
            }
            jdbc.update("UPDATE kc_plugin_provider_operation_guard SET last_request_id=?,fingerprint=? WHERE scope_key=?",id,fingerprint,scope);
            JSONObject out=new JSONObject();out.put("requestId",id);return out;
        });}catch(DuplicateKeyException e){if(attempt==2)throw e;}throw new IllegalStateException("Provider journal unavailable");
    }
    public void completed(String requestId,JSONObject result){tx.execute(s->{jdbc.update("UPDATE kc_plugin_provider_operation SET state=CASE WHEN operation_name='domain.create' THEN 'remote-completed' ELSE 'completed' END,result_json=? WHERE request_id=? AND state='started'",result.toJSONString(),requestId);return null;});}
    /** Only the exact current successful create intent may mint a host resource birth. */
    public String requireCreateBirth(ResolvedRoute route,long account,String domain,String resultField,String resultValue){
        if(!Arrays.asList("providerResourceId","nativeDomainId").contains(resultField)||resultValue==null)throw new IllegalArgumentException("PROVIDER_CREATE_BIRTH_REQUIRED");String scope=ProviderUsageStore.hash(route.routeId+":"+account+":"+domain);
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT o.* FROM kc_plugin_provider_operation_guard g JOIN kc_plugin_provider_operation o ON o.request_id=g.last_request_id WHERE g.scope_key=? AND o.route_id=? AND o.account_id=? AND o.domain_name=? AND o.operation_name='domain.create' AND o.state IN ('remote-completed','completed')",scope,route.routeId,account,domain);
        if(rows.size()!=1)throw new IllegalArgumentException("PROVIDER_CREATE_BIRTH_REQUIRED");Map<String,Object> row=rows.get(0);JSONObject result=JSON.parseObject(ProviderBindingStore.text(row,"result_json"));if(result==null||!Boolean.TRUE.equals(result.get("completed"))||!resultValue.equals(result.getString(resultField)))throw new IllegalArgumentException("PROVIDER_CREATE_BIRTH_RESULT_CHANGED");return ProviderBindingStore.text(row,"request_id");
    }
    public void finalizeCreate(String route,String domain){tx.execute(s->{jdbc.update("UPDATE kc_plugin_provider_operation SET state='completed' WHERE route_id=? AND domain_name=? AND operation_name='domain.create' AND state='remote-completed'",route,domain);return null;});}
    public void unknown(String requestId){tx.execute(s->{jdbc.update("UPDATE kc_plugin_provider_operation SET state='unknown' WHERE request_id=? AND state='started'",requestId);return null;});}
    private static String canonical(Object value){
        if(value instanceof Map){Map<String,Object> result=new TreeMap<>();for(Map.Entry<?,?> e:((Map<?,?>)value).entrySet())result.put(String.valueOf(e.getKey()),JSON.parse(canonical(e.getValue())));return JSON.toJSONString(result);}
        if(value instanceof Collection){List<Object> result=new ArrayList<>();for(Object e:(Collection<?>)value)result.add(JSON.parse(canonical(e)));return JSON.toJSONString(result);}return JSON.toJSONString(value);
    }
}
