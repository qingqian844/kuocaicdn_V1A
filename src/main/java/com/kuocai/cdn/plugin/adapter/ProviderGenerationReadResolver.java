package com.kuocai.cdn.plugin.adapter;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.service.NativeUsageCaptureService.FactValue;
import com.kuocai.cdn.service.usage.*;
import org.springframework.stereotype.Service;
import java.util.*;

/** The provider payload is an assertion. Exact host persistence never upgrades it to physical-source evidence. */
@Service public class ProviderGenerationReadResolver implements NativeUsageReadResolver {
    private final ProviderGenerationFactStore store;
    public ProviderGenerationReadResolver(ProviderGenerationFactStore store){this.store=store;}
    @Override public boolean supports(String namespace){return ProviderGenerationFactStore.NAMESPACE.equals(namespace);}
    @Override public ResolvedFact resolveExact(String id){return new ResolvedFact(value(store.resolveExact(id)));}
    private void checkedPayload(JSONObject row){
        JSONObject payload=JSON.parseObject(row.getString("raw_payload"));String canonical=JSON.toJSONString(new TreeMap<String,Object>(payload));
        if(!ProviderUsageStore.hash(canonical).equals(row.getString("payload_hash"))||!payload.getString("value").equals(row.getString("raw_value"))||!payload.getString("metric").equals(row.getString("metric"))||!payload.getString("unit").equals(row.getString("unit_name"))||payload.getLongValue("periodStart")!=row.getLongValue("period_start")||payload.getLongValue("periodEnd")!=row.getLongValue("period_end")||payload.getLongValue("observedAt")!=row.getLongValue("observed_at")||!payload.getString("counterMode").equals(row.getString("counter_mode"))||!payload.getString("counterEpoch").equals(row.getString("counter_epoch"))||!payload.getString("sourceRevision").equals(row.getString("source_revision")))throw new IllegalStateException("PROVIDER_CAPTURE_PERSISTED_FACT_CORRUPT");
    }
    public FactValue value(JSONObject row){
        checkedPayload(row);
        long raw=Long.parseLong(row.getString("raw_value")),normalized=row.getLongValue("normalized_value");String baseline=row.getString("baseline_fact_id");
        if("delta".equals(row.getString("counter_mode"))){if(raw!=normalized||baseline!=null)throw new IllegalStateException("PROVIDER_CAPTURE_DELTA_CHANGED");}
        else if(row.getLongValue("period_start")<row.getLongValue("period_end")){
            JSONObject prior=store.resolveExact(baseline);checkedPayload(prior);if(!"cumulative".equals(prior.getString("counter_mode"))||!row.getString("generation_id").equals(prior.getString("generation_id"))||!row.getString("metric").equals(prior.getString("metric"))||!row.getString("counter_epoch").equals(prior.getString("counter_epoch"))||prior.getLongValue("period_end")!=row.getLongValue("period_start")||raw<Long.parseLong(prior.getString("raw_value"))||raw-Long.parseLong(prior.getString("raw_value"))!=normalized)throw new IllegalStateException("PROVIDER_CAPTURE_BASELINE_CHANGED");
        }else if(normalized!=0)throw new IllegalStateException("PROVIDER_CAPTURE_BASELINE_NONZERO");
        return new FactValue(row.getString("source_fact_id"),row.getString("generation_id"),row.getString("metric"),row.getString("unit_name"),row.getLongValue("period_start"),row.getLongValue("period_end"),row.getLongValue("observed_at"),normalized,row.getString("raw_value"),row.getString("counter_mode"),row.getString("counter_epoch"),row.getString("source_revision"),row.getString("payload_hash"),baseline);
    }
    @Override public HostSourceEvidence resolveEvidence(String ref,NativeUsageCaptureRequest.Target target,List<ResolvedFact> facts){
        if(ref!=null||target.identity.sourceKind!=NativeResourceIdentity.SourceKind.DIRECT_PROVIDER||!target.identity.proven())throw new IllegalStateException("PROVIDER_CAPTURE_HOST_EVIDENCE_NOT_AVAILABLE");
        for(ResolvedFact fact:facts)if(!target.identity.generationId.equals(fact.fact.generationId))throw new IllegalStateException("PROVIDER_CAPTURE_GENERATION_CHANGED");
        return new HostSourceEvidence(null,null,null,HostSourceEvidence.State.PROVIDER_ASSERTED);
    }
}
