package com.kuocai.cdn.plugin.adapter;

import cn.hutool.extra.spring.SpringUtil;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.util.*;

/** Native edition/license guard; a manifest's licenseVendor field is never authority. */
@Component
public class ProviderNativePolicy {
    private final PluginProductPolicy product;private final Environment env;private final ProviderAgentClient agent;
    public ProviderNativePolicy(PluginProductPolicy product,Environment env,ProviderAgentClient agent){this.product=product;this.env=env;this.agent=agent;}
    public void require(ResolvedRoute route){
        if(!"direct".equals(route.connectorKind)){
            if(!env.getProperty("plugin-platform.native-delegates-enabled",Boolean.class,false))throw new IllegalArgumentException("PROVIDER_NATIVE_TRANSPORT_UNSUPPORTED: native owner delegation not configured");
            if(!"open-source".equals(product.edition()))product.requireValid(env.getProperty("plugin-platform.site-host",""));
            if("upstream".equals(route.connectorKind))try{Class.forName("com.kuocai.cdn.channel.UpstreamService");}catch(ClassNotFoundException e){throw new IllegalArgumentException("PROVIDER_NATIVE_UPSTREAM_OWNER_UNAVAILABLE");}
            return; // The immutable native account target is checked separately by the actual owner.
        }
        if("channel".equals(product.edition()))throw new IllegalArgumentException("CHANNEL_DIRECT_PROVIDER_DENIED");
        if("open-source".equals(product.edition()))return;
        product.requireValid(env.getProperty("plugin-platform.site-host",""));
        try{
            Class<?> type=Class.forName("com.kuocai.cdn.license.LicenseService");Object service=SpringUtil.getBean(type);Object state=type.getMethod("getState").invoke(service);
            @SuppressWarnings("unchecked") Set<String> authorized=(Set<String>)state.getClass().getMethod("getAuthorizedVendors").invoke(state);
            if(!authorized.contains(route.routeId))throw new IllegalArgumentException("EXACT_PROVIDER_LICENSE_REQUIRED: "+route.routeId);
        }catch(ReflectiveOperationException e){throw new IllegalArgumentException("Native provider licensing unavailable",e);}
    }
    public void current(ResolvedRoute expected,String operation){
        ResolvedRoute found=null;for(ResolvedRoute candidate:agent.registrations())if(expected.routeId.equals(candidate.routeId))found=candidate;
        if(found==null||!found.revision.equals(expected.revision)||!found.connectorKind.equals(expected.connectorKind))throw new IllegalArgumentException("PROVIDER_REVISION_FENCE_CHANGED");require(found);found.require(operation);
    }
}
