package com.kuocai.cdn.service;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.plugin.adapter.ProviderDnsTransport;
import com.kuocai.cdn.service.usage.UsageJson;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
/** Independent source closure vs original financial owner vs actual DNS. Every external observation is a declared local fixture. */
class BodyIoFinalityFenceTest {
 BodyIoReadFixture b;@BeforeEach void setup()throws Exception{b=new BodyIoReadFixture();b.store.ingest(b.node,SelfHostedBodyIoStore.producerCanonical(b.packet));b.cleanup();assertTrue(b.assignments.beginRetirement(1L));b.f.jdbc.update("UPDATE self_hosted_node SET applied_config_version=desired_config_version");}
 @AfterEach void close(){b.close();}
 JSONObject drain(boolean gone,boolean fsync){return b.drainPacket(gone,fsync);}
 @Test void producerExitAndApplyCannotReplaceActualFsyncSidecar(){b.store.ingest(b.node,SelfHostedBodyIoStore.producerCanonical(drain(true,false)));assertThrows(RuntimeException.class,()->b.f.tx.execute(s->b.finality.requireDrained(b.identity.generationId)));assertEquals(0,b.f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_body_io_finality",Integer.class));}
 @Test void terminalFsyncStillNeedsTheOriginallyObservedLiveProcessToBeGone(){b.store.ingest(b.node,SelfHostedBodyIoStore.producerCanonical(drain(false,true)));assertThrows(RuntimeException.class,()->b.f.tx.execute(s->b.finality.requireDrained(b.identity.generationId)));assertEquals(0,b.f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_body_io_finality",Integer.class));}
 @Test void actualLocalDrainProofDoesNotFabricateFinancialConsumptionOrCallDns(){b.store.ingest(b.node,SelfHostedBodyIoStore.producerCanonical(drain(true,true)));JSONObject proof=b.f.tx.execute(s->b.finality.requireDrained(b.identity.generationId));assertEquals(b.identity.generationId,proof.getString("generationId"));assertEquals(1,b.f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_body_io_finality",Integer.class));ProviderDnsTransport dns=mock(ProviderDnsTransport.class);SelfHostedBodyIoCleanupService cleanup=new SelfHostedBodyIoCleanupService(b.f.jdbc,b.gen,b.finality,dns,b.f.context.getDefaultListableBeanFactory().getBeanProvider(SelfHostedCdnService.class),b.f.context.getDefaultListableBeanFactory().getBeanProvider(CdnDomainService.class),b.f.manager);cleanup.initialize();RuntimeException financialHold=assertThrows(RuntimeException.class,()->cleanup.clean(b.identity.generationId,true));assertEquals("BODY_IO_ORIGINAL_OWNER_CONTINUOUS_CONSUMPTION_REQUIRED",financialHold.getMessage());verifyNoInteractions(dns);assertEquals(0,b.f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_body_io_dns_cleanup",Integer.class));assertEquals(1,b.f.jdbc.queryForObject("SELECT COUNT(*) FROM cdn_domain",Integer.class));assertEquals(1,b.f.jdbc.queryForObject("SELECT COUNT(*) FROM self_hosted_domain_config",Integer.class));}
}
