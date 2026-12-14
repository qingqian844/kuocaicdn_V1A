package com.kuocai.cdn.service.factory;

import com.kuocai.cdn.enumeration.domainmerage.route.CdnOperationRoute;
import com.kuocai.cdn.service.domain.operation.ICdnPlatformService;

public class CdnPlatformFactory {


    /**
     * 获取Cdn平台
     *
     * @param route 线路
     * @return ICdnPlatformService
     */
    public static ICdnPlatformService getCdnPlatform(String route) {
        if (com.kuocai.cdn.plugin.adapter.ProviderRegistry.isPlugin(route)) return com.kuocai.cdn.plugin.adapter.ProviderRegistry.current().operation(route);
        CdnOperationRoute cdnOperationRoute = CdnOperationRoute.convert(route);
        // 默认返回
        return com.kuocai.cdn.plugin.adapter.ProviderRegistry.guardNativeOperation(route,cdnOperationRoute.getServiceSupplier().get());
    }
}
