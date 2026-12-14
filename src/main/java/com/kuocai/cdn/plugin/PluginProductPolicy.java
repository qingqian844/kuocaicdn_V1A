package com.kuocai.cdn.plugin;
import org.springframework.stereotype.Component;
/** The open edition never acquires a commercial product-license prerequisite. */
@Component
public class PluginProductPolicy {
    public String edition(){return "open-source";}
    public String productBuild(){return "K3.0.0";}
    public void requireValid(String host){ /* native open-source permission policy remains authoritative */ }
}
