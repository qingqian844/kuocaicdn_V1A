package com.kuocai.cdn.plugin.events;

import com.kuocai.cdn.api.DomainConfig;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import com.kuocai.cdn.service.CdnDomainRouteBindingService;
import com.kuocai.cdn.service.factory.CdnPlatformFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Trusted finite getDomainConfig reader; no plugin scheduling grant or mutation/financial identity. */
@Component
@ConditionalOnProperty(name="plugin-platform.native-events-enabled",havingValue="true")
public class NativeEventAccess {
    private final PluginProductPolicy product;private final Environment environment;private final CdnDomainRouteBindingService bindings;
    private final JdbcTemplate jdbc;
    public NativeEventAccess(PluginProductPolicy product,Environment environment,CdnDomainRouteBindingService bindings,JdbcTemplate jdbc){this.product=product;this.environment=environment;this.bindings=bindings;this.jdbc=jdbc;}
    public void require(CdnDomain domain){
        product.requireValid(environment.getRequiredProperty("plugin-platform.site-host"));if(domain==null||domain.getId()==null||domain.getUserId()==null)throw new IllegalArgumentException("Native event resource unavailable");
        for(CdnDomain target:targets(domain))CdnPlatformFactory.getCdnPlatform(target.getRoute());
    }
    private List<CdnDomain> targets(CdnDomain domain){List<CdnDomain> targets=bindings.expandForStatistics(Collections.singletonList(domain));if(targets.isEmpty()||targets.size()>12)throw new IllegalArgumentException("Native event binding unavailable");return targets;}
    public String fingerprint(CdnDomain domain){
        List<String> keys=new ArrayList<>();keys.add(key(domain));for(CdnDomain target:targets(domain)){
            keys.add(key(target));if(target.getRoute()!=null&&target.getRoute().startsWith("plugin:")){
                List<Map<String,Object>> nativeBindings=jdbc.queryForList("SELECT user_id,route_id,account_id,provider_resource_id,revision,state FROM kc_plugin_provider_resource WHERE domain_id=? AND route_id=?",domain.getId(),target.getRoute());
                if(nativeBindings.size()!=1)throw new IllegalArgumentException("Native provider event binding unavailable");keys.add(com.alibaba.fastjson.JSON.toJSONString(new TreeMap<>(nativeBindings.get(0))));
            }
        }Collections.sort(keys);
        try{byte[] bytes=MessageDigest.getInstance("SHA-256").digest(String.join("\n",keys).getBytes(StandardCharsets.UTF_8));StringBuilder text=new StringBuilder();for(byte b:bytes)text.append(String.format("%02x",b&255));return text.toString();}catch(Exception impossible){throw new IllegalStateException(impossible);}
    }
    private static String key(CdnDomain d){return com.alibaba.fastjson.JSON.toJSONString(Arrays.asList(d.getId(),d.getUserId(),d.getRoute(),null,d.getDomainId(),d.getDomainName()));}
    public Observation probe(CdnDomain domain) throws Exception {
        require(domain);String range=null;boolean first=true;
        for(CdnDomain target:targets(domain)){
            DomainConfig config=CdnPlatformFactory.getCdnPlatform(target.getRoute()).getDomainConfig(target.getDomainName());
            if(config==null||config.getDomainBasicInfo()==null||!Arrays.asList("online","offline").contains(config.getDomainBasicInfo().getDomainStatus()))return new Observation(false,null);
            String current=config.getDomainBackSourceInfo()==null?null:config.getDomainBackSourceInfo().getOrigin_range_status();if(first){range=current;first=false;}else if(!Objects.equals(range,current))range=null;
        }
        require(domain);return new Observation(true,range);
    }
    public String range(CdnDomain domain) throws Exception {Observation result=probe(domain);return result.ready?result.range:null;}
    public static class Observation {public final boolean ready;public final String range;public Observation(boolean ready,String range){this.ready=ready;this.range=range;}}
}
