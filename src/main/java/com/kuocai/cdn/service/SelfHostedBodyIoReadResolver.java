package com.kuocai.cdn.service;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.service.usage.*;
import com.kuocai.cdn.service.usage.NativeUsageCaptureRequest.Target;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;
import static com.kuocai.cdn.service.SelfHostedBodyIoStore.*;
/** Host-only resolver by immutable fact ID. The caller cannot attest its own source. */
@Service public class SelfHostedBodyIoReadResolver implements NativeUsageReadResolver {
 private final JdbcTemplate jdbc;private final SelfHostedBodyIoReadService reads;
 public SelfHostedBodyIoReadResolver(JdbcTemplate jdbc,SelfHostedBodyIoReadService reads){this.jdbc=jdbc;this.reads=reads;}
 @Override public boolean supports(String namespace){return NAMESPACE.equals(namespace);}
 @Override public ResolvedFact resolveExact(String id){NativeUsageCaptureService.mandatory();List<Map<String,Object>> rows=jdbc.queryForList("SELECT fact_json FROM kc_body_io_fact WHERE fact_id=? FOR UPDATE",id);if(rows.size()!=1)throw failure("EXACT_FACT_NOT_FOUND");NativeUsageCaptureService.FactValue fact=NativeUsageCaptureService.FactValue.from(JSON.parseObject(text(rows.get(0),"fact_json")));if(!id.equals(fact.sourceFactId))throw failure("EXACT_FACT_ID_CHANGED");return new ResolvedFact(fact);}
 @Override public HostSourceEvidence resolveEvidence(String evidenceId,Target target,List<ResolvedFact> facts){JSONObject e=reads.requireEvidence(evidenceId,target);Map<String,Object> row=jdbc.queryForMap("SELECT * FROM kc_body_io_read WHERE evidence_id=? FOR UPDATE",evidenceId);Map<String,Long> actual=new HashMap<>();for(ResolvedFact resolved:facts){NativeUsageCaptureService.FactValue f=resolved.fact;String owner=jdbc.queryForObject("SELECT evidence_id FROM kc_body_io_fact WHERE fact_id=?",String.class,f.sourceFactId);if(!evidenceId.equals(owner)||f.periodStart!=e.getLongValue("periodStart")||f.periodEnd!=e.getLongValue("periodEnd")||!f.counterEpoch.equals(e.getString("sourceEpoch"))||actual.put(f.metric,f.normalizedValue)!=null)throw failure("FACT_EVIDENCE_SCOPE_CHANGED");}JSONObject expected=e.getJSONObject("metrics");if(actual.size()!=7||!actual.keySet().equals(expected.keySet()))throw failure("FACT_METRIC_SET_CHANGED");for(String key:actual.keySet())if(actual.get(key)!=expected.getLongValue(key))throw failure("FACT_VALUE_CHANGED");return new HostSourceEvidence(evidenceId,PROFILE,text(row,"source_digest"),HostSourceEvidence.State.HOST_OBSERVED,e.getString("birthExclusionEvidenceRef"),e.containsKey("birthExclusionThrough")?e.getLongValue("birthExclusionThrough"):-1);}
}
