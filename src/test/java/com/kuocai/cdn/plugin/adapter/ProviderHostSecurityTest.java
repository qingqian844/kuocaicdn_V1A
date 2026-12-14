package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import com.kuocai.cdn.service.SysUserService;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProviderHostSecurityTest {
    ProviderHostController controller;ProviderBindingStore store;ProviderRegistry registry;JdbcTemplate jdbc;SysUser actor,target;SysUserService users;MockEnvironment env;
    final String route="plugin:example.cdn:primary",token=String.join("",Collections.nCopies(40,"a"));
    @BeforeEach void setup(){DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");ds.setDriverClassName("org.h2.Driver");jdbc=new JdbcTemplate(ds);env=new MockEnvironment().withProperty("plugin-platform.dynamic-providers-enabled","true").withProperty("plugin-platform.agent-token",token).withProperty("plugin-platform.site-host","site.example");store=new ProviderBindingStore(jdbc,env);store.createSchema();jdbc.execute("CREATE TABLE cdn_domain(id BIGINT,route VARCHAR(64))");jdbc.execute("CREATE TABLE cdn_domain_route_binding(route VARCHAR(64),status VARCHAR(32))");jdbc.execute("CREATE TABLE cache_task(task_id VARCHAR(256),cdn_supplier VARCHAR(64))");jdbc.execute("CREATE TABLE sys_user(id BIGINT,route VARCHAR(64))");actor=SysUser.builder().id(1L).roleId(1L).status("normal").build();target=SysUser.builder().id(9L).roleId(2L).status("normal").route(route).build();users=mock(SysUserService.class);when(users.queryById(1L)).thenAnswer(i->actor);when(users.queryById(9L)).thenAnswer(i->target);registry=mock(ProviderRegistry.class);when(registry.resolve(route)).thenReturn(ProviderPersistenceTest.registration("active"));controller=new ProviderHostController(env,mock(PluginProductPolicy.class),registry,store,users);}
    MockHttpServletRequest request(JSONObject body){MockHttpServletRequest request=new MockHttpServletRequest();request.setMethod("POST");request.setServerName("site.example");request.setRemoteAddr("127.0.0.1");request.setContentType("application/json");request.addHeader("Authorization","Bearer "+token);request.setContent(body.toJSONString().getBytes(StandardCharsets.UTF_8));return request;}
    JSONObject input(){JSONObject body=new JSONObject();body.put("actorId","1");body.put("routeId",route);body.put("credentialRef","host-only-reference");return body;}
    @Test void loopbackTokenSiteAndCurrentNativeRoleRequired()throws Exception{
        MockHttpServletRequest outside=request(input());outside.setRemoteAddr("192.0.2.1");assertThrows(ResponseStatusException.class,()->controller.configure(outside));MockHttpServletRequest wrongHost=request(input());wrongHost.setServerName("other.example");assertThrows(ResponseStatusException.class,()->controller.configure(wrongHost));
        actor.setRoleId(2L);assertThrows(ResponseStatusException.class,()->controller.configure(request(input())));actor.setRoleId(1L);actor.setStatus("banned");assertThrows(ResponseStatusException.class,()->controller.configure(request(input())));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_account",Integer.class));
    }
    @Test void nativeAccountBindingIsDurableAndListDoesNotExposeCredentialReference()throws Exception{
        JSONObject configured=controller.configure(request(input()));JSONObject body=input();body.put("userId","9");body.put("accountId",configured.getString("accountId"));assertTrue(controller.bind(request(body)).getBooleanValue("bound"));assertEquals(configured.getString("accountId"),String.valueOf(ProviderBindingStore.number(store.userAccount(9L,route),"id")));JSONObject listed=controller.accounts(request(input()));assertFalse(listed.toJSONString().contains("credential_ref"));assertFalse(listed.toJSONString().contains("host-only-reference"));actor.setRoleId(2L);assertThrows(ResponseStatusException.class,()->controller.accounts(request(input())));
    }
    @Test void userBindingsAndDefaultRoutesBlockUninstallUntilExplicitMigration(){JSONObject configured=store.configure(1L,route,"host-reference");store.bind(9L,route,configured.getLong("accountId"));jdbc.update("INSERT INTO sys_user(id,route) VALUES(9,?)",route);assertEquals(1,store.refs(route).getLongValue("userBindings"));assertEquals(1,store.refs(route).getLongValue("defaultRoutes"));assertFalse(store.refs(route).getBooleanValue("canUninstall"));store.unbind(9L,route);assertFalse(store.refs(route).getBooleanValue("canUninstall"));jdbc.update("UPDATE sys_user SET route='self_hosted' WHERE id=9");assertTrue(store.refs(route).getBooleanValue("canUninstall"));}
}
