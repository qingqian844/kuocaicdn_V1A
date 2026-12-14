package com.kuocai.cdn.plugin.events;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeEventReadinessScannerTest {
    static final String BINDING="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    JdbcTemplate jdbc;NativeEventStore store;TransactionTemplate tx;AtomicLong now;CdnDomainService domains;NativeEventAccess access;NativeEventReadinessScanner scanner;CdnDomain domain;
    @BeforeEach void setup() throws Exception {
        JdbcDataSource source=new JdbcDataSource();source.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");jdbc=new JdbcTemplate(source);DataSourceTransactionManager manager=new DataSourceTransactionManager(source);tx=new TransactionTemplate(manager);now=new AtomicLong(1792310400000L);store=new NativeEventStore(jdbc,"site.example",now::get);store.initialize();jdbc.execute("CREATE TABLE cdn_domain(id BIGINT PRIMARY KEY, domain_status VARCHAR(32))");jdbc.update("INSERT INTO cdn_domain VALUES(42,'configuring')");
        domain=new CdnDomain();domain.setId(42L);domain.setUserId(2L);domain.setDomainStatus("configuring");domains=mock(CdnDomainService.class);when(domains.queryById(42L)).thenReturn(domain);access=mock(NativeEventAccess.class);when(access.fingerprint(any(CdnDomain.class))).thenReturn(BINDING);when(access.probe(any(CdnDomain.class))).thenReturn(new NativeEventAccess.Observation(true,"on"));scanner=new NativeEventReadinessScanner(store,domains,access,manager);
    }
    private void pending(String topic){tx.execute(status->{JSONObject detail=new JSONObject();if(NativeEventStore.CHANGED.equals(topic)){detail.put("action","origin.range.set");detail.put("status","on");}store.pending(42,topic,"9","2",detail,BINDING);return null;});}
    @Test void trustedScannerConfirmsWithoutUserPollingOrWritingOriginalResource(){pending(NativeEventStore.CREATED);scanner.tick();assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));assertEquals("configuring",jdbc.queryForObject("SELECT domain_status FROM cdn_domain WHERE id=42",String.class));verify(domains,never()).save(any());scanner.tick();assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));}
    @Test void staleReadinessLeaseCannotPublishAfterRestartReclaim(){pending(NativeEventStore.CREATED);Map<String,Object> old=tx.execute(status->store.claimPending());now.addAndGet(120001);Map<String,Object> replacement=tx.execute(status->store.claimPending());scanner.inspect(old);assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));scanner.inspect(replacement);assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));scanner.inspect(replacement);assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));}
    @Test void revokedProviderOrProductNeverRunsAdapterForPendingConfirmation() throws Exception {pending(NativeEventStore.CREATED);doThrow(new IllegalArgumentException("provider disabled")).when(access).require(domain);scanner.tick();verify(access,never()).probe(any());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));assertEquals("NATIVE_READINESS_UNAVAILABLE",jdbc.queryForObject("SELECT last_error FROM plugin_native_event_pending",String.class));}
    @Test void ownershipAndBindingChangeCannotConfirmOldOperation() throws Exception {pending(NativeEventStore.CREATED);domain.setUserId(3L);scanner.tick();verify(access,never()).probe(any());assertEquals("RESOURCE_BINDING_CHANGED",jdbc.queryForObject("SELECT last_error FROM plugin_native_event_pending",String.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));}
    @Test void nativeNotReadyOrRangeMismatchStaysPendingWithExplicitReason() throws Exception {pending(NativeEventStore.CHANGED);when(access.probe(domain)).thenReturn(new NativeEventAccess.Observation(false,null));scanner.tick();assertEquals("NATIVE_NOT_READY",jdbc.queryForObject("SELECT last_error FROM plugin_native_event_pending",String.class));now.addAndGet(30001);when(access.probe(domain)).thenReturn(new NativeEventAccess.Observation(true,"off"));scanner.tick();assertEquals("RANGE_READBACK_MISMATCH",jdbc.queryForObject("SELECT last_error FROM plugin_native_event_pending",String.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));now.addAndGet(30001);when(access.probe(domain)).thenReturn(new NativeEventAccess.Observation(true,"on"));scanner.tick();assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));}
    @Test void boundedDeadlineBecomesDeadLetterAndOperatorReplayPreservesOriginalOperation(){pending(NativeEventStore.CREATED);Map<String,Object> original=jdbc.queryForMap("SELECT * FROM plugin_native_event_pending");now.addAndGet(86400001);scanner.tick();assertEquals("DEAD_LETTER",jdbc.queryForObject("SELECT state FROM plugin_native_event_pending",String.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));assertTrue(store.replayPending(42,NativeEventStore.CREATED));Map<String,Object> replay=jdbc.queryForMap("SELECT * FROM plugin_native_event_pending");assertEquals(original.get("operation_id"),replay.get("operation_id"));assertEquals(original.get("created_at"),replay.get("created_at"));scanner.tick();assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));}
}
