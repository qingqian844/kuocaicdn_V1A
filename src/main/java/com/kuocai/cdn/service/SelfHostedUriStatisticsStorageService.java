package com.kuocai.cdn.service;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.dto.*;
import com.kuocai.cdn.plugin.adapter.ProviderUsageStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import javax.annotation.PostConstruct;
import java.util.*;

/** Parallel URI source. Called inside the original aggregate batch transaction. */
@Service public class SelfHostedUriStatisticsStorageService {
    private final JdbcTemplate jdbc;private static final long WIDTH=300000,RETENTION=90L*86400000;
    public SelfHostedUriStatisticsStorageService(JdbcTemplate jdbc){this.jdbc=jdbc;}
    @PostConstruct public void createSchema(){
        jdbc.execute("CREATE TABLE IF NOT EXISTS self_hosted_uri_batch (node_id BIGINT NOT NULL,batch_id VARCHAR(64) NOT NULL,payload_hash VARCHAR(64) NOT NULL,added_at BIGINT NOT NULL,PRIMARY KEY(node_id,batch_id))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS self_hosted_uri_metric (node_id BIGINT NOT NULL,domain_name VARCHAR(253) NOT NULL,bucket_start BIGINT NOT NULL,uri_hash VARCHAR(64) NOT NULL,uri_value TEXT NOT NULL,request_count BIGINT NOT NULL,edge_bytes BIGINT NOT NULL,PRIMARY KEY(node_id,domain_name,bucket_start,uri_hash))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS self_hosted_uri_coverage (node_id BIGINT NOT NULL,domain_name VARCHAR(253) NOT NULL,epoch VARCHAR(64) NOT NULL,coverage_start BIGINT NOT NULL,coverage_end BIGINT NOT NULL,last_offset BIGINT NOT NULL,PRIMARY KEY(node_id,domain_name,epoch))");
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("SELF_HOSTED_URI_SOURCE_INCOMPLETE");}
    public boolean duplicate(Long node,SelfHostedStatisticsBatchRequest request){List<String> hashes=jdbc.queryForList("SELECT payload_hash FROM self_hosted_uri_batch WHERE node_id=? AND batch_id=?",String.class,node,request.getBatchId());if(hashes.size()!=1||!hashes.get(0).equals(hash(request)))throw invalid();return true;}
    private String hash(SelfHostedStatisticsBatchRequest request){return ProviderUsageStore.hash(JSON.toJSONString(request));}
    public void ingest(Long node,SelfHostedStatisticsBatchRequest request){
        if(!Integer.valueOf(2).equals(request.getUriProtocol())||request.getUriMetrics()==null||request.getUriMetrics().size()>2000||request.getUriCoverage()==null)throw invalid();SelfHostedUriCoverage c=request.getUriCoverage();long now=System.currentTimeMillis();
        if(c.getEpoch()==null||!c.getEpoch().matches("[a-f0-9]{64}")||c.getDomains()==null||c.getDomains().size()>2000||new HashSet<>(c.getDomains()).size()!=c.getDomains().size()||c.getFromOffset()==null||c.getToOffset()==null||c.getFromOffset()<0||c.getToOffset()<c.getFromOffset()||c.getCoverageStart()==null||c.getCoverageEnd()==null||c.getCoverageStart()%WIDTH!=0||c.getCoverageEnd()%WIDTH!=0||c.getCoverageStart()<now-RETENTION||c.getCoverageEnd()>now+WIDTH||c.getCoverageEnd()>now&&!c.getCoverageEnd().equals(c.getCoverageStart())||c.getCoverageEnd()<c.getCoverageStart())throw invalid();
        for(String domain:c.getDomains()){
            if(domain==null||!domain.matches("[a-z0-9][a-z0-9.-]{0,252}")||!assigned(node,domain))throw invalid();
            List<Map<String,Object>> prior=jdbc.queryForList("SELECT * FROM self_hosted_uri_coverage WHERE node_id=? AND domain_name=? AND epoch=? FOR UPDATE",node,domain,c.getEpoch());
            if(prior.isEmpty()){jdbc.update("INSERT INTO self_hosted_uri_coverage(node_id,domain_name,epoch,coverage_start,coverage_end,last_offset) VALUES(?,?,?,?,?,?)",node,domain,c.getEpoch(),c.getCoverageStart(),c.getCoverageEnd(),c.getToOffset());}
            else {Map<String,Object> row=prior.get(0);if(((Number)row.get("last_offset")).longValue()!=c.getFromOffset()||((Number)row.get("coverage_start")).longValue()!=c.getCoverageStart()||((Number)row.get("coverage_end")).longValue()>c.getCoverageEnd())throw invalid();jdbc.update("UPDATE self_hosted_uri_coverage SET coverage_end=?,last_offset=? WHERE node_id=? AND domain_name=? AND epoch=?",c.getCoverageEnd(),c.getToOffset(),node,domain,c.getEpoch());}
        }
        Set<String> seen=new HashSet<>();for(SelfHostedUriMetricDelta m:request.getUriMetrics()){
            if(m==null||!c.getDomains().contains(m.getDomainName())||m.getBucketStart()==null||m.getBucketStart()%WIDTH!=0||m.getBucketStart()<now-RETENTION||m.getBucketStart()>now||m.getUri()==null||!m.getUri().startsWith("/")||m.getUri().startsWith("//")||m.getUri().length()>2048||m.getUri().matches("(?s).*[\\x00-\\x20\\x7f\\\\].*")||m.getRequestCount()==null||m.getEdgeBytes()==null||m.getRequestCount()<0||m.getEdgeBytes()<0)throw invalid();String uriHash=ProviderUsageStore.hash(m.getUri()),key=m.getDomainName()+":"+m.getBucketStart()+":"+uriHash;if(!seen.add(key))throw invalid();
            List<Map<String,Object>> prior=jdbc.queryForList("SELECT uri_value,request_count,edge_bytes FROM self_hosted_uri_metric WHERE node_id=? AND domain_name=? AND bucket_start=? AND uri_hash=? FOR UPDATE",node,m.getDomainName(),m.getBucketStart(),uriHash);
            if(prior.isEmpty())jdbc.update("INSERT INTO self_hosted_uri_metric(node_id,domain_name,bucket_start,uri_hash,uri_value,request_count,edge_bytes) VALUES(?,?,?,?,?,?,?)",node,m.getDomainName(),m.getBucketStart(),uriHash,m.getUri(),m.getRequestCount(),m.getEdgeBytes());
            else {Map<String,Object> row=prior.get(0);if(!m.getUri().equals(row.get("uri_value")))throw invalid();jdbc.update("UPDATE self_hosted_uri_metric SET request_count=?,edge_bytes=? WHERE node_id=? AND domain_name=? AND bucket_start=? AND uri_hash=?",Math.addExact(((Number)row.get("request_count")).longValue(),m.getRequestCount()),Math.addExact(((Number)row.get("edge_bytes")).longValue(),m.getEdgeBytes()),node,m.getDomainName(),m.getBucketStart(),uriHash);}
        }
        jdbc.update("INSERT INTO self_hosted_uri_batch(node_id,batch_id,payload_hash,added_at) VALUES(?,?,?,?)",node,request.getBatchId(),hash(request),System.currentTimeMillis());
    }
    private boolean assigned(Long node,String domain){Long n=jdbc.queryForObject("SELECT COUNT(*) FROM self_hosted_domain_config c JOIN cdn_domain d ON d.id=c.cdn_domain_id JOIN self_hosted_group_node g ON g.group_id=c.node_group_id WHERE g.node_id=? AND d.domain_name=? AND c.status='enabled'",Long.class,node,domain);return n!=null&&n>0;}
    public JSONObject top(String domain,long start,long end){
        if(domain==null||domain.contains(",")||start<0||start%WIDTH!=0||end%WIDTH!=0||end<=start||end>System.currentTimeMillis()||end-start>7L*86400000)throw invalid();
        List<Long> nodes=jdbc.queryForList("SELECT DISTINCT g.node_id FROM self_hosted_domain_config c JOIN cdn_domain d ON d.id=c.cdn_domain_id JOIN self_hosted_group_node g ON g.group_id=c.node_group_id WHERE d.domain_name=? AND c.status='enabled'",Long.class,domain);if(nodes.isEmpty())throw invalid();
        for(Long node:nodes){long covered=start;for(Map<String,Object> row:jdbc.queryForList("SELECT coverage_start,coverage_end FROM self_hosted_uri_coverage WHERE node_id=? AND domain_name=? AND coverage_end>? AND coverage_start<? ORDER BY coverage_start",node,domain,start,end)){long a=((Number)row.get("coverage_start")).longValue(),b=((Number)row.get("coverage_end")).longValue();if(a>covered)throw invalid();covered=Math.max(covered,b);}if(covered<end)throw invalid();}
        // SUM all raw URI aggregates across the full window before sorting/limit.
        Map<String,long[]> sums=new HashMap<>();String marks=String.join(",",Collections.nCopies(nodes.size(),"?"));List<Object> args=new ArrayList<>();args.add(domain);args.add(start);args.add(end);args.addAll(nodes);
        for(Map<String,Object> row:jdbc.queryForList("SELECT uri_value,request_count,edge_bytes FROM self_hosted_uri_metric WHERE domain_name=? AND bucket_start>=? AND bucket_start<? AND node_id IN ("+marks+")",args.toArray())){long[] total=sums.computeIfAbsent(String.valueOf(row.get("uri_value")),k->new long[2]);total[0]=Math.addExact(total[0],((Number)row.get("request_count")).longValue());total[1]=Math.addExact(total[1],((Number)row.get("edge_bytes")).longValue());}
        JSONObject result=new JSONObject();result.put("reqNumResult",rank(sums,0));result.put("fluxResult",rank(sums,1));return result;
    }
    @org.springframework.scheduling.annotation.Scheduled(cron="0 40 4 * * ?") public void purgeExpired(){purgeExpired(System.currentTimeMillis());}
    public void purgeExpired(long now){if(now<0)throw invalid();jdbc.update("DELETE FROM self_hosted_uri_batch WHERE added_at<?",now-7L*86400000);jdbc.update("DELETE FROM self_hosted_uri_metric WHERE bucket_start<?",now-RETENTION);jdbc.update("DELETE FROM self_hosted_uri_coverage WHERE coverage_end<?",now-RETENTION);}
    private JSONArray rank(Map<String,long[]> sums,int column){List<String> keys=new ArrayList<>(sums.keySet());keys.sort((a,b)->{int compare=Long.compare(sums.get(b)[column],sums.get(a)[column]);return compare==0?a.compareTo(b):compare;});JSONArray result=new JSONArray();for(String uri:keys.subList(0,Math.min(100,keys.size()))){JSONObject row=new JSONObject();row.put("url",uri);row.put("value",sums.get(uri)[column]);result.add(row);}return result;}
}
