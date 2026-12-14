package com.kuocai.cdn.service;

import cn.hutool.core.date.*;
import cn.hutool.extra.spring.SpringUtil;
import com.alibaba.fastjson.*;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.kuocai.cdn.dao.*;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.plugin.adapter.*;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.lang.reflect.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Actual JDBC transactions and native MyBatis/domain methods. Mongo/source finality are NOT deployed acceptance. */
class NativeRetirementExecutionTest {
    JdbcTemplate jdbc;DataSourceTransactionManager manager;ProviderBindingStore store;ProviderRetirement retirement;
    NativeBillingExecutionReceiptService receipts;NativeRetirementCoordinator coordinator;
    CdnDomainDao dao;CdnDomainRouteBindingDao bindingsDao;CdnDomainService domains;CdnDomainRouteBindingService bindings;
    GenericApplicationContext context;MockEnvironment environment=new MockEnvironment().withProperty("plugin-platform.dynamic-providers-enabled","true");
    Map<Field,Object> previousSpring=new HashMap<>();CdnDomain domain;
    String route="plugin:retire.fixture:cdn";long start=DateUtil.beginOfHour(DateUtil.offsetHour(new Date(),-6)).getTime(),end=start+3600000;
    @BeforeEach void setup()throws Exception{
        DriverManagerDataSource raw=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000","sa","");raw.setDriverClassName("org.h2.Driver");IsolationLevelDataSourceAdapter source=new IsolationLevelDataSourceAdapter();source.setTargetDataSource(raw);source.setIsolationLevel(java.sql.Connection.TRANSACTION_REPEATABLE_READ);jdbc=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
        table("cdn_domain",CdnDomain.class);table("cdn_domain_route_binding",CdnDomainRouteBinding.class);
        jdbc.execute("CREATE TABLE billing_effect(id VARCHAR(64) PRIMARY KEY,amount BIGINT)");
        jdbc.execute("CREATE TABLE cache_task(id BIGINT PRIMARY KEY,task_id VARCHAR(256),cdn_supplier VARCHAR(64))");jdbc.execute("CREATE TABLE sys_user(id BIGINT PRIMARY KEY,route VARCHAR(64))");
        store=new ProviderBindingStore(jdbc,environment);store.createSchema();receipts=new NativeBillingExecutionReceiptService(jdbc,manager);receipts.initialize();
        MybatisConfiguration config=new MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);config.addMapper(CdnDomainDao.class);config.addMapper(CdnDomainRouteBindingDao.class);
        MybatisSqlSessionFactoryBean factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(source);factory.setConfiguration(config);SqlSessionTemplate sql=new SqlSessionTemplate(factory.getObject());dao=sql.getMapper(CdnDomainDao.class);bindingsDao=sql.getMapper(CdnDomainRouteBindingDao.class);
        domains=new CdnDomainService();ReflectionTestUtils.setField(domains,"dao",dao);Field base=com.kuocai.cdn.service.base.BaseService.class.getDeclaredField("dao");base.setAccessible(true);base.set(domains,dao);
        bindings=new CdnDomainRouteBindingService();base.set(bindings,bindingsDao);ReflectionTestUtils.setField(domains,"routeBindingService",bindings);
        retirement=new ProviderRetirement(store,dao,environment,manager){@Override protected long retirementTime(){return start+1000;}};context=new GenericApplicationContext();
        coordinator=new NativeRetirementCoordinator(jdbc,manager,context.getDefaultListableBeanFactory().getBeanProvider(NativeRetirementCoordinator.TrustedFinalityOwner.class),context.getDefaultListableBeanFactory().getBeanProvider(NativeRetirementCoordinator.TrustedCleanupOwner.class),context.getDefaultListableBeanFactory().getBeanProvider(CdnDomainService.class));coordinator.initialize();
        context.registerBean("retirement",ProviderRetirement.class,()->retirement);context.registerBean("domainOwner",CdnDomainService.class,()->domains);context.registerBean("coordinator",NativeRetirementCoordinator.class,()->coordinator);context.refresh();
        for(Field f:SpringUtil.class.getDeclaredFields())if(Modifier.isStatic(f.getModifiers())&&(org.springframework.context.ApplicationContext.class.isAssignableFrom(f.getType())||org.springframework.beans.factory.BeanFactory.class.isAssignableFrom(f.getType()))){f.setAccessible(true);previousSpring.put(f,f.get(null));}
        SpringUtil spring=new SpringUtil();spring.setApplicationContext(context);spring.postProcessBeanFactory(context.getBeanFactory());
        domain=CdnDomain.builder().id(1L).userId(9L).domainName("retire.example.test").route(route).domainId("remote-1").domainStatus("offline").createTime(new Date(start)).build();dao.insert(domain);
        jdbc.update("INSERT INTO kc_plugin_provider_account(id,route_id,credential_ref,enabled,created_by) VALUES(55,?,'fixture-reference',1,1)",route);
        store.addResource(1L,9L,route,55L,"remote-1","2");
    }
    @AfterEach void restore()throws Exception{for(Map.Entry<Field,Object> entry:previousSpring.entrySet())entry.getKey().set(null,entry.getValue());if(context!=null)context.close();}
    void table(String name,Class<?> type){List<String> fields=new ArrayList<>();for(Field f:type.getDeclaredFields()){TableField annotation=f.getAnnotation(TableField.class);if(Modifier.isStatic(f.getModifiers())||(annotation!=null&&!annotation.exist()))continue;String column=f.getName().replaceAll("([a-z0-9])([A-Z])","$1_$2").toLowerCase(Locale.ROOT);String sqlType=f.getType()==Long.class?"BIGINT":f.getType()==Integer.class?"INTEGER":f.getType()==Boolean.class?"BOOLEAN":f.getType()==Date.class?"TIMESTAMP":f.getType()==BigDecimal.class?"DECIMAL(28,8)":"VARCHAR(8192)";fields.add(column+" "+sqlType+("id".equals(column)?(type==CdnDomainRouteBinding.class?" AUTO_INCREMENT PRIMARY KEY":" PRIMARY KEY"):""));}jdbc.execute("CREATE TABLE "+name+"("+String.join(",",fields)+")");}
    void facts(long a,long b){for(String metric:Arrays.asList("edge.bytes","origin.bytes","requests","edge.bandwidth","origin.bandwidth","hit.bytes","hits")){String scope=ProviderUsageStore.hash(route+":55:1:"+metric),id=ProviderUsageStore.hash(scope+":"+a+":"+b);jdbc.update("INSERT INTO kc_plugin_provider_fact(fact_id,scope_id,route_id,account_id,domain_id,metric,unit_name,period_start,period_end,observed_at,counter_epoch,source_revision,value_num,payload_hash) VALUES(?,?,?,55,1,?,?,?,?,?,'epoch-1','source-1',10,?)",id,scope,route,metric,ProviderUsageStore.UNITS.get(metric),a,b,b,ProviderUsageStore.hash(id));}}
    Map<String,JSONObject> observation(long bytes){Map<String,JSONObject> map=new TreeMap<>();map.put(route,JSON.parseObject("{\"Resource\":{\"resource_summary\":{\"access_flux_byte\":"+bytes+"}}}"));return map;}
    NativeBillingExecutionReceiptService.Attempt begin(long a,long b,boolean prior,String priorId){return receipts.begin(9L,Collections.singletonList(dao.selectById(1L)),a,b,observation(10),prior,priorId);}
    NativeBillingExecutionReceiptService.OwnerResult result(String outcome){return new NativeBillingExecutionReceiptService.OwnerResult(outcome,"isolated-mongo-write","{\"acknowledgedFixture\":true}");}
    String state(){return jdbc.queryForObject("SELECT state FROM kc_native_billing_execution",String.class);}
    @Test void originalBindingsAndDomainDeletePreserveCompletePreEffectSnapshotAndRefuseMutation(){
        domain.setRoute("multi_cdn");dao.updateById(domain);
        for(int i=1;i<=2;i++)bindingsDao.insert(CdnDomainRouteBinding.builder().id((long)i).domainId(1L).userId(9L).domainName(domain.getDomainName()).route(i==1?route:"self_hosted_mainland").upstreamDomainId(i==1?"remote-1":"self-2").localDomainId(20L+i).status("active").build());
        ProviderRetirement.prepare(1L);String saved=jdbc.queryForObject("SELECT snapshot_json FROM kc_plugin_provider_retirement",String.class);assertEquals(2,JSON.parseObject(saved).getJSONArray("children").size());
        bindings.deleteByDomainId(1L);assertEquals(2,bindings.listActiveByDomainId(1L).size());assertThrows(IllegalStateException.class,()->domains.deleteById(1L));assertNotNull(dao.selectById(1L));
        store.deleted(1L,route);ProviderRetirement.prepare(1L);assertEquals(saved,jdbc.queryForObject("SELECT snapshot_json FROM kc_plugin_provider_retirement",String.class));
        jdbc.update("UPDATE cdn_domain_route_binding SET upstream_domain_id='changed' WHERE id=1");assertThrows(IllegalStateException.class,()->ProviderRetirement.prepare(1L));assertEquals(saved,jdbc.queryForObject("SELECT snapshot_json FROM kc_plugin_provider_retirement",String.class));
    }
    @Test void originalOwnerAdmissionAndPrepareAreDurablyMutuallyExclusive(){
        NativeBillingExecutionReceiptService.Admission a=receipts.enter(9L);assertThrows(IllegalStateException.class,()->retirement.prepareSnapshot(1L));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_retirement",Integer.class));
        NativeBillingExecutionReceiptService another=new NativeBillingExecutionReceiptService(jdbc,manager);assertThrows(IllegalStateException.class,()->another.enter(9L));
        receipts.finish(a,true);retirement.prepareSnapshot(1L);assertTrue(receipts.required(9L,Collections.singletonList(domain)));assertThrows(IllegalStateException.class,()->ProviderRetirement.requireMutable(1L));
    }
    @Test void committedExecutionReplaysWithoutSqlEffectAndNeverInfersSourceFinality()throws Exception{
        retirement.prepareSnapshot(1L);facts(start,end);NativeBillingExecutionReceiptService.Admission a=receipts.enter(9L);NativeBillingExecutionReceiptService.Attempt attempt=begin(start,end,false,null);
        receipts.execute(attempt,()->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());jdbc.update("INSERT INTO billing_effect VALUES(?,10)",attempt.id);return result("accounted");});receipts.finish(a,true);
        assertEquals("owner_applied",state());assertEquals("legacy-unproven",jdbc.queryForObject("SELECT coverage_state FROM kc_native_billing_member",String.class));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM billing_effect",Integer.class));
        a=receipts.enter(9L);receipts.execute(attempt,()->{fail("same committed receipt must not repeat SQL or Mongo effects");return result("accounted");});receipts.finish(a,true);coordinator.scan();
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_retirement_ack",Integer.class));assertEquals("SOURCE_FINALITY_UNAVAILABLE",jdbc.queryForObject("SELECT reason FROM kc_plugin_provider_retirement",String.class));assertFalse(store.refs(route).getBooleanValue("canUninstall"));
    }
    @Test void sqlRollbackAfterSimulatedMongoAcknowledgementRetainsUnknownFenceAcrossRestart()throws Exception{
        retirement.prepareSnapshot(1L);facts(start,end);NativeBillingExecutionReceiptService.Admission a=receipts.enter(9L);NativeBillingExecutionReceiptService.Attempt attempt=begin(start,end,false,null);AtomicInteger simulatedMongo=new AtomicInteger();
        assertThrows(Exception.class,()->receipts.execute(attempt,()->{jdbc.update("INSERT INTO billing_effect VALUES(?,10)",attempt.id);simulatedMongo.incrementAndGet();throw new Exception("crash between independent stores");}));receipts.finish(a,false);
        assertEquals(1,simulatedMongo.get());assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM billing_effect",Integer.class));assertEquals("uncertain",state());
        NativeBillingExecutionReceiptService restarted=new NativeBillingExecutionReceiptService(jdbc,manager);restarted.initialize();assertThrows(IllegalStateException.class,()->restarted.enter(9L));environment.setProperty("plugin-platform.dynamic-providers-enabled","false");assertThrows(IllegalStateException.class,()->retirement.prepareSnapshot(1L));assertTrue(ProviderRetirement.preserveBindings(1L));
    }
    @Test void caughtPartialOwnerFailureCommitsOnlyAsUncertainAndBlocksAnotherHour()throws Exception{
        retirement.prepareSnapshot(1L);facts(start,end);NativeBillingExecutionReceiptService.Admission a=receipts.enter(9L);NativeBillingExecutionReceiptService.Attempt attempt=begin(start,end,false,null);
        receipts.execute(attempt,()->{jdbc.update("INSERT INTO billing_effect VALUES(?,10)",attempt.id);return result("uncertain");});receipts.finish(a,true);
        assertEquals("uncertain",state());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM billing_effect",Integer.class));assertThrows(IllegalStateException.class,()->receipts.enter(9L));assertThrows(IllegalStateException.class,()->domains.finalizeProviderRetirement(1L));
    }
    @Test void legacyAggregateCannotBecomeVerifiedDomainBaseline()throws Exception{
        retirement.prepareSnapshot(1L);facts(start,end);NativeBillingExecutionReceiptService.Admission a=receipts.enter(9L);NativeBillingExecutionReceiptService.Attempt attempt=begin(start,end,true,null);receipts.execute(attempt,()->result("accounted"));receipts.finish(a,true);
        assertEquals("legacy-unproven",jdbc.queryForObject("SELECT baseline_state FROM kc_native_billing_member",String.class));assertEquals("owner_applied",state());assertThrows(IllegalStateException.class,()->NativeRetirementCoordinator.requireFinalizing(1L));
    }
    @Test void missingMetricAndWrongFactOwnershipCannotBecomeCoverage(){
        retirement.prepareSnapshot(1L);facts(start,end);jdbc.update("DELETE FROM kc_plugin_provider_fact WHERE metric='hits'");NativeBillingExecutionReceiptService.Admission a=receipts.enter(9L);begin(start,end,false,null);assertEquals("unverified",jdbc.queryForObject("SELECT coverage_state FROM kc_native_billing_member",String.class));receipts.finish(a,false);
    }
    @Test void foreignAccountFactRejectsBeforeAnyFinancialCallback(){
        retirement.prepareSnapshot(1L);facts(start,end);jdbc.update("UPDATE kc_plugin_provider_fact SET account_id=99 WHERE metric='edge.bytes'");NativeBillingExecutionReceiptService.Admission a=receipts.enter(9L);
        assertThrows(IllegalStateException.class,()->begin(start,end,false,null));receipts.finish(a,true);assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_billing_execution",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM billing_effect",Integer.class));
    }
    @Test void sourceProofCannotUpgradeLegacyGenerationOrDetachedDtoCoverage()throws Exception{
        retirement.prepareSnapshot(1L);Map<String,String> expected=new HashMap<>();
        for(int hour=0;hour<2;hour++){long a=start+hour*3600000,b=a+3600000;facts(a,b);NativeBillingExecutionReceiptService.Admission admission=receipts.enter(9L);NativeBillingExecutionReceiptService.Attempt attempt=begin(a,b,false,null);receipts.execute(attempt,()->result("accounted"));receipts.finish(admission,true);expected.put(a+":"+b,jdbc.queryForObject("SELECT fact_digest FROM kc_native_billing_member WHERE receipt_id=?",String.class,attempt.id));}
        String fingerprint=jdbc.queryForObject("SELECT binding_fingerprint FROM kc_plugin_provider_retirement",String.class);
        // Explicit isolated host proof port fixture. No native node/upstream finality implementation is claimed.
        context.registerBean("sourceFixture",NativeRetirementCoordinator.TrustedFinalityOwner.class,()->row->new NativeRetirementCoordinator.NativeFinalUsageProof(row.retirementId,fingerprint,"isolated-source-fixture","test-proof","epoch-1",start,end+3600000,end+3600000,expected));
        coordinator.scan();coordinator.scan();assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_retirement_ack",Integer.class));assertNull(jdbc.queryForObject("SELECT settled_through FROM kc_plugin_provider_retirement",Long.class));assertEquals("NATIVE_OWNER_CONTINUOUS_RECEIPTS_REQUIRED",jdbc.queryForObject("SELECT reason FROM kc_plugin_provider_retirement",String.class));assertNotNull(dao.selectById(1L));assertFalse(store.refs(route).getBooleanValue("canUninstall"));
    }
    Map<String,String> sourcePageDigests(long a,long b){Map<String,String> values=new HashMap<>();for(long at=a;at<b;at+=NativeRetirementCoordinator.HOUR)values.put(at+":"+(at+NativeRetirementCoordinator.HOUR),ProviderUsageStore.hash("isolated-finality-port:"+at));return values;}
    @Test void oldResourceCanBindASevenDayPageAndFixedFinalEndpointButCannotInventCoverage(){
        long old=start-10L*86400000,terminal=end+NativeRetirementCoordinator.HOUR;domain.setCreateTime(new Date(old));dao.updateById(domain);retirement.prepareSnapshot(1L);
        AtomicInteger reads=new AtomicInteger();java.util.concurrent.atomic.AtomicReference<String> epoch=new java.util.concurrent.atomic.AtomicReference<>("drain-epoch");
        context.registerBean("longSourceFixture",NativeRetirementCoordinator.TrustedFinalityOwner.class,()->request->{reads.incrementAndGet();assertEquals(old,request.pageStart);assertEquals(old+NativeRetirementCoordinator.MAX_PAGE,request.pageEndLimit);return new NativeRetirementCoordinator.NativeFinalUsageProof(request.retirementId,request.bindingFingerprint,"isolated-source-fixture","page-one-proof",epoch.get(),request.pageStart,request.pageEndLimit,terminal,sourcePageDigests(request.pageStart,request.pageEndLimit));});
        coordinator.scan();assertEquals(2,reads.get());assertEquals(terminal,jdbc.queryForObject("SELECT source_final_through FROM kc_plugin_provider_retirement",Long.class));assertEquals("drain-epoch",jdbc.queryForObject("SELECT finality_epoch FROM kc_plugin_provider_retirement",String.class));
        assertNull(jdbc.queryForObject("SELECT settled_through FROM kc_plugin_provider_retirement",Long.class));assertEquals("NATIVE_OWNER_CONTINUOUS_RECEIPTS_REQUIRED",jdbc.queryForObject("SELECT reason FROM kc_plugin_provider_retirement",String.class));
        NativeRetirementCoordinator restarted=new NativeRetirementCoordinator(jdbc,manager,context.getBeanProvider(NativeRetirementCoordinator.TrustedFinalityOwner.class),context.getBeanProvider(NativeRetirementCoordinator.TrustedCleanupOwner.class),context.getBeanProvider(CdnDomainService.class));restarted.scan();assertEquals(4,reads.get());
        epoch.set("changed-epoch");restarted.scan();assertEquals("SOURCE_FINALITY_UNPROVEN",jdbc.queryForObject("SELECT reason FROM kc_plugin_provider_retirement",String.class));assertEquals("drain-epoch",jdbc.queryForObject("SELECT finality_epoch FROM kc_plugin_provider_retirement",String.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_retirement_ack",Integer.class));assertFalse(store.refs(route).getBooleanValue("canUninstall"));
    }
    @Test void sourceEpochMustStillMatchAfterTheReceiptTransaction(){
        retirement.prepareSnapshot(1L);AtomicInteger reads=new AtomicInteger();
        context.registerBean("changingSourceFixture",NativeRetirementCoordinator.TrustedFinalityOwner.class,()->request->new NativeRetirementCoordinator.NativeFinalUsageProof(request.retirementId,request.bindingFingerprint,"isolated-source-fixture","same-page-proof",reads.incrementAndGet()==1?"before":"after",start,end,end,sourcePageDigests(start,end)));
        coordinator.scan();assertEquals(2,reads.get());assertEquals("SOURCE_FINALITY_CHANGED",jdbc.queryForObject("SELECT reason FROM kc_plugin_provider_retirement",String.class));assertEquals("before",jdbc.queryForObject("SELECT finality_epoch FROM kc_plugin_provider_retirement",String.class));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_retirement_ack",Integer.class));assertNotNull(dao.selectById(1L));
    }
    @Test void finalityRequestCarriesOnlyActualCommittedMembersWithinTheCurrentPage()throws Exception{
        long old=start-10L*86400000;domain.setCreateTime(new Date(old));dao.updateById(domain);retirement.prepareSnapshot(1L);
        for(long at:new long[]{old,start}){facts(at,at+NativeRetirementCoordinator.HOUR);NativeBillingExecutionReceiptService.Admission admission=receipts.enter(9L);NativeBillingExecutionReceiptService.Attempt attempt=begin(at,at+NativeRetirementCoordinator.HOUR,false,null);receipts.execute(attempt,()->result("accounted"));receipts.finish(admission,true);}
        NativeRetirementCoordinator.FinalityRequest request=coordinator.inspectFinalityRequest(jdbc.queryForMap("SELECT * FROM kc_plugin_provider_retirement"));assertEquals(old,request.pageStart);assertEquals(1,request.committedWindows.size());assertEquals(old,request.committedWindows.get(0).start);assertEquals("legacy-unproven",request.committedWindows.get(0).coverageState);assertTrue(request.committedWindows.get(0).ownerInputJson.contains("observations"));
    }
    @Test void physicalFinalizeCannotRaceAnAdmittedNativeBillingOwner(){
        retirement.prepareSnapshot(1L);NativeBillingExecutionReceiptService.Admission admission=receipts.enter(9L);
        IllegalStateException failure=assertThrows(IllegalStateException.class,()->coordinator.finalizeOwned(1L,()->{fail("must not invoke original deletion while the same user is admitted");return 1;}));
        assertEquals("NATIVE_BILLING_IN_FLIGHT_OR_UNKNOWN_RETIREMENT_REFUSED",failure.getMessage());assertNotNull(dao.selectById(1L));receipts.finish(admission,true);
    }
    ProviderNativeService nativeRemapOwner(){return new ProviderNativeService(org.mockito.Mockito.mock(ProviderAgentClient.class),store,domains,dao,manager,org.mockito.Mockito.mock(ProviderNativePolicy.class),new ProviderOperationJournal(store,manager));}
    ProviderNativeService eagerNativeRemapOwner(){
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),"fixture schema/bootstrap must precede every original business transaction");
        context.registerBean("nativeRemap",ProviderNativeService.class,this::nativeRemapOwner);
        // ProviderOperationJournal initializes its schema at construction; never run that DDL inside a rollback under test.
        return context.getBean("nativeRemap",ProviderNativeService.class);
    }
    CdnDomain replacement(){CdnDomain parent=dao.selectById(1L);parent.setRouteBindings(Arrays.asList(CdnDomainRouteBinding.builder().route(route).upstreamDomainId("remote-1").localDomainId(21L).build(),CdnDomainRouteBinding.builder().route("self_hosted_mainland").upstreamDomainId("new-self-2").localDomainId(22L).build()));return parent;}
    @Test void prepareWaitsForTheEntireRealRebindAndRemapTransaction()throws Exception{
        domain.setRoute("multi_cdn");dao.updateById(domain);bindingsDao.insert(CdnDomainRouteBinding.builder().id(10L).domainId(1L).userId(9L).domainName(domain.getDomainName()).route("self_hosted_mainland").upstreamDomainId("old-self").status("active").build());
        eagerNativeRemapOwner();
        CountDownLatch firstSaved=new CountDownLatch(1),allowRemainder=new CountDownLatch(1),prepareEntered=new CountDownLatch(1);AtomicInteger savedCount=new AtomicInteger();
        CdnDomainRouteBindingService pausing=new CdnDomainRouteBindingService(){@Override public CdnDomainRouteBinding save(CdnDomainRouteBinding child){CdnDomainRouteBinding saved=super.save(child);assertTrue(TransactionSynchronizationManager.isActualTransactionActive());if(savedCount.incrementAndGet()==1){firstSaved.countDown();try{if(!allowRemainder.await(5,TimeUnit.SECONDS))throw new IllegalStateException("fixture continuation timeout");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}return saved;}};
        Field base=com.kuocai.cdn.service.base.BaseService.class.getDeclaredField("dao");base.setAccessible(true);base.set(pausing,bindingsDao);
        CdnDomain parent=replacement();ExecutorService pool=Executors.newFixedThreadPool(2);
        try{
            Future<?> rebind=pool.submit(()->pausing.persistBindings(parent));assertTrue(firstSaved.await(5,TimeUnit.SECONDS));
            Future<?> prepare=pool.submit(()->{prepareEntered.countDown();retirement.prepareSnapshot(1L);});assertTrue(prepareEntered.await(5,TimeUnit.SECONDS));
            assertThrows(TimeoutException.class,()->prepare.get(200,TimeUnit.MILLISECONDS));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_retirement",Integer.class));
            allowRemainder.countDown();rebind.get(5,TimeUnit.SECONDS);prepare.get(5,TimeUnit.SECONDS);
            JSONObject snapshot=JSON.parseObject(jdbc.queryForObject("SELECT snapshot_json FROM kc_plugin_provider_retirement",String.class));assertEquals(2,snapshot.getJSONArray("children").size());
            Set<String> resources=new HashSet<>();for(Object value:snapshot.getJSONArray("children"))resources.add(((JSONObject)value).getString("upstream_domain_id"));assertEquals(new HashSet<>(Arrays.asList("remote-1","new-self-2")),resources);
            assertEquals(1L,jdbc.queryForObject("SELECT domain_id FROM kc_plugin_provider_resource WHERE route_id=?",Long.class,route));String fixed=jdbc.queryForObject("SELECT binding_fingerprint FROM kc_plugin_provider_retirement",String.class);
            assertThrows(IllegalStateException.class,()->bindings.persistBindings(replacement()));assertEquals(2,bindings.listActiveByDomainId(1L).size());assertEquals(fixed,jdbc.queryForObject("SELECT binding_fingerprint FROM kc_plugin_provider_retirement",String.class));
        }finally{allowRemainder.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test void rebindAndActualRemapJoinOriginalCreateTransactionAndRollbackTogether(){
        domain.setRoute("multi_cdn");dao.updateById(domain);ProviderNativeService prebuilt=eagerNativeRemapOwner();
        // This real remap moves a temporary provider owner to the persisted native parent; no OCI or remote transport is invoked.
        jdbc.update("UPDATE kc_plugin_provider_resource SET domain_id=99 WHERE domain_id=1");
        org.springframework.transaction.support.TransactionTemplate originalCreate=new org.springframework.transaction.support.TransactionTemplate(manager);
        originalCreate.execute(status->{assertSame(prebuilt,context.getBean("nativeRemap",ProviderNativeService.class));bindings.persistBindings(replacement());assertEquals(2,bindings.listActiveByDomainId(1L).size());assertEquals(1L,jdbc.queryForObject("SELECT domain_id FROM kc_plugin_provider_resource WHERE route_id=?",Long.class,route));status.setRollbackOnly();return null;});
        assertEquals(0,bindings.listActiveByDomainId(1L).size());assertEquals(99L,jdbc.queryForObject("SELECT domain_id FROM kc_plugin_provider_resource WHERE route_id=?",Long.class,route));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_retirement",Integer.class));
    }
    @Test void preLockRepeatableReadCannotHideRetirementCommittedWhileRebindWaits()throws Exception{
        domain.setRoute("multi_cdn");dao.updateById(domain);bindingsDao.insert(CdnDomainRouteBinding.builder().id(10L).domainId(1L).userId(9L).domainName(domain.getDomainName()).route("self_hosted_mainland").upstreamDomainId("original-self").status("active").build());
        jdbc.update("INSERT INTO kc_native_billing_guard(user_id,active_receipt,admission_token,admission_state) VALUES(9,'','','idle')");
        CountDownLatch beforePrepareCommit=new CountDownLatch(1),allowPrepareCommit=new CountDownLatch(1),mutatorReadOldParent=new CountDownLatch(1);
        CdnDomainDao observedDao=(CdnDomainDao)Proxy.newProxyInstance(CdnDomainDao.class.getClassLoader(),new Class<?>[]{CdnDomainDao.class},(proxy,method,args)->{try{Object value=method.invoke(dao,args);if("retirement-mutator".equals(Thread.currentThread().getName())&&"selectById".equals(method.getName()))mutatorReadOldParent.countDown();return value;}catch(InvocationTargetException failure){throw failure.getCause();}});
        ProviderRetirement paused=new ProviderRetirement(store,observedDao,environment,manager){@Override protected long retirementTime(){assertEquals(java.sql.Connection.TRANSACTION_REPEATABLE_READ,jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Integer>)(connection->connection.getTransactionIsolation())));beforePrepareCommit.countDown();try{if(!allowPrepareCommit.await(5,TimeUnit.SECONDS))throw new IllegalStateException("fixture commit timeout");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}return start+1000;}};
        context.registerBean("rrRetirement",ProviderRetirement.class,()->paused,definition->definition.setPrimary(true));eagerNativeRemapOwner();
        CdnDomain parent=replacement();ExecutorService pool=Executors.newFixedThreadPool(2);
        try{
            Future<?> prepare=pool.submit(()->paused.prepareSnapshot(1L));assertTrue(beforePrepareCommit.await(5,TimeUnit.SECONDS));
            Future<?> mutate=pool.submit(()->{Thread.currentThread().setName("retirement-mutator");bindings.persistBindings(parent);});assertTrue(mutatorReadOldParent.await(5,TimeUnit.SECONDS));
            assertThrows(TimeoutException.class,()->mutate.get(200,TimeUnit.MILLISECONDS));allowPrepareCommit.countDown();prepare.get(5,TimeUnit.SECONDS);
            ExecutionException refusal=assertThrows(ExecutionException.class,()->mutate.get(5,TimeUnit.SECONDS));assertTrue(refusal.getCause() instanceof IllegalStateException);assertTrue(refusal.getCause().getMessage().contains("PROVIDER_RETIREMENT_PENDING"));
            assertEquals(1,bindings.listActiveByDomainId(1L).size());assertEquals("original-self",bindings.listActiveByDomainId(1L).get(0).getUpstreamDomainId());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_retirement",Integer.class));
        }finally{allowPrepareCommit.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));}
    }
}
