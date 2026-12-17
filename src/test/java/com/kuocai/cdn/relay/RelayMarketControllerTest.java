package com.kuocai.cdn.relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.JwtUtil;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;
import java.io.*;
import java.nio.file.*;
import java.util.Collections;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RelayMarketControllerTest {
    @TempDir Path home;
    private final MockEnvironment env=new MockEnvironment();
    private final PluginProductPolicy policy=mock(PluginProductPolicy.class);
    private final SysUserService users=mock(SysUserService.class);
    private RelayRuntime runtime;
    private RelayMarketController controller;
    private static final String ENDPOINT="/plugin-platform/v1/admin/official-relay";
    private final MockHttpSession session=new MockHttpSession();
    private final ObjectMapper mapper=new ObjectMapper();
    private final SysUser admin=new SysUser();

    @BeforeEach void setup(){
        env.setProperty("kuocai.relay.data-dir",home.resolve("private").toString());
        when(policy.profile()).thenReturn("open-source");
        when(policy.edition()).thenReturn("open-source");
        when(policy.productBuild()).thenReturn("K3.0.1");
        admin.setId(5L);admin.setRoleId(1L);admin.setStatus("certified");
        when(users.queryById(5L)).thenReturn(admin);
        runtime=new RelayRuntime(env,policy);
        controller=new RelayMarketController(runtime,users,env,policy);
    }
    @AfterEach void cleanup(){runtime.shutdown();}
    private MockHttpServletRequest request(String method){
        MockHttpServletRequest req=new MockHttpServletRequest(method,ENDPOINT);
        req.setAttribute(JwtUtil.CLAIMS_KEY,Collections.singletonMap("userId","5"));
        req.setAttribute("userId",5L);req.setSession(session);req.addHeader("Host","cdn.example.com");
        req.setContentType("application/json");
        return req;
    }
    private JsonNode send(MockHttpServletRequest req,int expected)throws Exception{
        MockHttpServletResponse res=new MockHttpServletResponse();
        controller.relay(req,res);
        assertEquals(expected,res.getStatus());
        assertTrue(res.getHeader("Cache-Control").contains("no-store"));
        return mapper.readTree(res.getContentAsByteArray());
    }
    private MockHttpServletRequest install(String body)throws Exception{
        String csrf=send(request("GET"),200).get("csrfToken").asText();
        MockHttpServletRequest req=request("POST");
        req.addHeader("X-CSRF-Token",csrf);
        req.setContent(body.getBytes("UTF-8"));return req;
    }
    private final String input="{\"action\":\"install\",\"revision\":\"0\"}";
    @Test void freshInstallRequiresLinkedSiteEvenWithClientClaims()throws Exception{
        JsonNode status=send(request("GET"),200);
        assertTrue(status.get("requiresLinkedSite").asBoolean());
        assertEquals("K3.0.1",status.get("version").asText());
        assertEquals("NOT_INSTALLED",status.get("state").asText());
        MockHttpServletRequest req=install(input);req.addHeader("X-Kuocai-Site-ID","untrusted");
        assertEquals("LINK_REQUIRED",send(req,409).get("code").asText());
        assertFalse(Files.exists(home.resolve("private")));
        assertNull(runtime.current());
    }
    @Test void activeDatabaseRoleAndNativeSessionAreRequired()throws Exception{
        MockHttpServletRequest req=request("GET");req.setAttribute("userId",6L);
        send(req,401);
        admin.setStatus("banned");send(request("GET"),403);
        admin.setStatus("certified");admin.setRoleId(2L);send(request("GET"),403);
        assertNull(runtime.current());
    }
    @Test void csrfOriginAndStrictShapeAreEnforcedBeforeWork()throws Exception{
        send(request("POST"),403);
        MockHttpServletRequest other=install(input);other.addHeader("Origin","https://unrelated.example.com");
        send(other,403);
        send(install("{\"action\":\"install\",\"revision\":\"0\",\"agentUrl\":\"http://example.com\"}"),400);
        send(install("{\"action\":\"enable\",\"action\":\"install\",\"revision\":\"0\"}"),400);
        send(install(input+input),400);
        assertFalse(Files.exists(home.resolve("private")));
    }
    @Test void commercialPolicyDenialAlwaysWins()throws Exception{
        doThrow(new IllegalArgumentException("denied")).when(policy).requireValid("cdn.example.com");
        assertEquals("LICENSE",send(request("GET"),403).get("code").asText());
    }
    @Test void gatewayProfilesKeepTheirOriginalEdition(){
        assertEquals("K3.0.0",PluginProductPolicy.gatewayBuild(env,policy));
        when(policy.edition()).thenReturn("professional");
        assertEquals("2.2.1.0",PluginProductPolicy.gatewayBuild(env,policy));
        env.setProperty("plugin-platform.gateway-build","K2.2.1.0");
        assertThrows(IllegalArgumentException.class,()->PluginProductPolicy.gatewayBuild(env,policy));
    }
    @Test void clientCannotChooseAThirdPartyGateway()throws Exception{
        env.setProperty("plugin-platform.site-host","cdn.example.com");
        env.setProperty("plugin-platform.agent-url","https://other.example.org");
        env.setProperty("plugin-platform.agent-token",java.util.UUID.randomUUID().toString());
        assertEquals("GATEWAY",send(install(input),503).get("code").asText());
        assertFalse(Files.exists(home.resolve("private")));
    }
}
