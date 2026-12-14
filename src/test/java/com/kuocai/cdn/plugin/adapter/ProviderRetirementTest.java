package com.kuocai.cdn.plugin.adapter;

import cn.hutool.core.date.DateTime;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.factory.*;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProviderRetirementTest {
    ProviderFactoryIntegrationTest f;
    @BeforeEach void setup()throws Exception{f=new ProviderFactoryIntegrationTest();f.setup();
        // The older factory-only fixture omitted native child identity columns; prepare reads the real table shape.
        f.jdbc.execute("ALTER TABLE cdn_domain_route_binding ADD COLUMN id BIGINT");
        f.jdbc.execute("ALTER TABLE cdn_domain_route_binding ADD COLUMN vendor_account_id BIGINT");
        f.jdbc.execute("ALTER TABLE cdn_domain_route_binding ADD COLUMN local_domain_id BIGINT");
        ProviderRetirement retirement=new ProviderRetirement(f.store,f.dao,f.environment,f.transactionManager);f.context.registerBean(ProviderRetirement.class,()->retirement);}
    @AfterEach void stop(){f.stop();}
    @Test void controllerDeleteRetainsOriginalBillingEnumerationAndDoesNotRepeatRemoteEffect()throws Exception{
        String route=f.install("retire.native");com.kuocai.cdn.controller.rest.CdnDomainController controller=f.controller(route);controller.create("retire.example.com","web","mainland_china","domain","origin.example.com","http",80,443,"origin.example.com",100,"ticket");CdnDomain d=f.domains.queryByDomainName("retire.example.com");
        assertNotEquals("SUCCESS",controller.delete(d.getId()).getCode());assertEquals(1,f.domains.queryAll().size());assertEquals(d.getId(),f.domains.queryByDomainNames(d.getDomainName()).get(0).getId());assertEquals("offline",f.dao.selectById(d.getId()).getDomainStatus());assertEquals(1,f.store.refs(route).getLongValue("pendingRetirements"));assertFalse(f.store.refs(route).getBooleanValue("canUninstall"));int calls=f.requests.size();
        assertNotEquals("SUCCESS",controller.delete(d.getId()).getCode());assertEquals(calls,f.requests.size());f.environment.withProperty("plugin-platform.dynamic-providers-enabled","false");assertThrows(Exception.class,()->f.domains.deleteByIds(Collections.singletonList(d.getId())));assertThrows(Exception.class,()->f.domains.deleteById(d.getId()));f.environment.withProperty("plugin-platform.dynamic-providers-enabled","true");assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_retirement",Integer.class));
        DateTime start=new DateTime(System.currentTimeMillis()-7200000),end=new DateTime(start.getTime()+3600000);assertEquals(10,f.resource(route,d.getDomainName(),start,end).getJSONObject("resource_summary").getLongValue("flux"));assertEquals(1,f.store.refs(route).getLongValue("pendingRetirements"));
    }
    @Test void partialCachedMetricsAreRefetchedAndRecoveredWithoutDuplicatingExistingUsage()throws Exception{
        String route=f.install("repair.metrics");CdnDomain d=CdnPlatformFactory.getCdnPlatform(route).create(9L,"metrics.example.com","web","mainland_china","domain","origin.example.com");DateTime start=new DateTime(System.currentTimeMillis()-7200000),end=new DateTime(start.getTime()+3600000);f.minimumFactsOnly=true;
        assertThrows(Exception.class,()->f.resource(route,d.getDomainName(),start,end));assertEquals(3,f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_fact",Integer.class));assertEquals(1,f.store.refs(route).getLongValue("pendingMeterWindows"));assertEquals(1,f.usageCalls.get());
        f.minimumFactsOnly=false;assertEquals(10,f.resource(route,d.getDomainName(),start,end).getJSONObject("resource_summary").getLongValue("flux"));assertEquals(2,f.usageCalls.get());assertEquals(10L,f.jdbc.queryForObject("SELECT SUM(value_num) FROM kc_plugin_provider_fact WHERE metric='edge.bytes'",Long.class));assertEquals(0,f.store.refs(route).getLongValue("pendingMeterWindows"));int calls=f.requests.size();f.resource(route,d.getDomainName(),start,end);assertEquals(calls,f.requests.size());
    }
    @Test void disabledRegistrationReadsOnlyValidatedHistoricalFactsAndMissingWindowStaysDurablyPending()throws Exception{
        String route=f.install("disabled.history");CdnDomain d=CdnPlatformFactory.getCdnPlatform(route).create(9L,"history.example.com","web","mainland_china","domain","origin.example.com");DateTime start=new DateTime(System.currentTimeMillis()-10800000),end=new DateTime(start.getTime()+3600000);f.resource(route,d.getDomainName(),start,end);f.registrations.get(0).put("status","disabled");int calls=f.requests.size();assertEquals(10,f.resource(route,d.getDomainName(),start,end).getJSONObject("resource_summary").getLongValue("flux"));assertEquals(calls,f.requests.size());
        assertThrows(Exception.class,()->f.resource(route,d.getDomainName(),end,new DateTime(end.getTime()+3600000)));assertEquals(calls,f.requests.size());assertEquals(1,f.store.refs(route).getLongValue("pendingMeterWindows"));assertFalse(f.store.refs(route).getBooleanValue("canUninstall"));
    }
}
