package com.kuocai.cdn.plugin.events;

import com.kuocai.cdn.controller.rest.CdnDomainController;
import com.kuocai.cdn.controller.rest.CdnDomainOriginHostController;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import com.kuocai.cdn.vo.DomainOriginSettingVo;
import com.kuocai.cdn.util.JwtUtil;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.Collections;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Actual original method signatures are proxied, with business bodies isolated from real vendor side effects. */
class NativeDomainHooksTest {
    JdbcTemplate jdbc;NativeEventStore store;NativeDomainHooks hooks;CdnDomainController target,controller;CdnDomainService domainTarget,domainProxy;AtomicReference<String> rangeReadback;
    @BeforeEach void setup(){
        MockHttpServletRequest request=new MockHttpServletRequest();request.setAttribute(JwtUtil.CLAIMS_KEY,Collections.singletonMap("userId","9"));RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        JdbcDataSource source=new JdbcDataSource();source.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");jdbc=new JdbcTemplate(source);store=new NativeEventStore(jdbc,"site.example",System::currentTimeMillis);store.initialize();jdbc.execute("CREATE TABLE cdn_domain(id BIGINT PRIMARY KEY, domain_status VARCHAR(32))");
        domainTarget=mock(CdnDomainService.class);rangeReadback=new AtomicReference<>("off");NativeEventAccess access=mock(NativeEventAccess.class);when(access.fingerprint(any(CdnDomain.class))).thenReturn("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");try{when(access.range(any(CdnDomain.class))).thenAnswer(call->rangeReadback.get());}catch(Exception impossible){throw new RuntimeException(impossible);}hooks=new NativeDomainHooks(store,domainTarget,new DataSourceTransactionManager(source),access);target=mock(CdnDomainController.class);when(target.getLoginUserId()).thenReturn(9L);
        AspectJProxyFactory controllers=new AspectJProxyFactory(target);controllers.setProxyTargetClass(true);controllers.addAspect(hooks);controller=controllers.getProxy();AspectJProxyFactory domains=new AspectJProxyFactory(domainTarget);domains.setProxyTargetClass(true);domains.addAspect(hooks);domainProxy=domains.getProxy();
    }
    @AfterEach void clearRequest(){RequestContextHolder.resetRequestAttributes();}
    private CdnDomain domain(String state){CdnDomain value=new CdnDomain();value.setId(42L);value.setUserId(2L);value.setDomainStatus(state);return value;}
    private RespResult create() {return controller.create("example.com","web","mainland","ip","1.2.3.4","http",80,443,"example.com",100,"123456");}
    @Test void configuringCreateDoesNotEmitReadyAndLaterOriginalSaveCommitsEvent(){
        when(target.create(anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyInt(),anyInt(),anyString(),anyInt(),anyString())).thenAnswer(call->{jdbc.update("INSERT INTO cdn_domain VALUES(42,'configuring')");return RespResult.success("accepted",domain("configuring"));});
        assertEquals("SUCCESS",create().getCode());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_pending",Integer.class));
        when(domainTarget.save(any(CdnDomain.class))).thenAnswer(call->{jdbc.update("UPDATE cdn_domain SET domain_status='online' WHERE id=42");return call.getArgument(0);});domainProxy.save(domain("online"));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));domainProxy.save(domain("online"));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));
    }
    @Test void caughtFailureResponseRollsBackOriginalWritesAndNeverEmits(){
        when(target.create(anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyInt(),anyInt(),anyString(),anyInt(),anyString())).thenAnswer(call->{jdbc.update("INSERT INTO cdn_domain VALUES(42,'online')");return RespResult.fail("provider rejected");});
        assertNotEquals("SUCCESS",create().getCode());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM cdn_domain",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));
    }
    @Test void escapedExceptionRollsBackOriginalWrite(){
        when(target.create(anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyInt(),anyInt(),anyString(),anyInt(),anyString())).thenAnswer(call->{jdbc.update("INSERT INTO cdn_domain VALUES(42,'online')");throw new IllegalStateException("aborted");});assertThrows(IllegalStateException.class,this::create);assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM cdn_domain",Integer.class));
    }
    @Test void originalRangeMustCompleteAndReadbackMatchBeforeReady(){
        jdbc.update("INSERT INTO cdn_domain VALUES(42,'online')");AtomicReference<CdnDomain> current=new AtomicReference<>(domain("online"));when(domainTarget.queryById(42L)).thenAnswer(call->current.get());
        CdnDomainOriginHostController rangeTarget=mock(CdnDomainOriginHostController.class);when(rangeTarget.getLoginUserId()).thenReturn(9L);
        when(rangeTarget.saveRangeSwitch(any(DomainOriginSettingVo.class))).thenAnswer(call->{current.set(domain("configuring"));jdbc.update("UPDATE cdn_domain SET domain_status='configuring' WHERE id=42");return RespResult.success("configuring");});
        AspectJProxyFactory factory=new AspectJProxyFactory(rangeTarget);factory.setProxyTargetClass(true);factory.addAspect(hooks);CdnDomainOriginHostController range=factory.getProxy();DomainOriginSettingVo input=new DomainOriginSettingVo();input.setDoMainId(42L);input.setStatus("on");assertEquals("SUCCESS",range.saveRangeSwitch(input).getCode());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));
        // A second change cannot overwrite the pending operation and falsely acknowledge the first.
        assertNotEquals("SUCCESS",range.saveRangeSwitch(input).getCode());verify(rangeTarget,times(1)).saveRangeSwitch(any(DomainOriginSettingVo.class));
        when(target.configReady(42L)).thenReturn(RespResult.success("ready"));current.set(domain("online"));controller.configReady(42L);assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));
        rangeReadback.set("on");controller.configReady(42L);assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_pending",Integer.class));
    }
}
