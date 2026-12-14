package com.kuocai.cdn.service;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.service.usage.*;
import org.junit.jupiter.api.*;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real SQL original-create/commit/issuance linkage with an explicit clock fixture. No physical birth proof. */
class SelfHostedSourceBirthTest {
    JdbcTemplate jdbc;TransactionTemplate tx;GenericApplicationContext context;
    NativeResourceGenerationService generations;SelfHostedSourceBirthService births;
    SelfHostedSourceAssignmentService assignments;MockEnvironment env;FixtureClock clock;
    CdnDomain domain;SelfHostedDomainConfig config;SelfHostedNode node;

    @BeforeEach void setup(){
        DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");ds.setDriverClassName("org.h2.Driver");
        jdbc=new JdbcTemplate(ds);DataSourceTransactionManager manager=new DataSourceTransactionManager(ds);tx=new TransactionTemplate(manager);
        jdbc.execute("CREATE TABLE cdn_domain(id BIGINT PRIMARY KEY,user_id BIGINT,domain_name VARCHAR(253),route VARCHAR(64))");
        jdbc.execute("CREATE TABLE self_hosted_domain_config(id BIGINT PRIMARY KEY,cdn_domain_id BIGINT,node_group_id BIGINT,desired_config_version BIGINT,status VARCHAR(32))");
        jdbc.execute("CREATE TABLE self_hosted_node(id BIGINT PRIMARY KEY,enabled INT,desired_config_version BIGINT)");
        jdbc.execute("CREATE TABLE self_hosted_group_node(group_id BIGINT,node_id BIGINT,PRIMARY KEY(group_id,node_id))");
        jdbc.execute("CREATE TABLE cdn_domain_route_binding(id BIGINT PRIMARY KEY,domain_id BIGINT,local_domain_id BIGINT,user_id BIGINT,route VARCHAR(64),status VARCHAR(32))");
        generations=new NativeResourceGenerationService(jdbc,manager);generations.initialize();
        env=new MockEnvironment().withProperty("plugin-platform.native-source-measurement-enabled","true");clock=new FixtureClock();
        births=new SelfHostedSourceBirthService(jdbc,generations,clock,env,manager);births.initialize();
        context=new GenericApplicationContext();context.getBeanFactory().registerSingleton("actualBirthRecorder",births);context.refresh();
        ReflectionTestUtils.setField(generations,"birthRecorders",context.getDefaultListableBeanFactory().getBeanProvider(NativeBirthWitnessRecorder.class));
        assignments=new SelfHostedSourceAssignmentService(jdbc,generations,env,manager);assignments.initialize();assignments.setBirthWitnesses(births);
        domain=CdnDomain.builder().id(11L).userId(9L).domainName("birth.example.test").route("self_hosted").build();
        config=SelfHostedDomainConfig.builder().id(21L).cdnDomainId(11L).nodeGroupId(31L).desiredConfigVersion(1L).status("enabled").build();
        node=SelfHostedNode.builder().id(41L).enabled(1).desiredConfigVersion(8L).build();
        jdbc.update("INSERT INTO self_hosted_node VALUES(41,1,8)");jdbc.update("INSERT INTO self_hosted_node VALUES(42,1,3)");jdbc.update("INSERT INTO self_hosted_group_node VALUES(31,41)");jdbc.update("INSERT INTO self_hosted_group_node VALUES(31,42)");
    }
    @AfterEach void close(){context.close();}
    NativeResourceGenerationService.Creation reserve(String op){return generations.reserveSelfHostedCreation(9L,"self_hosted",domain.getDomainName(),op);}
    NativeResourceIdentity createInsideOriginalOwner(NativeResourceGenerationService.Creation creation){
        jdbc.update("INSERT INTO cdn_domain VALUES(11,9,'birth.example.test','self_hosted')");jdbc.update("INSERT INTO self_hosted_domain_config VALUES(21,11,31,1,'enabled')");
        NativeResourceIdentity identity=generations.commitCreation(creation,11L);assignments.onConfigCreated(domain,config);return identity;
    }
    NativeResourceIdentity create(NativeResourceGenerationService.Creation creation)throws Exception{generations.executeSelfHostedCreation(creation,()->{createInsideOriginalOwner(creation);return domain;});return generations.load(creation.generationId);}
    int count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    JSONObject source(){JSONObject item=new JSONObject(true);item.put("domainName",domain.getDomainName());item.put("originAddress","192.0.2.1");return assignments.assignmentForConfig(node,domain,config,item);}

    @Test void onlyTheFirstRealNegativeMintsAnOpaqueAttemptAndStableRetryReusesIt(){
        NativeResourceGenerationService.Creation first=reserve("request-a"),retry=reserve("different-request");
        assertEquals(first.generationId,retry.generationId);assertEquals(1,count("kc_native_source_birth_attempt"));assertEquals(1,count("kc_native_self_birth_absence"));
        JSONObject attempt=tx.execute(s->births.attempt(first.generationId));
        assertEquals("SYNCHRONIZED",attempt.getJSONObject("beforeNegative").getString("status"));assertEquals("SYNCHRONIZED",attempt.getJSONObject("afterReservation").getString("status"));
        assertFalse(attempt.containsKey("sourceState"));assertEquals(0,count("kc_native_source_birth_commit"));
    }
    @Test void originalAtomicCommitStoresBothRealCallbackBracketsAndAllInitialNodes()throws Exception{
        NativeResourceGenerationService.Creation ticket=reserve("request-a");NativeResourceIdentity identity=create(ticket);
        assertEquals(1,count("kc_native_source_birth_manifest"));assertEquals(1,count("kc_native_source_birth_precommit"));assertEquals(1,count("kc_native_source_birth_commit"));
        JSONObject manifest=JSON.parseObject(jdbc.queryForObject("SELECT manifest_json FROM kc_native_source_birth_manifest",String.class));
        assertEquals(Arrays.asList("41","42"),manifest.getJSONArray("initialServingNodes").toJavaList(String.class));assertEquals(identity.generationId,manifest.getJSONObject("generation").getString("generationId"));
        JSONObject commit=JSON.parseObject(jdbc.queryForObject("SELECT witness_json FROM kc_native_source_birth_commit",String.class));assertEquals("ACTUAL_AFTER_COMMIT_CALLBACK",commit.getString("basis"));assertEquals("COMMIT_OBSERVED",commit.getString("status"));
        assertNotNull(commit.getJSONObject("beforeCommit"));assertNotNull(commit.getJSONObject("afterCommit"));assertEquals(0,count("kc_native_source_first_issuance"));
    }
    @Test void rollbackNeverPublishesCommitOrScopeAndOriginalReservationCanRetry()throws Exception{
        NativeResourceGenerationService.Creation ticket=reserve("request-a");
        assertThrows(IllegalStateException.class,()->generations.executeSelfHostedCreation(ticket,()->{createInsideOriginalOwner(ticket);throw new IllegalStateException("original owner rollback");}));
        for(String table:Arrays.asList("cdn_domain","self_hosted_domain_config","kc_native_resource_generation","kc_native_source_scope","kc_native_source_birth_manifest","kc_native_source_birth_precommit","kc_native_source_birth_commit","kc_native_source_first_issuance"))assertEquals(0,count(table),table);
        assertEquals(1,count("kc_native_source_birth_attempt"));assertEquals(ticket.generationId,reserve("retry-after-rollback").generationId);create(ticket);assertEquals(1,count("kc_native_source_birth_commit"));
    }
    @Test void issuanceIsImmutableAndReplayingConfigDoesNotRetouchTheClock()throws Exception{
        NativeResourceIdentity identity=create(reserve("request-a"));JSONObject first=source();int calls=clock.calls;JSONObject replay=source();assertEquals(first,replay);assertEquals(calls,clock.calls);
        assertEquals(1,count("kc_native_source_first_issuance"));JSONObject changed=UsageJson.copy(first);changed.put("configDigest",String.join("",Collections.nCopies(64,"f")));
        assertThrows(IllegalStateException.class,()->tx.execute(s->{births.recordFirstIssuance(identity,node.getId(),changed);return null;}));assertEquals(1,count("kc_native_source_first_issuance"));
    }
    @Test void unavailableSynchronizationCannotBecomeAnAuthorizedFirstSourceDispatch()throws Exception{
        clock.trusted=false;create(reserve("request-a"));assertEquals(1,count("cdn_domain"));assertEquals(1,count("kc_native_source_birth_commit"));
        IllegalStateException error=assertThrows(IllegalStateException.class,this::source);assertEquals("NATIVE_SOURCE_BIRTH_HOST_CLOCK_NOT_PROVEN",error.getMessage());assertEquals(0,count("kc_native_source_first_issuance"));
    }
    @Test void anUntrackedOldReservationCannotGainABirthByLaterCompletingAConfig()throws Exception{
        env.withProperty("plugin-platform.native-source-measurement-enabled","false");NativeResourceGenerationService.Creation old=reserve("old-before-recorder-enabled");assertEquals(0,count("kc_native_source_birth_attempt"));
        env.withProperty("plugin-platform.native-source-measurement-enabled","true");create(old);assertEquals(1,count("cdn_domain"));assertEquals(0,count("kc_native_source_scope"));assertEquals(0,count("kc_native_source_birth_manifest"));assertNull(source());
    }
    @Test void foreignOpaqueAttemptAndTamperedOriginalDigestCannotEnterTheBirthLineage(){
        NativeResourceGenerationService.Creation ticket=reserve("request-a");assertThrows(IllegalStateException.class,()->tx.execute(s->{births.reserved(ticket,new Object());return null;}));
        jdbc.update("UPDATE kc_native_source_birth_attempt SET witness_digest=?",String.join("",Collections.nCopies(64,"0")));
        assertThrows(IllegalStateException.class,()->tx.execute(s->births.attempt(ticket.generationId)));assertEquals(0,count("kc_native_source_birth_manifest"));
    }

    static final class FixtureClock extends NativeBirthClockService {
        long monotonic=1000000000L,utc=System.currentTimeMillis();int calls;boolean trusted=true;
        @Override public JSONObject capture(){calls++;monotonic+=1000000L;utc++;JSONObject value=new JSONObject(true);value.put("issuerEpoch","explicit-author-clock-fixture");value.put("beforeUtcMs",utc);value.put("afterUtcMs",utc);value.put("beforeMonoNs",String.valueOf(monotonic));value.put("afterMonoNs",String.valueOf(monotonic));value.put("status",trusted?"SYNCHRONIZED":"UNAVAILABLE");if(trusted)value.put("errorBoundMs",2L);return value;}
    }
}
