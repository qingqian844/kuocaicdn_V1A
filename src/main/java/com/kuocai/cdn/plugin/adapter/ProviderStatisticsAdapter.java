package com.kuocai.cdn.plugin.adapter;

import cn.hutool.core.date.*;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainStatisticsService;
import org.springframework.stereotype.Service;
import java.util.*;

/** Raw integer facts become the existing statistics DTO; original virtualization/billing follows unchanged. */
@Service
public class ProviderStatisticsAdapter {
    private final ProviderNativeService nativeService;private final ProviderUsageStore usage;private final CdnDomainStatisticsService statistics;
    public ProviderStatisticsAdapter(ProviderNativeService nativeService,ProviderUsageStore usage,CdnDomainStatisticsService statistics){this.nativeService=nativeService;this.usage=usage;this.statistics=statistics;}
    public JSONObject query(ResolvedRoute route,String method,String name,DateTime start,DateTime end){
        try{JSONObject result=queryVerified(route,method,name,start,end);if(financial(method))ProviderRetirement.meter(route.routeId,name,method,start.getTime(),end.getTime(),true);return result;}catch(RuntimeException failure){if(financial(method)&&start!=null&&end!=null&&end.getTime()>start.getTime())try{ProviderRetirement.meter(route.routeId,name,method,start.getTime(),end.getTime(),false);}catch(RuntimeException persistence){failure.addSuppressed(persistence);}throw failure;}
    }
    private static boolean financial(String method){return Arrays.asList("queryResourceStatistics","queryVisitsStatistics").contains(method);}
    private JSONObject queryVerified(ResolvedRoute route,String method,String name,DateTime start,DateTime end){
        if(start==null||end==null||start.getTime()<0||end.getTime()<=start.getTime()||end.getTime()-start.getTime()>7L*86400000)throw new IllegalArgumentException("Provider usage query must be a positive window of at most seven days");
        CdnDomain d=nativeService.find(route.routeId,name);
        if("queryTopUri".equals(method))return new ProviderTopUriAdapter(nativeService).query(route,d,start.getTime(),end.getTime());
        String operation="queryHttpCodeStatusStatistics".equals(method)&&route.operations.contains("usage.status")?"usage.status":"usage.query";
        Map<String,List<ProviderUsageStore.Sample>> facts=new LinkedHashMap<>();
        for(long cursor=start.getTime();cursor<end.getTime();){
            long next=Math.min(cursor+3600000L,end.getTime());JSONObject params=new JSONObject();params.put("periodStart",cursor);params.put("periodEnd",next);Map<String,Object> binding=nativeService.bound(d,route.routeId);Map<String,List<ProviderUsageStore.Sample>> chunk;
            try{chunk=usage.historicalProjection(route,binding,cursor,next,required(method));if(!chunk.keySet().containsAll(required(method)))throw new IllegalArgumentException("Requested projection needs additional real metrics");}catch(IllegalArgumentException absent){JSONObject result=nativeService.invoke(route,operation,d,params);chunk="usage.status".equals(operation)?usage.ingestProjection(route,nativeService.bound(d,route.routeId),result,cursor,next,required(method)):usage.ingest(route,nativeService.bound(d,route.routeId),result,cursor,next);}
            for(Map.Entry<String,List<ProviderUsageStore.Sample>> entry:chunk.entrySet())facts.computeIfAbsent(entry.getKey(),key->new ArrayList<>()).addAll(entry.getValue());cursor=next;
        }
        int points=statistics.getLabels(start,end).size();boolean daily=DateUtil.between(start,end,DateUnit.DAY)>1;
        JSONObject out=new JSONObject(),detail=new JSONObject(),summary=new JSONObject();
        if("queryResourceStatistics".equals(method)){
            project(facts,"edge.bytes","flux",false,points,daily,start,detail,summary);project(facts,"origin.bytes","bs_flux",false,points,daily,start,detail,summary);
            project(facts,"edge.bandwidth","bw",true,points,daily,start,detail,summary);project(facts,"origin.bandwidth","bs_bw",true,points,daily,start,detail,summary);
            out.put("resource_detail",detail);out.put("resource_summary",summary);
        }else if("queryVisitsStatistics".equals(method)){
            project(facts,"requests","req_num",false,points,daily,start,detail,summary);project(facts,"hit.bytes","hit_flux",false,points,daily,start,detail,summary);project(facts,"hits","hit_num",false,points,daily,start,detail,summary);
            out.put("visits_detail",detail);out.put("visits_summary",summary);
        }else if("queryHttpCodeStatusStatistics".equals(method)){
            for(String prefix:Arrays.asList("","origin.")){List<List<Long>> series=new ArrayList<>();List<Long> totals=new ArrayList<>();for(String code:Arrays.asList("2xx","3xx","4xx","5xx")){String m=prefix+"status."+code;project(facts,m,m,false,points,daily,start,detail,summary);series.add(detail.getJSONArray(m).toJavaList(Long.class));totals.add(summary.getLong(m));}out.put(prefix.isEmpty()?"status_detail":"bs_status_detail",series);out.put(prefix.isEmpty()?"status_summary":"bs_status_summary",totals);}
        }else throw new IllegalArgumentException("Provider statistics method unsupported");return out;
    }
    /** No window re-query: both original inner DTOs are projected from the same locked warehouse rows. */
    public com.kuocai.cdn.service.usage.CapturedUsageMember.RawDtos capturedRawDtos(List<JSONObject> rows,long startMillis,long endMillis){
        DateTime start=new DateTime(startMillis),end=new DateTime(endMillis);Map<String,List<ProviderUsageStore.Sample>> facts=new LinkedHashMap<>();for(JSONObject row:rows){String metric=row.getString("metric");if(!ProviderGenerationFactStore.SEVEN.contains(metric))throw new IllegalArgumentException("CAPTURE_SEVEN_METRIC_ONLY");facts.computeIfAbsent(metric,key->new ArrayList<>()).add(new ProviderUsageStore.Sample(row.getLongValue("period_start"),row.getLongValue("period_end"),row.getLongValue("normalized_value")));}if(!facts.keySet().equals(ProviderGenerationFactStore.SEVEN))throw new IllegalArgumentException("CAPTURE_SEVEN_METRIC_REQUIRED");
        int points=Math.max(1,statistics.getLabels(start,end).size());boolean daily=DateUtil.between(start,end,DateUnit.DAY)>1;JSONObject resource=new JSONObject(),resourceDetail=new JSONObject(),resourceSummary=new JSONObject(),visits=new JSONObject(),visitsDetail=new JSONObject(),visitsSummary=new JSONObject();
        project(facts,"edge.bytes","flux",false,points,daily,start,resourceDetail,resourceSummary);project(facts,"origin.bytes","bs_flux",false,points,daily,start,resourceDetail,resourceSummary);project(facts,"edge.bandwidth","bw",true,points,daily,start,resourceDetail,resourceSummary);project(facts,"origin.bandwidth","bs_bw",true,points,daily,start,resourceDetail,resourceSummary);resource.put("resource_detail",resourceDetail);resource.put("resource_summary",resourceSummary);
        project(facts,"requests","req_num",false,points,daily,start,visitsDetail,visitsSummary);project(facts,"hit.bytes","hit_flux",false,points,daily,start,visitsDetail,visitsSummary);project(facts,"hits","hit_num",false,points,daily,start,visitsDetail,visitsSummary);visits.put("visits_detail",visitsDetail);visits.put("visits_summary",visitsSummary);return new com.kuocai.cdn.service.usage.CapturedUsageMember.RawDtos(resource,visits);
    }
    private static Set<String> required(String method){if("queryResourceStatistics".equals(method))return new HashSet<>(Arrays.asList("edge.bytes","origin.bytes","edge.bandwidth","origin.bandwidth"));if("queryVisitsStatistics".equals(method))return new HashSet<>(Arrays.asList("requests","hit.bytes","hits"));if("queryHttpCodeStatusStatistics".equals(method))return new HashSet<>(Arrays.asList("status.2xx","status.3xx","status.4xx","status.5xx","origin.status.2xx","origin.status.3xx","origin.status.4xx","origin.status.5xx"));throw new IllegalArgumentException("Provider statistics method unsupported");}
    private static void project(Map<String,List<ProviderUsageStore.Sample>> facts,String metric,String key,boolean peak,int points,boolean daily,DateTime start,JSONObject detail,JSONObject summary){
        List<ProviderUsageStore.Sample> input=facts.get(metric);if(input==null)throw new IllegalArgumentException("METER_METRIC_UNSUPPORTED: "+metric);
        List<Long> values=new ArrayList<>(Collections.nCopies(points,0L));long total=0;
        for(ProviderUsageStore.Sample sample:input){long width=daily?86400000L:3600000L;int index=(int)((sample.start-start.getTime())/width);if(index<0||index>=points||sample.end>start.getTime()+(index+1)*width)throw new IllegalArgumentException("METER_BUCKET_ALIGNMENT_REQUIRED");values.set(index,peak?Math.max(values.get(index),sample.value):Math.addExact(values.get(index),sample.value));total=peak?Math.max(total,sample.value):Math.addExact(total,sample.value);}
        detail.put(key,values);summary.put(key,total);
    }
}
