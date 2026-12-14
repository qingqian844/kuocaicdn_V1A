package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.vo.DomainHttpsSettingVo;
import com.kuocai.cdn.api.huawei.cdn.dto.*;
import java.util.*;

/** Native form extension. Only safeParams crosses the plugin boundary. */
public class ProviderHttpsRequest extends DomainHttpsSettingVo {
    private String certificateRef;private Long savedCertificateId;private String parentSelection;
    @com.fasterxml.jackson.annotation.JsonIgnore @com.alibaba.fastjson.annotation.JSONField(serialize=false,deserialize=false) public String getParentSelection(){return parentSelection;}
    @com.fasterxml.jackson.annotation.JsonIgnore public void setParentSelection(String value){parentSelection=value;}
    public String getCertificateRef(){return certificateRef;}public void setCertificateRef(String value){certificateRef=value;}
    public Long getSavedCertificateId(){return savedCertificateId;}public void setSavedCertificateId(Long value){savedCertificateId=value;}
    @Override public String toString(){return "ProviderHttpsRequest[redacted]";}
    private static void toggle(String value){if(!Arrays.asList("on","off").contains(value))throw new IllegalArgumentException("Invalid HTTPS toggle");}
    public static JSONObject safeParams(String method,DomainHttpsSettingVo config,String redirectCode){
        if(config==null)throw new IllegalArgumentException("HTTPS settings required");JSONObject out=new JSONObject();
        if("forcedToJump".equals(method)){
            ForceRedirectConfigDTO f=config.getForceRedirect();if(f==null)throw new IllegalArgumentException("Redirect settings required");toggle(f.getStatus());out.put("status",f.getStatus());
            if("on".equals(f.getStatus())){if(!Arrays.asList("http","https").contains(f.getType()))throw new IllegalArgumentException("Invalid redirect type");String code=redirectCode==null?"302":redirectCode;if(!Arrays.asList("301","302").contains(code))throw new IllegalArgumentException("Invalid redirect code");out.put("type",f.getType());out.put("redirectCode",Integer.valueOf(code));}return out;
        }
        HttpPutBodyDTO h=config.getHttps();if(h==null)throw new IllegalArgumentException("HTTPS settings required");
        if("httpsConfiguration".equals(method)){toggle(h.getHttps_status());out.put("httpsStatus",h.getHttps_status());if("on".equals(h.getHttps_status())){String ref=config instanceof ProviderHttpsRequest?((ProviderHttpsRequest)config).getCertificateRef():null;if(ref==null||!ref.matches("cert:[a-f0-9]{32}"))throw new IllegalArgumentException("Native certificate reference required");out.put("certificateRef",ref);}}
        else if(!"httpsConfigurationOther".equals(method))throw new IllegalArgumentException("Unknown HTTPS method");
        if(h.getHttp2_status()!=null){toggle(h.getHttp2_status());out.put("http2Status",h.getHttp2_status());}
        if(h.getOcsp_stapling_status()!=null){toggle(h.getOcsp_stapling_status());out.put("ocspStaplingStatus",h.getOcsp_stapling_status());}
        if(h.getTls_version()!=null){List<String> values=Arrays.asList(h.getTls_version().split(",",-1));List<String> all=Arrays.asList("TLSv1.0","TLSv1.1","TLSv1.2","TLSv1.3");if(values.isEmpty()||values.size()>4||new HashSet<>(values).size()!=values.size()||!all.containsAll(values))throw new IllegalArgumentException("Invalid TLS versions");List<Integer> indexes=new ArrayList<>();for(String value:values)indexes.add(all.indexOf(value));Collections.sort(indexes);for(int i=1;i<indexes.size();i++)if(indexes.get(i)!=indexes.get(i-1)+1)throw new IllegalArgumentException("TLS versions must be consecutive");out.put("tlsVersions",new JSONArray(new ArrayList<Object>(values)));}
        if("httpsConfigurationOther".equals(method)&&out.isEmpty())throw new IllegalArgumentException("Explicit TLS setting required");return out;
    }
    public static DomainHttpsSettingVo nativeSettings(JSONObject params,JSONObject material,Long domainId){
        DomainHttpsSettingVo config=new DomainHttpsSettingVo();config.setDoMainId(domainId);HttpPutBodyDTO h=new HttpPutBodyDTO();config.setHttps(h);
        h.setHttps_status(params.getString("httpsStatus"));h.setHttp2_status(params.getString("http2Status"));h.setOcsp_stapling_status(params.getString("ocspStaplingStatus"));
        if(params.getJSONArray("tlsVersions")!=null)h.setTls_version(String.join(",",params.getJSONArray("tlsVersions").toJavaList(String.class)));
        if(material!=null){h.setCertificate_name(material.getString("name"));h.setCertificate_value(material.getString("certificate"));h.setPrivate_key(material.getString("privateKey"));h.setCertificate_source(material.getInteger("source"));}return config;
    }
}
