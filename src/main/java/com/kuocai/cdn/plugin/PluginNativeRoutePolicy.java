package com.kuocai.cdn.plugin;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.enumeration.domainmerage.CdnRoute;
import com.kuocai.cdn.service.CdnDomainRouteBindingService;
import org.springframework.stereotype.Component;
import java.util.*;
/** This native edition has no upstream transport. Do not infer one from a manifest alias. */
@Component
public class PluginNativeRoutePolicy {
    private final CdnDomainRouteBindingService bindings;
    public PluginNativeRoutePolicy(CdnDomainRouteBindingService bindings){this.bindings=bindings;}
    boolean mayRead(CdnDomain domain){return domain!=null;}
    List<CdnDomain> require(CdnDomain domain,String kind){
        if(!"self-hosted".equals(kind))throw new IllegalArgumentException("当前原生版本没有上游线路执行器");
        List<CdnDomain> targets=bindings.expandForStatistics(Collections.singletonList(domain));if(targets.isEmpty()||targets.size()>12)throw new IllegalArgumentException("原生绑定缺失或超限");
        for(CdnDomain target:targets)if(!CdnRoute.isSelfHosted(target.getRoute()))throw new IllegalArgumentException("真实资源绑定不是自建CDN");return targets;
    }
}
