package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import javax.annotation.PostConstruct;
import java.math.BigInteger;
import java.util.*;

/** Exact provider assertions, isolated from legacy domain-name history and physical-source finality. */
@Service
public class ProviderGenerationFactStore {
    public static final String NAMESPACE="provider-generation-fact-v1";
    public static final Set<String> SEVEN=Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList("edge.bytes","origin.bytes","requests","edge.bandwidth","origin.bandwidth","hit.bytes","hits")));
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final TransactionTemplate ingestTransaction;
    public ProviderGenerationFactStore(ProviderBindingStore store,PlatformTransactionManager manager){jdbc=store.jdbc();ingestTransaction=new TransactionTemplate(manager);ingestTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);}
    @PostConstruct public void createSchema(){
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_provider_generation_fact (source_fact_id VARCHAR(64) PRIMARY KEY,generation_id VARCHAR(128) NOT NULL,scope_id VARCHAR(64) NOT NULL,metric VARCHAR(40) NOT NULL,unit_name VARCHAR(24) NOT NULL,period_start BIGINT NOT NULL,period_end BIGINT NOT NULL,observed_at BIGINT NOT NULL,raw_value VARCHAR(19) NOT NULL,normalized_value BIGINT NOT NULL,counter_mode VARCHAR(16) NOT NULL,counter_epoch VARCHAR(128) NOT NULL,source_revision VARCHAR(128) NOT NULL,payload_hash VARCHAR(64) NOT NULL,baseline_fact_id VARCHAR(64),raw_payload MEDIUMTEXT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_provider_generation_watermark (scope_id VARCHAR(64) PRIMARY KEY,generation_id VARCHAR(128) NOT NULL,metric VARCHAR(40) NOT NULL,period_end BIGINT NOT NULL,counter_value BIGINT NOT NULL,counter_epoch VARCHAR(128) NOT NULL,source_fact_id VARCHAR(64) NOT NULL)");
    }
    private static IllegalArgumentException invalid(String reason){return new IllegalArgumentException("PROVIDER_GENERATION_FACT_"+reason);}
    private static long integer(Object value){if(!(value instanceof String)||!((String)value).matches("0|[1-9][0-9]{0,18}"))throw invalid("INTEGER_REQUIRED");BigInteger n=new BigInteger((String)value);if(n.compareTo(BigInteger.valueOf(Long.MAX_VALUE))>0)throw invalid("OVERFLOW");return n.longValue();}
    private static long millis(JSONObject object,String name){Object value=object.get(name);if(!(value instanceof Integer)&&!(value instanceof Long))throw invalid("TIME_INTEGER_REQUIRED");long n=((Number)value).longValue();if(n<0||n>9007199254740991L)throw invalid("TIME_INVALID");return n;}
    private static String token(JSONObject fact,String name){Object value=fact.get(name);if(!(value instanceof String)||!((String)value).matches("[A-Za-z0-9._:-]{1,128}"))throw invalid("TOKEN_INVALID");return (String)value;}
    private static void generation(String value){if(value==null||!value.matches("[A-Za-z0-9._:-]{1,128}"))throw invalid("HOST_GENERATION_REQUIRED");}
    private static String canonical(JSONObject value){return JSON.toJSONString(new TreeMap<String,Object>(value));}
    private static String scope(String generation,String metric){return ProviderUsageStore.hash(generation+":"+metric);}
    private static void transaction(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("PROVIDER_FACT_READ_REQUIRES_SAME_SQL_TRANSACTION");}
    public void ingest(String generation,long observedFrom,ResolvedRoute route,Map<String,Object> binding,JSONObject response,long start,long end){
        generation(generation);if(observedFrom<0||start<observedFrom||start>=end||end-start>7L*86400000)throw invalid("BIRTH_OR_WINDOW_INVALID");
        ingestTransaction.execute(status->{ingestCurrent(generation,route,binding,response,start,end);return null;});
    }
    private void ingestCurrent(String generation,ResolvedRoute route,Map<String,Object> binding,JSONObject response,long start,long end){
        if(response==null||!Boolean.TRUE.equals(response.get("complete"))||millis(response,"coverageStart")!=start||millis(response,"coverageEnd")!=end)throw invalid("INCOMPLETE");
        JSONArray input=response.getJSONArray("facts");if(input==null||input.isEmpty()||input.size()>20000)throw invalid("LIMIT");
        long account=ProviderBindingStore.number(binding,"account_id"),domain=ProviderBindingStore.number(binding,"domain_id");
        Map<String,List<JSONObject>> groups=new LinkedHashMap<>();Set<String> seen=new HashSet<>();
        for(Object value:input){if(!(value instanceof JSONObject))throw invalid("DTO_REQUIRED");JSONObject fact=(JSONObject)value;String metric=fact.getString("metric");
            if(!route.routeId.equals(fact.get("routeId"))||!String.valueOf(account).equals(fact.get("accountId"))||!String.valueOf(domain).equals(fact.get("domainId"))||!ProviderBindingStore.text(binding,"provider_resource_id").equals(fact.get("providerResourceId"))||!ProviderUsageStore.UNITS.containsKey(metric)||!ProviderUsageStore.UNITS.get(metric).equals(fact.get("unit")))throw invalid("OWNERSHIP_OR_UNIT");
            long a=millis(fact,"periodStart"),b=millis(fact,"periodEnd"),observed=millis(fact,"observedAt");if(a<start||b>end||b<a||observed<b||observed>System.currentTimeMillis()+300000)throw invalid("TIME_INVALID");
            if(!Arrays.asList("delta","cumulative").contains(fact.getString("counterMode"))||metric.endsWith("bandwidth")&&!"delta".equals(fact.getString("counterMode")))throw invalid("COUNTER_MODE");
            integer(fact.get("value"));token(fact,"counterEpoch");token(fact,"sourceRevision");String key=token(fact,"dedupKey");if(!seen.add(metric+":"+key))throw invalid("DUPLICATE_INPUT");groups.computeIfAbsent(metric,k->new ArrayList<>()).add(fact);
        }
        if(!groups.keySet().containsAll(SEVEN))throw invalid("SEVEN_REQUIRED");
        for(Map.Entry<String,List<JSONObject>> group:groups.entrySet()){
            String metric=group.getKey(),scope=scope(generation,metric);group.getValue().sort(Comparator.comparingLong((JSONObject f)->f.getLongValue("periodEnd")).thenComparingLong(f->f.getLongValue("periodStart")));
            List<Map<String,Object>> watermark=jdbc.queryForList("SELECT * FROM kc_provider_generation_watermark WHERE scope_id=? FOR UPDATE",scope);
            long mark=watermark.isEmpty()?-1:ProviderBindingStore.number(watermark.get(0),"period_end"),counter=watermark.isEmpty()?-1:ProviderBindingStore.number(watermark.get(0),"counter_value");String epoch=watermark.isEmpty()?null:ProviderBindingStore.text(watermark.get(0),"counter_epoch"),previous=watermark.isEmpty()?null:ProviderBindingStore.text(watermark.get(0),"source_fact_id");long covered=start;
            for(JSONObject fact:group.getValue()){
                long a=fact.getLongValue("periodStart"),b=fact.getLongValue("periodEnd"),raw=integer(fact.get("value"));String nextEpoch=fact.getString("counterEpoch"),payload=canonical(fact),payloadHash=ProviderUsageStore.hash(payload),id=ProviderUsageStore.hash(scope+":"+fact.getString("dedupKey"));boolean cumulative="cumulative".equals(fact.getString("counterMode"));
                List<Map<String,Object>> prior=jdbc.queryForList("SELECT * FROM kc_provider_generation_fact WHERE source_fact_id=?",id);
                if(!prior.isEmpty()){if(!payloadHash.equals(ProviderBindingStore.text(prior.get(0),"payload_hash")))throw invalid("REPLAY_CONFLICT");}
                else{
                    long normalized;String baseline=null;
                    if(a==b){if(!cumulative||a!=covered||(mark>=0&&(mark!=a||(nextEpoch.equals(epoch)&&counter!=raw))))throw invalid("BASELINE_CONFLICT");normalized=0;}
                    else if(cumulative){if(mark!=a||!nextEpoch.equals(epoch)||counter<0||raw<counter||previous==null)throw invalid("BASELINE_REQUIRED");List<Map<String,Object>> predecessor=jdbc.queryForList("SELECT counter_mode FROM kc_provider_generation_fact WHERE source_fact_id=?",previous);if(predecessor.size()!=1||!"cumulative".equals(ProviderBindingStore.text(predecessor.get(0),"counter_mode")))throw invalid("CUMULATIVE_BASELINE_REQUIRED");normalized=raw-counter;baseline=previous;}
                    else{if(mark>=0&&a!=mark)throw invalid("WATERMARK_GAP_OR_REWRITE");normalized=raw;}
                    jdbc.update("INSERT INTO kc_provider_generation_fact(source_fact_id,generation_id,scope_id,metric,unit_name,period_start,period_end,observed_at,raw_value,normalized_value,counter_mode,counter_epoch,source_revision,payload_hash,baseline_fact_id,raw_payload) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",id,generation,scope,metric,fact.getString("unit"),a,b,fact.getLongValue("observedAt"),fact.getString("value"),normalized,fact.getString("counterMode"),nextEpoch,fact.getString("sourceRevision"),payloadHash,baseline,payload);
                    mark=b;counter=raw;epoch=nextEpoch;previous=id;
                }
                if(a==b)continue;if(a!=covered)throw invalid("COVERAGE_GAP_OR_OVERLAP");covered=b;
            }
            if(covered!=end)throw invalid("COVERAGE_INCOMPLETE");
            if(watermark.isEmpty())jdbc.update("INSERT INTO kc_provider_generation_watermark(scope_id,generation_id,metric,period_end,counter_value,counter_epoch,source_fact_id) VALUES(?,?,?,?,?,?,?)",scope,generation,metric,mark,counter,epoch,previous);
            else jdbc.update("UPDATE kc_provider_generation_watermark SET period_end=?,counter_value=?,counter_epoch=?,source_fact_id=? WHERE scope_id=?",mark,counter,epoch,previous,scope);
        }
    }
    /** The caller builds raw DTO and recordRead from exactly these locked rows in this same transaction. */
    public List<JSONObject> readForCapture(String generation,long start,long end){
        transaction();generation(generation);if(start<0||end<=start||end-start>7L*86400000)throw invalid("WINDOW_INVALID");List<JSONObject> result=new ArrayList<>();
        for(String metric:SEVEN){String scope=scope(generation,metric);jdbc.queryForList("SELECT scope_id FROM kc_provider_generation_watermark WHERE scope_id=? FOR UPDATE",scope);List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_provider_generation_fact WHERE generation_id=? AND metric=? AND period_start>=? AND period_end<=? AND period_start<period_end ORDER BY period_start,period_end FOR UPDATE",generation,metric,start,end);long covered=start;
            for(Map<String,Object> row:rows){long a=ProviderBindingStore.number(row,"period_start"),b=ProviderBindingStore.number(row,"period_end");if(a!=covered)throw invalid("EXACT_WINDOW_REQUIRED");covered=b;result.add(project(row));}if(covered!=end)throw invalid("EXACT_WINDOW_REQUIRED");
        }return result;
    }
    public JSONObject resolveExact(String sourceFactId){transaction();if(sourceFactId==null||!sourceFactId.matches("[a-f0-9]{64}"))throw invalid("SOURCE_ID");List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_provider_generation_fact WHERE source_fact_id=? FOR UPDATE",sourceFactId);if(rows.size()!=1)throw invalid("SOURCE_MISSING");return project(rows.get(0));}
    private JSONObject project(Map<String,Object> row){JSONObject result=new JSONObject();for(String field:Arrays.asList("source_fact_id","generation_id","metric","unit_name","period_start","period_end","observed_at","raw_value","normalized_value","counter_mode","counter_epoch","source_revision","payload_hash","baseline_fact_id","raw_payload"))result.put(field,row.get(field));return result;}
}
