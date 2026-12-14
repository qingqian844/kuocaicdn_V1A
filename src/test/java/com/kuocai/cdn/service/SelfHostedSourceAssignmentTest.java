package com.kuocai.cdn.service;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.service.usage.NativeResourceIdentity;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import java.util.*;
import java.util.concurrent.*;
import java.sql.SQLException;
import static org.junit.jupiter.api.Assertions.*;

/** Real H2 host assignment transactions and the actual generation owner. No Linux/body-I/O claim. */
class SelfHostedSourceAssignmentTest {
    JdbcTemplate jdbc; TransactionTemplate tx; NativeResourceGenerationService generations;
    SelfHostedSourceAssignmentService assignments; MockEnvironment env;
    CdnDomain domain; SelfHostedDomainConfig config; NativeResourceIdentity identity; SelfHostedNode node;
    volatile boolean currentParentVerifierEntered; volatile Long currentParentVerifierParent;
    @BeforeEach void setup() {
        DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        ds.setDriverClassName("org.h2.Driver"); jdbc=new JdbcTemplate(ds); DataSourceTransactionManager manager=new DataSourceTransactionManager(ds); tx=new TransactionTemplate(manager);
        jdbc.execute("CREATE TABLE cdn_domain(id BIGINT PRIMARY KEY,user_id BIGINT,domain_name VARCHAR(253),route VARCHAR(64))");
        jdbc.execute("CREATE TABLE self_hosted_domain_config(id BIGINT PRIMARY KEY,cdn_domain_id BIGINT,node_group_id BIGINT,desired_config_version BIGINT,status VARCHAR(32))");
        jdbc.execute("CREATE TABLE self_hosted_node(id BIGINT PRIMARY KEY,enabled INT,desired_config_version BIGINT)");
        jdbc.execute("CREATE TABLE self_hosted_group_node(group_id BIGINT,node_id BIGINT,PRIMARY KEY(group_id,node_id))");
        jdbc.execute("CREATE TABLE cdn_domain_route_binding(id BIGINT PRIMARY KEY,domain_id BIGINT,local_domain_id BIGINT,user_id BIGINT,route VARCHAR(64),status VARCHAR(32))");
        generations=new NativeResourceGenerationService(jdbc,manager) {
            @Override public void requireCurrentSelfHostedSourceParent(NativeResourceIdentity expected,Long lockedParent) {
                currentParentVerifierEntered=true; currentParentVerifierParent=lockedParent;
                super.requireCurrentSelfHostedSourceParent(expected,lockedParent);
            }
        }; generations.initialize();
        env=new MockEnvironment().withProperty("plugin-platform.native-source-measurement-enabled","true");
        assignments=new SelfHostedSourceAssignmentService(jdbc,generations,env,manager); assignments.initialize();
        NativeResourceGenerationService.Creation birth=generations.reserveSelfHostedCreation(9L,"self_hosted","source.example.test","actual-create:"+UUID.randomUUID());
        domain=CdnDomain.builder().id(11L).userId(9L).domainName("source.example.test").route("self_hosted").build();
        config=SelfHostedDomainConfig.builder().id(21L).cdnDomainId(11L).nodeGroupId(31L).desiredConfigVersion(1L).status("enabled").build();
        node=SelfHostedNode.builder().id(41L).enabled(1).desiredConfigVersion(8L).build();
        jdbc.update("INSERT INTO cdn_domain VALUES(11,9,'source.example.test','self_hosted')"); jdbc.update("INSERT INTO self_hosted_domain_config VALUES(21,11,31,1,'enabled')");
        jdbc.update("INSERT INTO self_hosted_node VALUES(41,1,8)"); jdbc.update("INSERT INTO self_hosted_group_node VALUES(31,41)");
        identity=tx.execute(s->generations.commitCreation(birth,11L));
        tx.execute(s->{assignments.onConfigCreated(domain,config); return null;});
    }
    JSONObject item(String origin) { JSONObject value=new JSONObject(true);value.put("domainName",domain.getDomainName());value.put("originAddress",origin);value.put("privateKey","fixture-secret-key-never-persisted");return value; }
    JSONObject fetch(String origin) { return assignments.assignmentForConfig(node,domain,config,item(origin)); }
    @Test void creationAndFetchKeepSameHostEpochWithoutClaimingObservedCoverage() {
        JSONObject a=fetch("192.0.2.1"),b=fetch("192.0.2.1");assertEquals(a,b);assertEquals(identity.generationId,a.getString("generationId"));assertEquals("awaiting-body-io-observation",a.getString("measurementState"));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_source_assignment",Integer.class));assertFalse(a.toJSONString().contains("fixture-secret-key"));
        String persisted=JSON.toJSONString(jdbc.queryForList("SELECT * FROM kc_native_source_assignment"));assertFalse(persisted.contains("fixture-secret-key"));assertFalse(persisted.contains("192.0.2.1"));assertEquals(64,a.getString("configDigest").length());
    }
    @Test void actualDerivedConfigChangesMintRevisionButKeepAllOldAssignmentsAndStream() {
        JSONObject a=fetch("192.0.2.1"),b=fetch("192.0.2.2"),c=fetch("192.0.2.1");assertEquals("1",a.getString("configRevision"));assertEquals("2",b.getString("configRevision"));assertEquals("3",c.getString("configRevision"));assertEquals(a.get("streamId"),c.get("streamId"));assertEquals(a.get("hostEpoch"),b.get("hostEpoch"));assertNotEquals(a.get("assignmentId"),c.get("assignmentId"));assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_source_assignment",Integer.class));
    }
    @Test void unrelatedGlobalNodeVersionDoesNotCreateAnotherAssignment() {
        JSONObject a=fetch("192.0.2.1");jdbc.update("UPDATE self_hosted_node SET desired_config_version=99 WHERE id=41");node.setDesiredConfigVersion(99L);assertEquals(a,fetch("192.0.2.1"));
    }
    @Test void unknownFinancialAdmissionCannotBlockStableConfigurationOrClearTheFinancialFence() {
        JSONObject before=fetch("192.0.2.1");jdbc.update("UPDATE kc_native_billing_guard SET admission_state='unknown',admission_token='retained-token' WHERE user_id=9");assertEquals(before,fetch("192.0.2.1"));assertEquals("unknown",jdbc.queryForObject("SELECT admission_state FROM kc_native_billing_guard WHERE user_id=9",String.class));assertEquals("retained-token",jdbc.queryForObject("SELECT admission_token FROM kc_native_billing_guard WHERE user_id=9",String.class));
    }
    @Test void physicallyDeletedNodeIsFrozenAsMissingWhileExistingNodesStillGetStop() {
        fetch("192.0.2.1");jdbc.update("INSERT INTO self_hosted_node VALUES(42,1,2)");jdbc.update("INSERT INTO self_hosted_group_node VALUES(31,42)");SelfHostedNode other=SelfHostedNode.builder().id(42L).enabled(1).build();assignments.assignmentForConfig(other,domain,config,item("192.0.2.1"));jdbc.update("DELETE FROM self_hosted_node WHERE id=41");assertTrue(assignments.beginRetirement(11L));assertEquals("NODE_IDENTITY_MISSING",jdbc.queryForObject("SELECT state FROM kc_native_source_stop WHERE node_id=41",String.class));assertEquals(0L,jdbc.queryForObject("SELECT stop_config_version FROM kc_native_source_stop WHERE node_id=41",Long.class));assertEquals(3L,jdbc.queryForObject("SELECT desired_config_version FROM self_hosted_node WHERE id=42",Long.class));assertEquals(1,assignments.retirementCommands(other).size());assertEquals(2,JSONArray.parseArray(jdbc.queryForObject("SELECT assignment_set_json FROM kc_native_source_retirement",String.class)).size());
    }
    @Test void nativeConfigRevisionChangeKeepsPhysicalGenerationAndHostStream() {
        JSONObject a=fetch("192.0.2.1");jdbc.update("UPDATE self_hosted_domain_config SET desired_config_version=2 WHERE id=21");config.setDesiredConfigVersion(2L);JSONObject b=fetch("192.0.2.1");assertEquals(a.get("generationId"),b.get("generationId"));assertEquals(a.get("hostEpoch"),b.get("hostEpoch"));assertEquals("2",b.getString("nativeConfigRevision"));assertEquals("2",b.getString("configRevision"));
    }
    @Test void nodeRemovedFromGroupStillReceivesFrozenStopAndActualVersionBump() {
        fetch("192.0.2.1");jdbc.update("DELETE FROM self_hosted_group_node WHERE node_id=41");assertTrue(assignments.beginRetirement(11L));assertEquals(9L,jdbc.queryForObject("SELECT desired_config_version FROM self_hosted_node WHERE id=41",Long.class));JSONArray commands=assignments.retirementCommands(node);assertEquals(1,commands.size());assertEquals(1,commands.getJSONObject(0).getJSONArray("assignments").size());assertEquals("9",commands.getJSONObject(0).getString("stopConfigVersion"));
        assertTrue(assignments.beginRetirement(11L));assertEquals(commands,assignments.retirementCommands(node));assertEquals(9L,jdbc.queryForObject("SELECT desired_config_version FROM self_hosted_node WHERE id=41",Long.class));assertNull(fetch("192.0.2.1"));
    }
    @Test void disabledFeatureCannotMintAssignmentAndPreviouslyFrozenStopIsStillVisible() {
        assertTrue(assignments.beginRetirement(11L));env.withProperty("plugin-platform.native-source-measurement-enabled","false");assertNull(fetch("192.0.2.1"));assertEquals(1,assignments.retirementCommands(node).size());assertFalse(assignments.beginRetirement(999L));
    }
    @Test void groupChangeDisabledNodeAndChangedOwnerCannotFetchTrustedAssignment() {
        jdbc.update("DELETE FROM self_hosted_group_node WHERE node_id=41");assertThrows(IllegalStateException.class,()->fetch("192.0.2.1"));jdbc.update("INSERT INTO self_hosted_group_node VALUES(31,41)");jdbc.update("UPDATE self_hosted_node SET enabled=0 WHERE id=41");assertThrows(IllegalStateException.class,()->fetch("192.0.2.1"));jdbc.update("UPDATE self_hosted_node SET enabled=1 WHERE id=41");jdbc.update("UPDATE cdn_domain SET user_id=10 WHERE id=11");assertThrows(IllegalStateException.class,()->fetch("192.0.2.1"));
    }
    @Test void failedVersionBumpRollsBackFrozenIntentAndEveryNode() {
        jdbc.update("INSERT INTO self_hosted_node VALUES(42,1,?)",Long.MAX_VALUE);jdbc.update("INSERT INTO self_hosted_group_node VALUES(31,42)");SelfHostedNode other=SelfHostedNode.builder().id(42L).enabled(1).build();assignments.assignmentForConfig(other,domain,config,item("192.0.2.1"));assertThrows(ArithmeticException.class,()->assignments.beginRetirement(11L));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_source_retirement",Integer.class));assertEquals(8L,jdbc.queryForObject("SELECT desired_config_version FROM self_hosted_node WHERE id=41",Long.class));assertEquals("allocating",jdbc.queryForObject("SELECT state FROM kc_native_source_scope",String.class));
    }
    @Test void legacyConfigNeverGetsGenesisByReadingDesiredConfig() {
        jdbc.update("INSERT INTO cdn_domain VALUES(12,9,'legacy.example.test','self_hosted')");jdbc.update("INSERT INTO self_hosted_domain_config VALUES(22,12,31,1,'enabled')");CdnDomain legacy=CdnDomain.builder().id(12L).userId(9L).domainName("legacy.example.test").route("self_hosted").build();SelfHostedDomainConfig old=SelfHostedDomainConfig.builder().id(22L).cdnDomainId(12L).nodeGroupId(31L).desiredConfigVersion(1L).build();assertNull(assignments.assignmentForConfig(node,legacy,old,item("192.0.2.1")));assertFalse(assignments.beginRetirement(12L));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_resource_generation",Integer.class));
    }
    @Test void controlledMultiParentNeedsExactPersistedPhysicalBinding() {
        jdbc.update("INSERT INTO cdn_domain VALUES(13,9,'source.example.test','multi_cdn')");jdbc.update("INSERT INTO cdn_domain_route_binding VALUES(51,13,11,9,'self_hosted','active')");jdbc.update("INSERT INTO kc_native_resource_binding(parent_domain_id,binding_id,generation_id,native_domain_id,native_config_id,route_id,state) VALUES(13,51,?,11,21,'self_hosted','active')",identity.generationId);jdbc.update("DELETE FROM cdn_domain WHERE id=11");CdnDomain parent=CdnDomain.builder().id(13L).userId(9L).domainName("source.example.test").route("multi_cdn").build();assertNotNull(assignments.assignmentForConfig(node,parent,config,item("192.0.2.1")));jdbc.update("UPDATE cdn_domain_route_binding SET local_domain_id=999 WHERE id=51");assertThrows(IllegalStateException.class,()->assignments.assignmentForConfig(node,parent,config,item("192.0.2.1")));
    }
    @Test void aPreLockRepeatableReadSnapshotCannotFreezeTheFormerCanonicalParent() throws Exception {
        jdbc.update("INSERT INTO cdn_domain VALUES(13,9,'source.example.test','multi_cdn')");
        jdbc.update("INSERT INTO cdn_domain VALUES(14,9,'source.example.test','multi_cdn')");
        jdbc.update("INSERT INTO cdn_domain_route_binding VALUES(51,13,11,9,'self_hosted','active')");
        jdbc.update("INSERT INTO kc_native_resource_binding(parent_domain_id,binding_id,generation_id,native_domain_id,native_config_id,route_id,state) VALUES(13,51,?,11,21,'self_hosted','active')",identity.generationId);
        TransactionTemplate reader=new TransactionTemplate(tx.getTransactionManager());
        reader.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        CountDownLatch snapshotRead=new CountDownLatch(1),remapped=new CountDownLatch(1);
        ExecutorService pool=Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> retiring=pool.submit(()->reader.execute(status->{
                assertEquals(13L,jdbc.queryForObject("SELECT parent_domain_id FROM kc_native_resource_binding WHERE binding_id=51",Long.class));
                snapshotRead.countDown();
                try {if(!remapped.await(5,TimeUnit.SECONDS))throw new IllegalStateException("fixture remap deadline");}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}
                return assignments.beginRetirement(11L);
            }));
            assertTrue(snapshotRead.await(5,TimeUnit.SECONDS));
            tx.execute(status->{
                NativeBillingExecutionReceiptService.lockRetirementAdmission(jdbc,9L);
                jdbc.queryForList("SELECT id FROM cdn_domain WHERE id IN (13,14) ORDER BY id FOR UPDATE");
                jdbc.update("UPDATE cdn_domain_route_binding SET domain_id=14 WHERE id=51");
                jdbc.update("UPDATE kc_native_resource_binding SET parent_domain_id=14 WHERE binding_id=51");
                return null;
            });
            remapped.countDown();
            ExecutionException refusal=assertThrows(ExecutionException.class,()->retiring.get(5,TimeUnit.SECONDS));
            assertTrue(currentParentVerifierEntered,"Actual post-parent current verifier must have been entered");
            assertEquals(13L,currentParentVerifierParent,"The old hint must remain the only selected parent");
            Throwable cause=refusal.getCause();
            if(cause instanceof IllegalStateException) {
                assertEquals("NATIVE_SOURCE_CURRENT_PARENT_CHANGED",cause.getMessage());
                System.out.println("RR_CURRENT_PARENT_REFUSAL=EXPLICIT_CURRENT_PARENT_CHANGED");
            } else {
                assertTrue(cause instanceof org.springframework.dao.DataAccessException,"Unexpected non-verifier failure: "+cause);
                Throwable sqlCause=cause;
                while(sqlCause!=null&&!(sqlCause instanceof SQLException))sqlCause=sqlCause.getCause();
                assertNotNull(sqlCause,"Expected actual H2 RR serialization conflict");
                assertEquals("40001",((SQLException)sqlCause).getSQLState());
                assertTrue(cause.getMessage().contains("SELECT * FROM kc_native_resource_binding WHERE native_config_id=? ORDER BY binding_id FOR UPDATE"),"Conflict must originate in actual verifier binding lock: "+cause);
                System.out.println("RR_CURRENT_PARENT_REFUSAL=H2_SQLSTATE_40001_CURRENT_BINDING_LOCK;EXPLICIT_REASON_NOT_REACHED");
            }
            assertEquals(14L,jdbc.queryForObject("SELECT parent_domain_id FROM kc_native_resource_binding WHERE binding_id=51",Long.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_source_retirement",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_source_stop",Integer.class));
            assertEquals(8L,jdbc.queryForObject("SELECT desired_config_version FROM self_hosted_node WHERE id=41",Long.class));
        } finally {
            remapped.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));
        }
    }
}
