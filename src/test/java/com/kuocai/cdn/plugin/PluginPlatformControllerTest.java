package com.kuocai.cdn.plugin;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.service.CdnDomainService;
import com.kuocai.cdn.service.CdnDomainCacheService;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.net.HttpURLConnection;
import java.net.URI;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PluginPlatformControllerTest {
    @Test void anonymousAndNonAdminCannotReachAgent() throws Exception {
        SysUserService users=mock(SysUserService.class);CdnDomainService domains=mock(CdnDomainService.class);
        PluginPlatformController controller=new PluginPlatformController(new MockEnvironment(),users,domains,mock(PluginProductPolicy.class));
        MockHttpServletResponse response=new MockHttpServletResponse();
        controller.gateway(new MockHttpServletRequest("GET","/plugin-platform/v1/admin/state"),response);assertEquals(401,response.getStatus());
        SysUser user=new SysUser();user.setId(5L);user.setRoleId(2L);when(users.queryById(5L)).thenReturn(user);
        MockHttpServletRequest request=request("GET");request.setAttribute(JwtUtil.CLAIMS_KEY,new HashMap<String,String>(){{put("userId","5");put("role","admin");}});
        response=new MockHttpServletResponse();controller.gateway(request,response);assertEquals(403,response.getStatus());verifyNoInteractions(domains);
    }
    @Test void trustedContextUsesDatabaseRoleConfiguredHostAndNativeSnapshot() throws Exception {
        AtomicReference<JSONObject> seen=new AtomicReference<>();HttpURLConnection agent=mock(HttpURLConnection.class);
        when(agent.getResponseCode()).thenReturn(200);when(agent.getInputStream()).thenReturn(new ByteArrayInputStream("{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));
        doAnswer(invocation->{seen.set(JSONObject.parseObject(new String(Base64.getUrlDecoder().decode(invocation.getArgument(1,String.class)),StandardCharsets.UTF_8)));return null;}).when(agent).setRequestProperty(eq("X-Kuocai-Context"),anyString());
            SysUserService users=mock(SysUserService.class);CdnDomainService domains=mock(CdnDomainService.class);PluginProductPolicy policy=mock(PluginProductPolicy.class);
            SysUser user=new SysUser();user.setId(5L);user.setRoleId(1L);when(users.queryById(5L)).thenReturn(user);
            CdnDomain domain=new CdnDomain();domain.setRoute("self_hosted");when(domains.queryAll()).thenReturn(Collections.singletonList(domain));
            when(policy.edition()).thenReturn("channel");when(policy.productBuild()).thenReturn("2.2.1.0");
            MockEnvironment env=new MockEnvironment().withProperty("plugin-platform.agent-url","http://127.0.0.1:8092").withProperty("plugin-platform.agent-token",token).withProperty("plugin-platform.site-host","cdn.example.com");
            PluginPlatformController controller=new PluginPlatformController(env,users,domains,policy){@Override protected HttpURLConnection openConnection(URI endpoint){assertEquals("127.0.0.1",endpoint.getHost());return agent;}};MockHttpServletRequest request=request("GET");request.addHeader("X-Forwarded-Host","evil.test");request.addHeader("X-Kuocai-Context","forged");MockHttpServletResponse response=new MockHttpServletResponse();
            controller.gateway(request,response);assertEquals(200,response.getStatus());assertEquals("cdn.example.com",seen.get().getString("host"));assertEquals("5",seen.get().getString("actorId"));assertEquals(1,seen.get().getJSONObject("snapshot").getIntValue("domainCount"));verify(policy).requireValid("cdn.example.com");
            MockHttpServletRequest post=request("POST");post.setSession(request.getSession());post.setContentType("application/json");post.setContent("{}".getBytes(StandardCharsets.UTF_8));response=new MockHttpServletResponse();controller.gateway(post,response);assertEquals(403,response.getStatus());
            MockHttpServletRequest foreign=request("GET");foreign.removeHeader("Host");foreign.addHeader("Host","foreign.example.net");foreign.addHeader("X-Forwarded-Host","cdn.example.com");response=new MockHttpServletResponse();controller.gateway(foreign,response);assertEquals(403,response.getStatus());
            verify(agent).setRequestProperty("Authorization","Bearer "+token);
    }
    @Test void gatewayRejectsNonLoopbackConfigurationBeforeNetwork() throws Exception {
        SysUserService users=mock(SysUserService.class);SysUser user=new SysUser();user.setId(5L);user.setRoleId(1L);when(users.queryById(5L)).thenReturn(user);
        MockEnvironment env=new MockEnvironment().withProperty("plugin-platform.agent-url","http://example.com:8092").withProperty("plugin-platform.agent-token",token).withProperty("plugin-platform.site-host","cdn.example.com");
        MockHttpServletResponse response=new MockHttpServletResponse();new PluginPlatformController(env,users,mock(CdnDomainService.class),mock(PluginProductPolicy.class)).gateway(request("GET"),response);assertEquals(400,response.getStatus());
    }
    @Test void userViewProjectsOnlyOwnedDomainsAndRejectsForeignDetail() throws Exception {
        AtomicReference<JSONObject> seen=new AtomicReference<>();HttpURLConnection agent=mock(HttpURLConnection.class);when(agent.getResponseCode()).thenReturn(200);when(agent.getInputStream()).thenAnswer(call->new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
        doAnswer(call->{seen.set(JSONObject.parseObject(new String(Base64.getUrlDecoder().decode(call.getArgument(1,String.class)),StandardCharsets.UTF_8)));return null;}).when(agent).setRequestProperty(eq("X-Kuocai-Context"),anyString());
        SysUserService users=mock(SysUserService.class);CdnDomainService domains=mock(CdnDomainService.class);PluginProductPolicy policy=mock(PluginProductPolicy.class);SysUser user=new SysUser();user.setId(5L);user.setRoleId(2L);when(users.queryById(5L)).thenReturn(user);
        CdnDomain domain=new CdnDomain();domain.setDomainId("owned-one");domain.setDomainName("static.customer.com");domain.setRoute("self_hosted");domain.setDomainStatus("online");domain.setUserId(5L);when(domains.queryByUserId(5L)).thenReturn(Collections.singletonList(domain));when(policy.edition()).thenReturn("channel");when(policy.productBuild()).thenReturn("2.2.1.0");
        MockEnvironment env=new MockEnvironment().withProperty("plugin-platform.agent-url","http://127.0.0.1:8092").withProperty("plugin-platform.agent-token",token).withProperty("plugin-platform.site-host","cdn.example.com");
        PluginPlatformController controller=new PluginPlatformController(env,users,domains,policy){@Override protected HttpURLConnection openConnection(URI endpoint){return agent;}};
        MockHttpServletRequest view=request("GET");view.setRequestURI("/plugin-platform/v1/view/state");view.addParameter("view","domain");view.addParameter("domainId","owned-one");MockHttpServletResponse response=new MockHttpServletResponse();controller.gateway(view,response);assertEquals(200,response.getStatus());assertFalse(seen.get().getBooleanValue("admin"));
        JSONObject dto=seen.get().getJSONObject("snapshot").getJSONArray("domains").getJSONObject(0);assertEquals("owned-one",dto.getString("id"));assertEquals("static.customer.com",dto.getString("domain"));assertFalse(dto.containsKey("vendorAccountId"));verify(domains,never()).queryAll();
        MockHttpServletRequest foreign=request("GET");foreign.setRequestURI("/plugin-platform/v1/view/state");foreign.addParameter("domainId","other-user");response=new MockHttpServletResponse();controller.gateway(foreign,response);assertEquals(403,response.getStatus());
    }
    @Test void nativeCacheBrokerConsumesScopedTicketAndCallsOriginalQuotaRouteOwner() throws Exception {
        AtomicReference<JSONObject> seen=new AtomicReference<>();AtomicReference<PluginPlatformController> ref=new AtomicReference<>();AtomicReference<String> lastTicket=new AtomicReference<>();List<Integer> statuses=new ArrayList<>();HttpURLConnection agent=mock(HttpURLConnection.class);
        SysUserService users=mock(SysUserService.class);CdnDomainService domains=mock(CdnDomainService.class);CdnDomainCacheService cache=mock(CdnDomainCacheService.class);PluginProductPolicy policy=mock(PluginProductPolicy.class);SysUser user=new SysUser();user.setId(5L);user.setRoleId(2L);when(users.queryById(5L)).thenReturn(user);
        CdnDomain domain=new CdnDomain();domain.setDomainId("owned-one");domain.setDomainName("static.customer.com");domain.setRoute("self_hosted");when(domains.queryByUserId(5L)).thenReturn(Collections.singletonList(domain));when(policy.edition()).thenReturn("channel");when(policy.productBuild()).thenReturn("2.2.1.0");when(cache.purchaseTicket(anyString(),anyList(),anyString(),anyString(),anyLong(),isNull())).thenReturn("");
        JSONObject invocation=JSONObject.parseObject("{\"capability\":\"cdn.cache.purge\",\"action\":\"cache.purge\",\"resource\":\"assigned-routes\",\"input\":{\"domainId\":\"owned-one\",\"urls\":[\"https://static.customer.com/a.css\"],\"type\":\"file\",\"confirmMutation\":true}}");
        doAnswer(call->{seen.set(JSONObject.parseObject(new String(Base64.getUrlDecoder().decode(call.getArgument(1,String.class)),StandardCharsets.UTF_8)));return null;}).when(agent).setRequestProperty(eq("X-Kuocai-Context"),anyString());
        when(agent.getInputStream()).thenAnswer(call->new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));when(agent.getOutputStream()).thenAnswer(call->new ByteArrayOutputStream());
        when(agent.getResponseCode()).thenAnswer(call->{String ticket=seen.get().getString("hostTicket");if(ticket!=null){lastTicket.set(ticket);JSONObject body=new JSONObject(invocation);body.put("hostTicket",ticket);MockHttpServletResponse callback=new MockHttpServletResponse();ref.get().executeHost(hostRequest(body),callback);statuses.add(callback.getStatus());MockHttpServletResponse replay=new MockHttpServletResponse();ref.get().executeHost(hostRequest(body),replay);statuses.add(replay.getStatus());}return 200;});
        MockEnvironment env=new MockEnvironment().withProperty("plugin-platform.agent-url","http://127.0.0.1:8092").withProperty("plugin-platform.agent-token",token).withProperty("plugin-platform.site-host","CDN.EXAMPLE.COM").withProperty("plugin-platform.cache-purge-enabled","true");
        PluginPlatformController controller=new PluginPlatformController(env,users,domains,policy){@Override protected HttpURLConnection openConnection(URI endpoint){return agent;}};controller.setCacheService(cache);ref.set(controller);
        MockHttpServletRequest initial=request("GET");initial.setRequestURI("/plugin-platform/v1/view/state");controller.gateway(initial,new MockHttpServletResponse());MockHttpServletRequest post=request("POST");post.setRequestURI("/plugin-platform/v1/view/installations/com.example.cache/invoke");post.setSession(initial.getSession());post.addHeader("X-CSRF-Token",initial.getSession().getAttribute("pluginPlatformCsrf"));post.setContentType("application/json");post.setContent(invocation.toJSONString().getBytes(StandardCharsets.UTF_8));MockHttpServletResponse response=new MockHttpServletResponse();controller.gateway(post,response);
        assertEquals(200,response.getStatus());assertEquals(Arrays.asList(200,403),statuses);assertNotNull(lastTicket.get());verify(cache,times(1)).purchaseTicket(eq("cache_refresh_url"),eq(Collections.singletonList("https://static.customer.com/a.css")),eq("refresh"),eq("file"),eq(5L),isNull());
        JSONObject body=new JSONObject(invocation);body.put("hostTicket",lastTicket.get());MockHttpServletRequest publicRequest=hostRequest(body);publicRequest.setRemoteAddr("203.0.113.1");MockHttpServletResponse denied=new MockHttpServletResponse();controller.executeHost(publicRequest,denied);assertEquals(403,denied.getStatus());
    }
    @Test void publicGatewayForwardsOnlyAnonymousPrincipalWithoutReadingAccountOrCreatingSession() throws Exception {
        HttpURLConnection agent=mock(HttpURLConnection.class);when(agent.getResponseCode()).thenReturn(200);when(agent.getInputStream()).thenReturn(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));AtomicReference<JSONObject> seen=new AtomicReference<>();
        doAnswer(call->{seen.set(JSONObject.parseObject(new String(Base64.getUrlDecoder().decode(call.getArgument(1,String.class)),StandardCharsets.UTF_8)));return null;}).when(agent).setRequestProperty(eq("X-Kuocai-Context"),anyString());
        SysUserService users=mock(SysUserService.class);CdnDomainService domains=mock(CdnDomainService.class);PluginProductPolicy policy=mock(PluginProductPolicy.class);when(policy.edition()).thenReturn("channel");when(policy.productBuild()).thenReturn("2.2.1.0");
        MockEnvironment env=new MockEnvironment().withProperty("plugin-platform.agent-url","http://127.0.0.1:8092").withProperty("plugin-platform.agent-token",token).withProperty("plugin-platform.site-host","cdn.example.com");PluginPlatformController controller=new PluginPlatformController(env,users,domains,policy){@Override protected HttpURLConnection openConnection(URI endpoint){return agent;}};
        MockHttpServletRequest request=new MockHttpServletRequest("GET","/plugin-platform/v1/public/state");request.addHeader("Host","cdn.example.com");request.addHeader("Cookie","private-cookie");request.addHeader("X-Kuocai-Context","forged-admin");MockHttpServletResponse response=new MockHttpServletResponse();controller.publicGateway(request,response);
        assertEquals(200,response.getStatus());assertNull(request.getSession(false));verifyNoInteractions(users,domains);assertEquals(new HashSet<>(Arrays.asList("principal","host","edition","productBuild","productAllows","routeAllows")),seen.get().keySet());assertEquals("public",seen.get().getString("principal"));assertFalse(seen.get().getBooleanValue("routeAllows"));verify(agent,never()).setRequestProperty(eq("Cookie"),anyString());verify(policy).requireValid("cdn.example.com");
    }
    @Test void backgroundUsesFreshDatabaseRoleAndOnlyCurrentlyPermittedDomainDTO() throws Exception {
        SysUserService users=mock(SysUserService.class);CdnDomainService domains=mock(CdnDomainService.class);PluginProductPolicy policy=mock(PluginProductPolicy.class);PluginNativeBroker broker=mock(PluginNativeBroker.class);SysUser actor=new SysUser();actor.setId(5L);actor.setRoleId(2L);actor.setStatus("certified");when(users.queryById(5L)).thenReturn(actor);
        CdnDomain own=new CdnDomain();own.setId(11L);own.setDomainName("owned.example.com");own.setRoute("self_hosted");CdnDomain unavailable=new CdnDomain();unavailable.setId(12L);when(domains.queryByUserId(5L)).thenReturn(Arrays.asList(own,unavailable));when(broker.mayRead(own)).thenReturn(true);
        MockEnvironment env=new MockEnvironment().withProperty("plugin-platform.agent-token",token).withProperty("plugin-platform.site-host","cdn.example.com").withProperty("plugin-platform.background-enabled","true");PluginPlatformController controller=new PluginPlatformController(env,users,domains,policy);controller.setNativeBroker(broker);
        JSONObject input=JSONObject.parseObject("{\"actorId\":\"5\",\"admin\":false,\"backgroundGrantId\":\"grant-review\"}");MockHttpServletRequest request=hostRequest(input);request.setRequestURI("/api/plugin-platform-host/v1/background-context");MockHttpServletResponse response=new MockHttpServletResponse();controller.backgroundContext(request,response);assertEquals(200,response.getStatus());JSONObject context=JSONObject.parseObject(response.getContentAsString());assertEquals(1,context.getJSONObject("snapshot").getJSONArray("domains").size());assertFalse(context.containsKey("csrfToken"));assertFalse(context.containsKey("hostTicket"));verify(users).queryById(5L);verify(users,never()).queryCacheUserById(anyLong());verify(domains,never()).queryAll();
        actor.setRoleId(1L);request.setContent(input.toJSONString().getBytes(StandardCharsets.UTF_8));response=new MockHttpServletResponse();controller.backgroundContext(request,response);assertEquals(403,response.getStatus());
        MockHttpServletRequest foreign=hostRequest(input);foreign.setRemoteAddr("203.0.113.1");response=new MockHttpServletResponse();controller.backgroundContext(foreign,response);assertEquals(403,response.getStatus());
    }
    static MockHttpServletRequest hostRequest(JSONObject body){MockHttpServletRequest request=new MockHttpServletRequest("POST","/api/plugin-platform-host/v1/execute");request.setRemoteAddr("127.0.0.1");request.addHeader("Host","cdn.example.com");request.addHeader("Authorization","Bearer "+token);request.setContentType("application/json");request.setContent(body.toJSONString().getBytes(StandardCharsets.UTF_8));return request;}
    static final String token="isolated-test-token-32-characters-minimum";
    static MockHttpServletRequest request(String method){MockHttpServletRequest request=new MockHttpServletRequest(method,"/plugin-platform/v1/admin/state");request.addHeader("Host","cdn.example.com");Map<String,String> claims=new HashMap<>();claims.put("userId","5");request.setAttribute(JwtUtil.CLAIMS_KEY,claims);return request;}
}
