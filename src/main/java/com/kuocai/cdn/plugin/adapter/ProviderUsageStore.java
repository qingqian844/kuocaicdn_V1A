package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Validates and stores metering facts, never prices or ledger entries. Failure is pending, never zero. */
@Service
public class ProviderUsageStore {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    public ProviderUsageStore(ProviderBindingStore store,PlatformTransactionManager manager){jdbc=store.jdbc();tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);}
    public static final Map<String,String> UNITS;
    static {Map<String,String> map=new LinkedHashMap<>();for(String m:Arrays.asList("edge.bytes","origin.bytes","hit.bytes"))map.put(m,"bytes");for(String m:Arrays.asList("requests","hits","status.2xx","status.3xx","status.4xx","status.5xx","origin.status.2xx","origin.status.3xx","origin.status.4xx","origin.status.5xx"))map.put(m,"count");map.put("edge.bandwidth","bits/second");map.put("origin.bandwidth","bits/second");UNITS=Collections.unmodifiableMap(map);}
    public static String hash(String text){try{byte[] digest=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));StringBuilder result=new StringBuilder();for(byte b:digest)result.append(String.format("%02x",b&255));return result.toString();}catch(Exception e){throw new IllegalStateException(e);}}
    private static long integer(Object value){if(!(value instanceof String)||!((String)value).matches("0|[1-9][0-9]{0,18}"))throw new IllegalArgumentException("Exact unsigned integer string required");BigInteger n=new BigInteger((String)value);if(n.compareTo(BigInteger.valueOf(Long.MAX_VALUE))>0)throw new IllegalArgumentException("Meter overflow");return n.longValue();}
    private static long millis(JSONObject object,String field){Object value=object.get(field);if(!(value instanceof Integer)&&!(value instanceof Long))throw new IllegalArgumentException("UTC epochMilliseconds JSON integer required: "+field);long n=((Number)value).longValue();if(n<0||n>9007199254740991L)throw new IllegalArgumentException("Invalid epochMilliseconds");return n;}
    private static String text(JSONObject fact,String key){String value=fact.getString(key);if(value==null||!value.matches("[A-Za-z0-9._:-]{1,128}"))throw new IllegalArgumentException("Invalid meter "+key);return value;}
    public Map<String,List<Sample>> ingest(ResolvedRoute route,Map<String,Object> binding,JSONObject response,long start,long end){
        return ingestProjection(route,binding,response,start,end,new HashSet<>(Arrays.asList("edge.bytes","origin.bytes","requests")));
    }
    public Map<String,List<Sample>> ingestProjection(ResolvedRoute route,Map<String,Object> binding,JSONObject response,long start,long end,Set<String> required){
        if(required==null||required.isEmpty()||!UNITS.keySet().containsAll(required))throw new IllegalArgumentException("Unknown projection metrics");return tx.execute(s->ingestFacts(route,binding,response,start,end,required));
    }
    private Map<String,List<Sample>> ingestFacts(ResolvedRoute route,Map<String,Object> binding,JSONObject response,long start,long end,Set<String> requiredMetrics){
        if(start>=end||end-start>7L*86400000||!Boolean.TRUE.equals(response.get("complete"))||millis(response,"coverageStart")!=start||millis(response,"coverageEnd")!=end)throw new IllegalArgumentException("METER_INCOMPLETE_RECONCILIATION_REQUIRED");
        JSONArray facts=response.getJSONArray("facts");if(facts==null||facts.isEmpty()||facts.size()>20000)throw new IllegalArgumentException("METER_FACT_LIMIT");
        Map<String,List<JSONObject>> groups=new LinkedHashMap<>();
        long account=ProviderBindingStore.number(binding,"account_id"),domain=ProviderBindingStore.number(binding,"domain_id");
        for(Object item:facts){
            if(!(item instanceof JSONObject))throw new IllegalArgumentException("Meter DTO required");JSONObject f=(JSONObject)item;
            String metric=f.getString("metric");
            if(!route.routeId.equals(f.get("routeId"))||!String.valueOf(account).equals(f.get("accountId"))||!String.valueOf(domain).equals(f.get("domainId"))||!ProviderBindingStore.text(binding,"provider_resource_id").equals(f.get("providerResourceId"))||!UNITS.containsKey(metric)||!UNITS.get(metric).equals(f.get("unit")))throw new IllegalArgumentException("METER_OWNERSHIP_OR_UNIT_DENIED");
            long a=millis(f,"periodStart"),b=millis(f,"periodEnd"),observed=millis(f,"observedAt");
            if(a<start||b>end||b<a||observed<b||observed>System.currentTimeMillis()+300000||!Arrays.asList("delta","cumulative").contains(f.getString("counterMode")))throw new IllegalArgumentException("METER_TIME_INVALID");
            if(metric.endsWith("bandwidth")&&!"delta".equals(f.getString("counterMode")))throw new IllegalArgumentException("Peak bandwidth cannot be a cumulative counter");integer(f.get("value"));text(f,"counterEpoch");text(f,"sourceRevision");text(f,"dedupKey");
            groups.computeIfAbsent(metric,k->new ArrayList<>()).add(f);
        }
        for(String required:requiredMetrics)if(!groups.containsKey(required))throw new IllegalArgumentException("METER_REQUIRED_METRIC_MISSING: "+required);
        Map<String,List<Sample>> result=new LinkedHashMap<>();
        for(Map.Entry<String,List<JSONObject>> group:groups.entrySet()){
            group.getValue().sort(Comparator.comparingLong(f->f.getLongValue("periodEnd")));
            String scope=hash(route.routeId+":"+account+":"+domain+":"+group.getKey());
            List<Map<String,Object>> watermark=jdbc.queryForList("SELECT * FROM kc_plugin_provider_watermark WHERE scope_id=? FOR UPDATE",scope);
            long mark=watermark.isEmpty()?-1:ProviderBindingStore.number(watermark.get(0),"period_end"),counter=watermark.isEmpty()?-1:ProviderBindingStore.number(watermark.get(0),"counter_value");
            String epoch=watermark.isEmpty()?null:ProviderBindingStore.text(watermark.get(0),"counter_epoch");
            List<Sample> samples=new ArrayList<>();long covered=start;
            for(JSONObject fact:group.getValue()){
                long a=fact.getLongValue("periodStart"),b=fact.getLongValue("periodEnd"),raw=integer(fact.get("value"));String nextEpoch=fact.getString("counterEpoch");boolean cumulative="cumulative".equals(fact.getString("counterMode"));
                String payload=hash(JSON.toJSONString(new TreeMap<String,Object>(fact))),id=hash(scope+":"+fact.getString("dedupKey"));
                List<Map<String,Object>> prior=jdbc.queryForList("SELECT * FROM kc_plugin_provider_fact WHERE fact_id=?",id);
                long delta;
                if(!prior.isEmpty()){
                    if(!payload.equals(ProviderBindingStore.text(prior.get(0),"payload_hash")))throw new IllegalArgumentException("METER_REPLAY_CONFLICT");
                    delta=ProviderBindingStore.number(prior.get(0),"value_num");
                }else{
                    if(a==b){
                        if(!cumulative||a!=covered||(mark>=0&&(mark!=a||(nextEpoch.equals(epoch)&&counter!=raw))))throw new IllegalArgumentException("METER_BASELINE_CONFLICT");
                        mark=b;counter=raw;epoch=nextEpoch;delta=0;
                    }else if(cumulative){
                        if(mark!=a||!nextEpoch.equals(epoch)||counter<0||raw<counter)throw new IllegalArgumentException("METER_COUNTER_RESET_OR_BASELINE_REQUIRED");
                        delta=raw-counter;mark=b;counter=raw;epoch=nextEpoch;
                    }else{
                        if(mark>=0&&a!=mark)throw new IllegalArgumentException("METER_WATERMARK_GAP_OR_LATE_REWRITE");
                        delta=raw;mark=b;counter=raw;epoch=nextEpoch;
                    }
                    jdbc.update("INSERT INTO kc_plugin_provider_fact(fact_id,scope_id,route_id,account_id,domain_id,metric,unit_name,period_start,period_end,observed_at,counter_epoch,source_revision,value_num,payload_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",id,scope,route.routeId,account,domain,group.getKey(),fact.getString("unit"),a,b,fact.getLongValue("observedAt"),nextEpoch,fact.getString("sourceRevision"),delta,payload);
                }
                if(a==b)continue;if(a!=covered)throw new IllegalArgumentException("METER_COVERAGE_GAP_OR_OVERLAP");covered=b;samples.add(new Sample(a,b,delta));
            }
            if(covered!=end)throw new IllegalArgumentException("METER_COVERAGE_INCOMPLETE");
            if(watermark.isEmpty())jdbc.update("INSERT INTO kc_plugin_provider_watermark(scope_id,period_end,counter_epoch,counter_value) VALUES(?,?,?,?)",scope,mark,epoch,counter);
            else jdbc.update("UPDATE kc_plugin_provider_watermark SET period_end=?,counter_epoch=?,counter_value=? WHERE scope_id=?",mark,epoch,counter,scope);
            result.put(group.getKey(),samples);
        }
        return result;
    }
    /** Previously validated historical facts remain readable when malicious code is disabled. */
    public Map<String,List<Sample>> historical(ResolvedRoute route,Map<String,Object> binding,long start,long end){return historicalProjection(route,binding,start,end,new HashSet<>(Arrays.asList("edge.bytes","origin.bytes","requests")),new LinkedHashSet<>(Arrays.asList("edge.bytes","origin.bytes","requests","edge.bandwidth","origin.bandwidth","hit.bytes","hits")));}
    public Map<String,List<Sample>> historicalProjection(ResolvedRoute route,Map<String,Object> binding,long start,long end,Set<String> required){return historicalProjection(route,binding,start,end,required,required);}
    private Map<String,List<Sample>> historicalProjection(ResolvedRoute route,Map<String,Object> binding,long start,long end,Set<String> required,Set<String> selected){
        if(required==null||required.isEmpty()||!UNITS.keySet().containsAll(required))throw new IllegalArgumentException("Unknown projection metrics");
        Map<String,List<Sample>> result=new LinkedHashMap<>();
        for(String metric:selected){
            String scope=hash(route.routeId+":"+ProviderBindingStore.number(binding,"account_id")+":"+ProviderBindingStore.number(binding,"domain_id")+":"+metric);
            List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_plugin_provider_fact WHERE scope_id=? AND period_start>=? AND period_end<=? AND period_start<period_end ORDER BY period_start",scope,start,end);
            if(rows.isEmpty())continue;List<Sample> series=new ArrayList<>();long covered=start;
            for(Map<String,Object> row:rows){long a=ProviderBindingStore.number(row,"period_start"),b=ProviderBindingStore.number(row,"period_end");if(a!=covered)throw new IllegalArgumentException("METER_HISTORICAL_COVERAGE_INCOMPLETE");covered=b;series.add(new Sample(a,b,ProviderBindingStore.number(row,"value_num")));}
            if(covered!=end)throw new IllegalArgumentException("METER_HISTORICAL_COVERAGE_INCOMPLETE");result.put(metric,series);
        }
        for(String metric:required)if(!result.containsKey(metric))throw new IllegalArgumentException("METER_HISTORICAL_COVERAGE_INCOMPLETE");return result;
    }
    public static final class Sample {public final long start,end,value;public Sample(long start,long end,long value){this.start=start;this.end=end;this.value=value;}}
}
