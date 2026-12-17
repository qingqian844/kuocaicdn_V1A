package com.kuocai.cdn.plugin;
import org.springframework.stereotype.Component;
/** The open edition never acquires a commercial product-license prerequisite. */
@Component
public class PluginProductPolicy {
    public String edition(){return "open-source";}
    public String productBuild(){return "K3.0.1";}
    public String profile(){return "open-source";}
    public void requireValid(String host){ /* native open-source permission policy remains authoritative */ }
    public static String gatewayBuild(org.springframework.core.env.Environment environment,PluginProductPolicy policy){
        String version=policy.productBuild();
        String build=version;
        if("K3.0.1".equals(version)){
            boolean open="open-source".equals(policy.edition());
            build=environment.getProperty("plugin-platform.gateway-build",open?"K3.0.0":"2.2.1.0");
            if(!version.equals(build)&&!(open?java.util.Arrays.asList("K3.0.0","K2.2.1.0").contains(build):"2.2.1.0".equals(build)))
                throw new IllegalArgumentException("网关版本与产品类型不匹配");
        }
        return build;
    }
}
