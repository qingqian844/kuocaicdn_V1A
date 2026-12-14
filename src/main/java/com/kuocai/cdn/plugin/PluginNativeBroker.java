package com.kuocai.cdn.plugin;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.api.DomainConfig;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.factory.CdnPlatformFactory;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.*;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.springframework.stereotype.Component;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;

/** Fixed native routes. Original login filter, controller, quota, edition and billing owners remain authoritative. */
@Component
public class PluginNativeBroker {
    private final PluginNativeRoutePolicy routes;
    public PluginNativeBroker(PluginNativeRoutePolicy routes){this.routes=routes;}
    boolean mayRead(CdnDomain domain){return routes.mayRead(domain);}
    public static class NativeSession {
        final URI endpoint;final String host,cookies;
        NativeSession(URI endpoint,String host,String cookies){this.endpoint=endpoint;this.host=host;this.cookies=cookies;}
    }
    static NativeSession session(HttpServletRequest request,String configured,String host){
        URI endpoint=URI.create(configured==null||configured.isEmpty()?"http://127.0.0.1:"+request.getLocalPort():configured);
        if(!"http".equals(endpoint.getScheme())||!Arrays.asList("127.0.0.1","::1").contains(endpoint.getHost())||endpoint.getUserInfo()!=null||endpoint.getQuery()!=null||endpoint.getFragment()!=null||!(endpoint.getPath().isEmpty()||"/".equals(endpoint.getPath())))throw new IllegalArgumentException("原生代理必须为固定环回HTTP地址");
        StringBuilder cookies=new StringBuilder();boolean auth=false;
        if(request.getCookies()!=null)for(Cookie cookie:request.getCookies())if(Arrays.asList("kuocai_cdn_token","JSESSIONID").contains(cookie.getName())){
            if(cookie.getValue()==null||!cookie.getValue().matches("[a-zA-Z0-9._-]{1,8192}"))throw new IllegalArgumentException("原登录凭据格式无效");
            if(cookies.length()>0)cookies.append("; ");cookies.append(cookie.getName()).append('=').append(cookie.getValue());if("kuocai_cdn_token".equals(cookie.getName()))auth=true;
        }
        if(!auth)throw new IllegalArgumentException("原生业务需要当前登录凭据");
        return new NativeSession(endpoint,host,cookies.toString());
    }
    JSONObject execute(String capability,String action,JSONObject input,CdnDomain domain,NativeSession session) throws Exception {
        if("cdn.domain.create".equals(capability)&&"domain.prepare".equals(action)){
            only(input);String html=invokeNativeText(session,"GET","/domain-create",null,null);
            java.util.regex.Matcher matcher=java.util.regex.Pattern.compile("<span[^>]*id=[\"']verifyCode[\"'][^>]*>\\s*([0-9]{6})\\s*</span>").matcher(html);
            if(!matcher.find())throw new IllegalStateException("原生创建页面没有返回有效新鲜度码");JSONObject prepared=new JSONObject();prepared.put("verifyCode",matcher.group(1));prepared.put("expiresInSeconds",300);prepared.put("source","native-domain-create-page");return prepared;
        }
        if("cdn.domain.create".equals(capability)&&"domain.create".equals(action)){
            only(input,"domainName","businessType","serviceArea","originType","originAddr","originProtocol","httpPort","httpsPort","originHost","originWeight","verifyCode","confirmMutation");
            if(!Boolean.TRUE.equals(input.getBoolean("confirmMutation")))throw new IllegalArgumentException("须确认创建操作");
            for(String key:Arrays.asList("domainName","businessType","serviceArea","originType","originAddr","verifyCode"))if(input.getString(key)==null||input.getString(key).isEmpty())throw new IllegalArgumentException("创建参数缺失");
            Map<String,String> form=new LinkedHashMap<>();for(String key:input.keySet())if(!"confirmMutation".equals(key))form.put(key,input.getString(key));
            JSONObject nativeResult=invokeNative(session,"POST","/CdnDomain/create",form,null);
            success(nativeResult);JSONObject answer=new JSONObject();answer.put("submitted",true);answer.put("status","ACCEPTED");answer.put("domain",input.getString("domainName"));answer.put("source","native-domain-create");return answer;
        }
        if(domain==null||domain.getId()==null)throw new IllegalArgumentException("需要原生数据库域名ID");
        if("cdn.config.write".equals(capability)&&"origin.range.set".equals(action)){
            only(input,"domainId","status","confirmMutation");if(!Boolean.TRUE.equals(input.getBoolean("confirmMutation"))||!Arrays.asList("on","off").contains(input.getString("status")))throw new IllegalArgumentException("Range参数无效");
            JSONObject body=new JSONObject();body.put("doMainId",domain.getId());body.put("status",input.getString("status"));success(invokeNative(session,"POST","/CdnDomainOriginHost/saveRangeSwitch",null,body));
            JSONObject result=new JSONObject();result.put("submitted",true);result.put("status","CONFIGURING");result.put("domainId",String.valueOf(domain.getId()));result.put("range",input.getString("status"));return result;
        }
        if("cdn.usage.read".equals(capability)&&"usage.query".equals(action)){
            only(input,"domainId","metric","startTime","endTime");String metric=input.getString("metric");if(!Arrays.asList("bytes","requests").contains(metric))throw new IllegalArgumentException("统计指标无效");
            Date start=parseTime(input.getString("startTime")),end=parseTime(input.getString("endTime"));if(end.getTime()<=start.getTime()||end.getTime()-start.getTime()>604800000L||end.getTime()>System.currentTimeMillis()+300000)throw new IllegalArgumentException("统计区间须不超过7天且不晚于当前时间");
            Map<String,String> query=new LinkedHashMap<>();query.put("domainId",String.valueOf(domain.getId()));query.put("startTime",input.getString("startTime"));query.put("endTime",input.getString("endTime"));
            JSONObject raw=invokeNative(session,"GET","/CdnDomainStatistics/"+("bytes".equals(metric)?"queryResourceStatistics":"queryVisitsStatistics"),query,null);success(raw);return usage(statisticsObject(raw.get("data")),metric,String.valueOf(domain.getId()),input.getString("startTime"),input.getString("endTime"));
        }
        if(Arrays.asList("provider.upstream.invoke","provider.self-hosted.invoke").contains(capability)&&"domain.status".equals(action)){
            only(input,"domainId");String kind="provider.upstream.invoke".equals(capability)?"upstream":"self-hosted";
            List<CdnDomain> targets=routes.require(domain,kind);JSONArray statuses=new JSONArray();
            for(CdnDomain target:targets){DomainConfig config=readConfig(target);if(config==null||config.getDomainBasicInfo()==null)throw new IllegalStateException("原生供应商未返回域名状态");String status=config.getDomainBasicInfo().getDomainStatus();if(status==null||status.length()>80)throw new IllegalStateException("原生供应商状态不可核实");JSONObject item=new JSONObject();item.put("route",target.getRoute());item.put("status",status);statuses.add(item);}
            JSONObject result=new JSONObject();result.put("domainId",String.valueOf(domain.getId()));result.put("connectorKind",kind);result.put("statuses",statuses);result.put("source","native-provider-config");return result;
        }
        throw new IllegalArgumentException("未开放此原生操作");
    }
    protected DomainConfig readConfig(CdnDomain domain) throws Exception {return CdnPlatformFactory.getCdnPlatform(domain.getRoute()).getDomainConfig(domain.getDomainName());}
    protected JSONObject invokeNative(NativeSession session,String method,String path,Map<String,String> form,JSONObject json) throws Exception {
        return JSONObject.parseObject(invokeNativeText(session,method,path,form,json));
    }
    protected String invokeNativeText(NativeSession session,String method,String path,Map<String,String> form,JSONObject json) throws Exception {
        if(session==null)throw new IllegalArgumentException("原生登录会话缺失");
        String encoded=encode(form);URI endpoint=session.endpoint.resolve(path+("GET".equals(method)&&!encoded.isEmpty()?"?"+encoded:""));
        HttpRequestBase call;if("GET".equals(method))call=new HttpGet(endpoint);else {HttpPost post=new HttpPost(endpoint);post.setEntity(new StringEntity(json==null?encoded:json.toJSONString(),StandardCharsets.UTF_8));post.setHeader("Content-Type",json==null?"application/x-www-form-urlencoded;charset=UTF-8":"application/json;charset=UTF-8");call=post;}
        call.setHeader("Host",session.host);call.setHeader("Cookie",session.cookies);call.setHeader("Accept","application/json");call.setHeader("X-Requested-With","XMLHttpRequest");
        call.setConfig(RequestConfig.custom().setConnectTimeout(3000).setSocketTimeout(30000).setConnectionRequestTimeout(3000).build());
        // No automatic retry: a timed-out mutation may already have executed.
        try(CloseableHttpClient client=HttpClients.custom().disableRedirectHandling().disableAutomaticRetries().disableCookieManagement().build();CloseableHttpResponse response=client.execute(call)){
            if(response.getStatusLine().getStatusCode()!=200||response.getEntity()==null)throw new IllegalStateException("原生业务鉴权或请求失败");
            return new String(PluginPlatformController.readLimited(response.getEntity().getContent(),1048576),StandardCharsets.UTF_8);
        }finally{call.releaseConnection();}
    }
    static void only(JSONObject input,String...allowed){if(input==null||input.toJSONString().length()>32768||!new HashSet<>(Arrays.asList(allowed)).containsAll(input.keySet()))throw new IllegalArgumentException("原生参数超出白名单");for(Object value:input.values())if(value!=null&&!(value instanceof String)&&!(value instanceof Number)&&!(value instanceof Boolean))throw new IllegalArgumentException("原生参数须为标量");}
    static Date parseTime(String value) throws Exception {if(value==null||!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}"))throw new IllegalArgumentException("时间格式无效");SimpleDateFormat parser=new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");parser.setLenient(false);return parser.parse(value);}
    static String encode(Map<String,String> fields) throws Exception {if(fields==null)return "";StringBuilder out=new StringBuilder();for(Map.Entry<String,String> field:fields.entrySet())if(field.getValue()!=null){if(out.length()>0)out.append('&');out.append(URLEncoder.encode(field.getKey(),"UTF-8")).append('=').append(URLEncoder.encode(field.getValue(),"UTF-8"));}return out.toString();}
    static void success(JSONObject value){if(value==null||!"SUCCESS".equals(value.getString("code")))throw new IllegalStateException("原生业务拒绝请求，请在原业务页面查看详情");}
    static JSONObject usage(JSONObject data,String metric,String domainId,String start,String end){
        if(!Arrays.asList("bytes","requests").contains(metric))throw new IllegalStateException("原生统计指标无效");
        boolean bytes="bytes".equals(metric);
        JSONObject raw=statisticsObject(data==null?null:data.get(bytes?"Resource":"Visits"));
        JSONObject summary=statisticsObject(raw.get(bytes?"resource_summary":"visits_summary"));
        // These original native field names establish summary units. Do not infer a unit from another field.
        String value=statisticNumber(summary.get(bytes?"access_flux_byte":"req_num"));
        JSONObject result=new JSONObject();result.put("domainId",domainId);result.put("metric",metric);result.put("unit",bytes?"byte":"request");result.put("value",value);result.put("periodStart",start);result.put("periodEnd",end);result.put("source","native-user-statistics");result.put("billingAuthority","original-native-billing");
        if(raw.containsKey("labels")){
            JSONArray labels=statisticsArray(raw.get("labels"));if(labels.size()>10081)throw new IllegalStateException("原生统计点数超限");JSONArray safe=new JSONArray();for(Object item:labels){if(!(item instanceof String)||((String)item).length()>80)throw new IllegalStateException("原生时间标签无效");safe.add(item);}result.put("labels",safe);
        }
        String detailKey=bytes?"resource_detail":"visits_detail";
        // A summary-only native response is valid. A supplied detail must not silently disappear on malformed data.
        if(raw.containsKey(detailKey)){
            JSONObject detail=statisticsObject(raw.get(detailKey));Object series=detail.get(bytes?"flux":"req_num");JSONObject safe=new JSONObject();
            if(!bytes&&series instanceof JSONArray){safe.put("unit","request");safe.put("values",numbers((JSONArray)series));}
            else {
                JSONObject map=statisticsObject(series);Object unit=map.get("unit");
                boolean known=unit instanceof String&&(bytes?Arrays.asList("B","KB","MB","GB","TB","PB","Bytes","Byte").contains(unit):"request".equals(unit));
                if(!known)throw new IllegalStateException("原生统计序列单位不明确或与指标不符");
                safe.put("unit",unit);safe.put("values",numbers(statisticsArray(map.get("data"))));
            }
            result.put("series",safe);
        }
        return result;
    }
    private static JSONObject statisticsObject(Object value){if(!(value instanceof JSONObject))throw new IllegalStateException("原生统计对象缺失或类型无效");return (JSONObject)value;}
    private static JSONArray statisticsArray(Object value){if(!(value instanceof JSONArray))throw new IllegalStateException("原生统计数组缺失或类型无效");return (JSONArray)value;}
    private static String statisticNumber(Object value){
        if(!(value instanceof Number))throw new IllegalStateException("原生统计数值缺失或类型无效");
        final java.math.BigDecimal decimal;
        try{decimal=new java.math.BigDecimal(value.toString());}catch(NumberFormatException e){throw new IllegalStateException("原生统计数值须为可解析有限十进制数",e);}
        if(decimal.signum()<0)throw new IllegalStateException("原生统计数值不得为负");
        // No double/long conversion, rounding, unit conversion or exponent expansion; preserve native precision.
        return decimal.toString();
    }
    static JSONArray numbers(JSONArray values){if(values==null||values.size()>10081)throw new IllegalStateException("原生统计序列超限或缺失");JSONArray safe=new JSONArray();for(Object value:values)safe.add(statisticNumber(value));return safe;}
}
