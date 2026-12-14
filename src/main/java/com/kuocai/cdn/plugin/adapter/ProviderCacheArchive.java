package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.CacheTask;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** Native immutable cache history. No package executes when archived results are read. */
@Service
public class ProviderCacheArchive {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    public ProviderCacheArchive(ProviderBindingStore store,PlatformTransactionManager manager){jdbc=store.jdbc();tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);}
    private Map<String,Object> verifiedAnchor(String route,CacheTask task,boolean lock){
        if(task==null||task.getId()==null||task.getUserId()==null||task.getTaskId()==null)throw new IllegalArgumentException("Native cache task identity required");
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_plugin_provider_cache_anchor WHERE route_id=? AND task_id=?"+(lock?" FOR UPDATE":""),route,task.getTaskId());
        if(rows.size()!=1||ProviderBindingStore.number(rows.get(0),"user_id")!=task.getUserId())throw new IllegalArgumentException("Native cache task resource anchor missing");
        String supplier=ProviderBindingStore.text(rows.get(0),"native_route");if(supplier==null)supplier=route;if(!supplier.equals(task.getCdnSupplier()))throw new IllegalArgumentException("Native cache task route mismatch");
        List<Map<String,Object>> actual=jdbc.queryForList("SELECT id,user_id,task_id,cdn_supplier FROM cache_task WHERE id=?",task.getId());
        if(actual.size()!=1||ProviderBindingStore.number(actual.get(0),"user_id")!=task.getUserId()||!supplier.equals(ProviderBindingStore.text(actual.get(0),"cdn_supplier"))||!task.getTaskId().equals(ProviderBindingStore.text(actual.get(0),"task_id")))throw new IllegalArgumentException("Native cache task ownership changed");return rows.get(0);
    }
    public JSONObject read(String route,CacheTask task){return tx.execute(s->{Map<String,Object> row=verifiedAnchor(route,task,false);if(!Arrays.asList("completed","failed").contains(ProviderBindingStore.text(row,"archive_state")))return null;String snapshot=ProviderBindingStore.text(row,"archive_json"),digest=ProviderBindingStore.text(row,"archive_digest");if(snapshot==null||!ProviderUsageStore.hash(snapshot).equals(digest))throw new IllegalArgumentException("Native cache archive digest mismatch");return JSONObject.parseObject(snapshot);});}
    public void record(String route,CacheTask task,JSONObject result){tx.execute(s->{
        Map<String,Object> row=verifiedAnchor(route,task,true);List<String> allowed=JSON.parseArray(ProviderBindingStore.text(row,"urls_json"),String.class);JSONArray tasks=result.getJSONArray("tasks");if(tasks==null||tasks.size()>allowed.size())throw new IllegalArgumentException("Cache archive task limit");
        Map<String,JSONObject> normalized=new TreeMap<>();boolean terminal=true,failed=false;
        for(Object value:tasks){if(!(value instanceof JSONObject))throw new IllegalArgumentException("Cache task DTO required");JSONObject item=(JSONObject)value;String url=item.getString("url"),state=item.getString("status");Object progress=item.get("progress");if(!allowed.contains(url)||normalized.containsKey(url)||!Arrays.asList("completed","failed","processing","pending").contains(state)||!(progress instanceof Integer)||((Integer)progress)<0||((Integer)progress)>100||("completed".equals(state)&&((Integer)progress)!=100))throw new IllegalArgumentException("Cache task completion DTO invalid");JSONObject copy=new JSONObject(true);copy.put("url",url);copy.put("status",state);copy.put("progress",progress);normalized.put(url,copy);terminal&=Arrays.asList("completed","failed").contains(state);failed|="failed".equals(state);}
        if(!terminal||normalized.size()!=new HashSet<>(allowed).size())return null;
        JSONObject snapshot=new JSONObject(true);snapshot.put("tasks",new ArrayList<>(normalized.values()));String json=snapshot.toJSONString(),digest=ProviderUsageStore.hash(json),previous=ProviderBindingStore.text(row,"archive_state");
        if(Arrays.asList("completed","failed").contains(previous)){if(!digest.equals(ProviderBindingStore.text(row,"archive_digest")))throw new IllegalArgumentException("Native cache archive is immutable");return null;}
        jdbc.update("UPDATE kc_plugin_provider_cache_anchor SET archive_state=?,archive_json=?,archive_digest=?,archived_at=? WHERE route_id=? AND task_id=?",failed?"failed":"completed",json,digest,System.currentTimeMillis(),route,task.getTaskId());return null;
    });}
}
