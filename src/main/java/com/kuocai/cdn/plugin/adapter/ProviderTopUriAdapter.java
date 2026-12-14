package com.kuocai.cdn.plugin.adapter;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.vo.statistics.TopUri;
import java.net.URI;
import java.math.BigInteger;
import java.util.*;

/** One complete window; never sums independently truncated hourly rankings. */
public final class ProviderTopUriAdapter {
    private final ProviderNativeService nativeService;
    public ProviderTopUriAdapter(ProviderNativeService nativeService){this.nativeService=nativeService;}
    public JSONObject query(ResolvedRoute route,CdnDomain domain,long start,long end){JSONObject params=new JSONObject();params.put("periodStart",start);params.put("periodEnd",end);params.put("limit",100);JSONObject source=nativeService.invoke(route,"usage.top",domain,params);return (JSONObject)JSON.toJSON(project(source,domain.getDomainName(),start,end));}
    public static TopUri project(JSONObject source,String domain,long start,long end){
        if(start<0||end<=start||end-start>7L*86400000||source==null||!source.keySet().equals(new HashSet<>(Arrays.asList("complete","coverageStart","coverageEnd","observedAt","reqNumResult","fluxResult")))||!Boolean.TRUE.equals(source.get("complete"))||millis(source,"coverageStart")!=start||millis(source,"coverageEnd")!=end||millis(source,"observedAt")<end||millis(source,"observedAt")>System.currentTimeMillis()+300000)throw invalid();
        return TopUri.builder().reqNumResult(rows(source.getJSONArray("reqNumResult"),domain)).fluxResult(rows(source.getJSONArray("fluxResult"),domain)).build();
    }
    private static long millis(JSONObject source,String key){Object n=source.get(key);if(!(n instanceof Integer)&&!(n instanceof Long))throw invalid();long value=((Number)n).longValue();if(value<0||value>9007199254740991L)throw invalid();return value;}
    private static List<TopUri.DataNum> rows(JSONArray input,String domain){if(input==null||input.size()>100)throw invalid();List<TopUri.DataNum> result=new ArrayList<>();Set<String> seen=new HashSet<>();long previous=Long.MAX_VALUE;
        for(Object value:input){if(!(value instanceof JSONObject))throw invalid();JSONObject row=(JSONObject)value;String url=row.getString("url");Object raw=row.get("value");if(row.size()!=2||!row.containsKey("url")||!row.containsKey("value")||url==null||url.isEmpty()||url.length()>2048||url.matches("(?s).*[\\x00-\\x20\\x7f\\\\].*")||!(raw instanceof String)||!((String)raw).matches("0|[1-9][0-9]{0,18}")||!seen.add(url))throw invalid();BigInteger exact=new BigInteger((String)raw);if(exact.compareTo(BigInteger.valueOf(previous))>0)throw invalid();long count=exact.longValue();
            try{if(url.startsWith("/")){if(url.startsWith("//"))throw invalid();}else{URI uri=URI.create(url);if(!Arrays.asList("http","https").contains(uri.getScheme())||uri.getRawUserInfo()!=null||uri.getHost()==null||!domain.equalsIgnoreCase(uri.getHost()))throw invalid();}}catch(RuntimeException bad){throw invalid();}
            result.add(TopUri.DataNum.builder().url(url).value(count).build());previous=count;
        }return result;
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("PROVIDER_TOP_COMPLETE_SOURCE_REQUIRED");}
}
