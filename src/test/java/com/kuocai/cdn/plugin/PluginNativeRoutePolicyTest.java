package com.kuocai.cdn.plugin;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainRouteBindingService;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class PluginNativeRoutePolicyTest {
    @Test void absentUpstreamCannotBeInventedAndExpandedSelfHostedBindingsMustMatch(){
        CdnDomainRouteBindingService bindings=mock(CdnDomainRouteBindingService.class);PluginNativeRoutePolicy policy=new PluginNativeRoutePolicy(bindings);CdnDomain parent=new CdnDomain(),self=new CdnDomain(),vendor=new CdnDomain();self.setRoute("self_hosted_overseas");vendor.setRoute("huawei");
        assertThrows(IllegalArgumentException.class,()->policy.require(parent,"upstream"));when(bindings.expandForStatistics(Collections.singletonList(parent))).thenReturn(Arrays.asList(self,vendor));assertThrows(IllegalArgumentException.class,()->policy.require(parent,"self-hosted"));
        when(bindings.expandForStatistics(Collections.singletonList(parent))).thenReturn(Collections.singletonList(self));assertEquals(self,policy.require(parent,"self-hosted").get(0));
    }
}
