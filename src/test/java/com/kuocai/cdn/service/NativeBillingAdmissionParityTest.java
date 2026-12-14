package com.kuocai.cdn.service;

import cn.hutool.core.date.*;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.common.mongo.entity.FlowBillingLogic;
import com.kuocai.cdn.config.SystemConfig;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.plugin.adapter.ProviderBindingStore;
import com.kuocai.cdn.util.JedisUtil;
import com.kuocai.cdn.vo.WebsiteBaseConfigVo;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import redis.clients.jedis.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Original aggregate/branch/Mongo-model path, statement/Redis/Mongo transports isolated explicitly. */
class NativeBillingAdmissionParityTest {
    JdbcTemplate jdbc; NativeBillingExecutionReceiptService receipts; Object previousPool; WebsiteBaseConfigVo previousWebsite;
    List<CdnDomain> domains=Collections.singletonList(CdnDomain.builder().id(1L).userId(9L).domainName("ordinary.example.test").route("self_hosted_mainland").build());
    DateTime start=DateUtil.beginOfHour(DateUtil.offsetHour(new Date(),-6)),end=DateUtil.offsetHour(start,1);
    @BeforeEach void setup()throws Exception {
        DriverManagerDataSource source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");source.setDriverClassName("org.h2.Driver");jdbc=new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE cdn_domain(id BIGINT PRIMARY KEY,user_id BIGINT,domain_name VARCHAR(253),route VARCHAR(64))");jdbc.update("INSERT INTO cdn_domain VALUES(1,9,'ordinary.example.test','self_hosted_mainland')");
        new ProviderBindingStore(jdbc,new MockEnvironment()).createSchema();receipts=new NativeBillingExecutionReceiptService(jdbc,new DataSourceTransactionManager(source));receipts.initialize();
        previousPool=ReflectionTestUtils.getField(JedisUtil.class,"jedisPool");JedisPool pool=mock(JedisPool.class);when(pool.getResource()).thenReturn(mock(Jedis.class));new JedisUtil().setJedisPool(pool);
        previousWebsite=SystemConfig.websiteBaseConfig;WebsiteBaseConfigVo config=new WebsiteBaseConfigVo();try{config.getClass().getMethod("setHttpsRequestFeeEnabled",Boolean.class).invoke(config,false);}catch(NoSuchMethodException openHasNoRequestFeeOwner){}SystemConfig.websiteBaseConfig=config;
    }
    @AfterEach void restore(){ReflectionTestUtils.setField(JedisUtil.class,"jedisPool",previousPool);SystemConfig.websiteBaseConfig=previousWebsite;}
    static final class Run {FlowBillingLogic logic;long bytes;Run(FlowBillingLogic logic,long bytes){this.logic=logic;this.bytes=bytes;}}
    Run run(boolean guarded,long observed)throws Exception {
        MongoTemplate mongo=mock(MongoTemplate.class);CdnDomainStatisticsService statistics=mock(CdnDomainStatisticsService.class);FlowBillingLogic logic=new FlowBillingLogic();logic.setUserId(9L);logic.setDomains("ordinary.example.test");logic.setTime(start.toString("yyyy-MM-dd HH:mm:ss"));
        when(mongo.findOne(any(),eq(FlowBillingLogic.class))).thenReturn(logic);when(mongo.save(any(FlowBillingLogic.class))).thenAnswer(call->{FlowBillingLogic value=call.getArgument(0);value.setId("isolated-model");return value;});
        JSONObject data=JSON.parseObject("{\"Resource\":{\"resource_summary\":{\"access_flux_byte\":"+observed+"}}}");
        when(statistics.mergeAllPlatFormFresh(anyList(),any(),any(),eq("Resource"),eq(9L))).thenReturn(data);when(statistics.mergeAllPlatForm(anyList(),any(),any(),eq("Resource"),eq(9L))).thenReturn(data);
        AtomicLong called=new AtomicLong();FlowBillingService owner=new FlowBillingService(null,null,null,statistics,null,null,null,null,mongo){
            @Override public void flowStatement(List<CdnDomain> input,Long bytes,Long user,DateTime a,DateTime b) { if(guarded)assertTrue(receipts.admitted(user));called.addAndGet(bytes); }
        };
        if(guarded)ReflectionTestUtils.setField(owner,"nativeBillingReceipts",receipts);
        owner.userFlowBilling(9L,domains,start,end);return new Run(logic,called.get());
    }
    void same(long observed)throws Exception {Run before=run(false,observed),after=run(true,observed);assertEquals(before.logic.getSummary(),after.logic.getSummary());assertEquals(before.logic.getRouteSummaries(),after.logic.getRouteSummaries());assertEquals(before.logic.getPromise(),after.logic.getPromise());assertEquals(before.bytes,after.bytes);assertEquals(observed,after.bytes);assertNull(after.logic.getNativeReceiptId());assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_billing_execution",Integer.class));assertEquals("idle",jdbc.queryForObject("SELECT admission_state FROM kc_native_billing_guard",String.class));}
    @Test void ordinaryNonzeroInputKeepsOriginalIncrementAndBranch(){assertDoesNotThrow(()->same(10));}
    @Test void ordinaryZeroKeepsThisEditionOriginalPendingOrResolvedRule(){assertDoesNotThrow(()->same(0));}
    @Test void directOriginalBillingApiCannotSettleRetiredUserWithoutBatchReceipt()throws Exception {
        jdbc.update("INSERT INTO kc_plugin_provider_retirement(domain_id,route_id,domain_json,requested_at,state,reason) VALUES(1,'plugin:old:cdn','{}',0,'pending','legacy')");
        FlowBillingService owner=new FlowBillingService(null,null,null,null,null,null,null,null,null);ReflectionTestUtils.setField(owner,"nativeBillingReceipts",receipts);
        assertThrows(IllegalStateException.class,()->owner.flowStatement(Collections.emptyList(),10L,9L,start,end));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_billing_execution",Integer.class));
    }
}
