package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import java.util.*;

/** Immutable, reviewed agent registration. It grants no native license or resource access. */
public final class ResolvedRoute {
    public final String routeId, pluginId, providerId, revision, connectorKind, status;
    public final Set<String> operations;
    public static final Set<String> CATALOG = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "domain.create", "domain.get", "domain.config.get", "domain.delete", "domain.enable", "domain.disable",
        "config.save", "config.ipv6", "config.saveSourceStationConfig", "config.change", "config.saveOriginProtocol",
        "config.saveOriginRequestUrlRewrite", "config.saveAdvancedReturnSource", "config.saveRangeSwitch",
        "config.saveRangeVerifyETag", "config.saveOriginHost", "config.saveRangeTimeOut", "config.saveOriginFollowRedirect",
        "config.saveOriginRequestHeader", "config.httpsConfiguration", "config.httpsConfigurationOther", "config.forcedToJump",
        "config.saveCacheRules", "config.saveIgnoreQueryString", "config.saveCacheFollowOriginStatusSwitch", "config.saveErrorCodeCache",
        "config.saveHotlinkPrevention", "config.saveIpBlackWhiteList", "config.saveUserAgentFilter", "config.saveUrlAuth",
        "config.saveHttpHeader", "config.saveCustomErrorPageConfiguration", "config.saveCompress", "config.saveAttackProtection",
        "cache.refresh", "cache.preheat", "cache.task", "usage.query", "usage.status", "usage.top"
    )));
    public static boolean isPlugin(String route) { return route != null && route.startsWith("plugin:"); }
    public static boolean validId(String route) { return route != null && route.length() <= 64 && route.matches("plugin:[a-z0-9][a-z0-9.-]{0,39}:[a-z][a-z0-9-]{0,23}"); }
    public ResolvedRoute(JSONObject json) {
        routeId=json.getString("routeId"); pluginId=json.getString("pluginId"); providerId=json.getString("providerId");
        revision=json.getString("revision"); connectorKind=json.getString("connectorKind"); status=json.getString("status");
        if(!validId(routeId) || !routeId.equals("plugin:"+pluginId+":"+providerId) || !(json.get("revision") instanceof String) || !revision.matches("0|[1-9][0-9]{0,15}")
            || !Arrays.asList("direct","upstream","self-hosted").contains(connectorKind) || !Arrays.asList("active","draining","disabled").contains(status))
            throw new IllegalArgumentException("Invalid reviewed provider registration");
        JSONArray declared=json.getJSONArray("operations");
        if(declared==null || declared.isEmpty() || declared.size()>CATALOG.size())throw new IllegalArgumentException("Provider operations required");
        Set<String> selected=new LinkedHashSet<>();
        for(Object action:declared)if(!(action instanceof String)||!CATALOG.contains(action)||!selected.add((String)action))throw new IllegalArgumentException("Unsupported or duplicate provider operation");
        operations=Collections.unmodifiableSet(selected);
    }
    public void require(String operation) {
        if(!operations.contains(operation))throw new IllegalArgumentException("PROVIDER_OPERATION_UNSUPPORTED: "+operation);
        if("disabled".equals(status))throw new IllegalArgumentException("PROVIDER_DISABLED_RECONCILIATION_REQUIRED");
        if("draining".equals(status)&&!(operation.startsWith("usage.")||Arrays.asList("domain.get","domain.config.get","domain.delete","domain.disable","cache.task").contains(operation)))
            throw new IllegalArgumentException("PROVIDER_DRAINING");
    }
}
