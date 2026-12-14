package com.kuocai.cdn.controller.rest;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.annotation.AuthorLimiter;
import com.kuocai.cdn.aspect.AuthorAspect;
import com.kuocai.cdn.aspect.LogAspect;
import com.kuocai.cdn.component.GlobalExceptionHandler;
import com.kuocai.cdn.component.GlobalRestExceptionHandler;
import com.kuocai.cdn.component.LoginHandlerInterceptor;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.exception.AuthorityException;
import com.kuocai.cdn.service.AccountDatabase;
import com.kuocai.cdn.util.PasswordUtils;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.Signature;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.UndeclaredThrowableException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** Tests the real write methods, SQL persistence and advice, with a synthetic servlet principal. */
class Qa013UserAuditTest {
    private static final String PATH = "/SysUser/addUser";
    private static final String NAME = "qa013retry";

    private static String secret() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    private static RespResult create(SysUserController controller, String password) {
        return controller.addUser(NAME, password, NAME + "@example.invalid", null, null, null, null,
                2L, null, null, null, 0, null);
    }

    @Test void verificationAuditsNeverInspectAttachmentsOrProviderArguments() throws Exception {
        Object rejected = new Object() {
            public String getName() { throw new AssertionError("identity object inspected"); }
            @Override public String toString() { throw new AssertionError("identity object formatted"); }
        };
        int count = 0;
        for (Class<?> owner : new Class<?>[]{RealNameAuthenticationController.class, FaceCertifyVerifyController.class,
                com.kuocai.cdn.controller.redirect.AlipayAuthenticationRedirect.class,
                com.kuocai.cdn.controller.system.PersonCenterPageController.class}) {
            for (java.lang.reflect.Method method : owner.getDeclaredMethods()) {
                if (method.getAnnotation(PostMapping.class) == null &&
                        method.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class) == null) continue;
                assertTrue(com.kuocai.cdn.aspect.AuditArguments.requiresRedaction(method));
                assertEquals("{\"policy\":\"identity-inputs-redacted\"}",
                        com.kuocai.cdn.aspect.AuditArguments.serialize(method, new Object[]{rejected, rejected, secret()}));
                count++;
            }
        }
        assertTrue(count >= 10);
    }

    @Test void identityErrorDoesNotReflectCallbackReferenceOrRejectedInput() throws Exception {
        String mark = secret();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/local/FaceCertifyVerify/i/" + mark);
        request.setContextPath("/local");
        request.addHeader("Accept", "application/json");
        MockHttpServletResponse response = new MockHttpServletResponse();
        new GlobalExceptionHandler().handleException(new IllegalArgumentException(mark), request, response,
                new org.springframework.ui.ExtendedModelMap());
        assertEquals(500, response.getStatus());
        assertFalse(response.getContentAsString().contains(mark));
        assertTrue(response.getContentAsString().contains("[protected]"));
    }

    @Test void unavailableAuthenticationStopsBeforeLookupOrInputCollection() {
        com.kuocai.cdn.service.SysUserService users = mock(com.kuocai.cdn.service.SysUserService.class);
        com.kuocai.cdn.service.FaceCertifyVerifyService face = mock(com.kuocai.cdn.service.FaceCertifyVerifyService.class);
        FaceCertifyVerifyController controller = new FaceCertifyVerifyController(users);
        setField(controller, "sysUserService", users);
        setField(controller, "faceCertifyVerifyService", face);
        RespResult result = controller.verify(secret(), secret(), secret());
        assertEquals("FAIL", result.getCode());
        assertEquals("个人认证服务暂不可用，请联系网站管理员", result.getMessage());
        verify(face).isConfigured();
        verifyNoMoreInteractions(face);
        verifyNoInteractions(users);
    }

    @Test void incompletePersonalSettingsStopBeforeConstructingAnSdkClient() throws Exception {
        com.kuocai.cdn.vo.AlipayAuthenticationConfigVo settings = new com.kuocai.cdn.vo.AlipayAuthenticationConfigVo();
        for (int step=0; step<3; step++) {
            if (step==1) settings.setAppIdAlipay("non-working-test-marker");
            if (step==2) settings.setPrivateKeyAlipay("non-working-test-marker");
            com.kuocai.cdn.exception.BusinessException failure = assertThrows(com.kuocai.cdn.exception.BusinessException.class,
                    () -> com.kuocai.cdn.api.aliyun.faceCertifyVerify.FaceCertifyVerifyApi.requireConfigured(settings));
            assertEquals("个人认证服务暂不可用，请联系网站管理员",failure.getMessage());
        }
    }

    @Test void configAuditNeverFormatsSubmittedObjectsOrFiles() throws Exception {
        Object unexpected = new Object(){
            public String getSecret() { throw new AssertionError("configuration was traversed"); }
            @Override public String toString() { throw new AssertionError("configuration was formatted"); }
        };
        int covered = 0;
        for (Class<?> owner : new Class<?>[]{SysConfigController.class,SetupController.class}) {
            for (java.lang.reflect.Method method : owner.getDeclaredMethods()) {
                if (method.getAnnotation(PostMapping.class)==null) continue;
                assertTrue(com.kuocai.cdn.aspect.AuditArguments.requiresRedaction(method));
                assertEquals("{\"policy\":\"config-values-redacted\"}",
                    com.kuocai.cdn.aspect.AuditArguments.serialize(method,new Object[]{unexpected,secret()}));
                covered++;
            }
        }
        assertTrue(covered>=10);
    }

    @Test void bindingFailureDoesNotExposeRejectedConfigText() throws Exception {
        String marker=secret();
        MockHttpServletRequest request=new MockHttpServletRequest("POST","/app/SysConfig/saveEmailConfig");
        request.setContextPath("/app");
        request.addHeader("Accept","application/json");
        MockHttpServletResponse response=new MockHttpServletResponse();
        com.kuocai.cdn.component.GlobalExceptionHandler handler=new com.kuocai.cdn.component.GlobalExceptionHandler();
        ch.qos.logback.classic.Logger logger=(ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(handler.getClass());
        ch.qos.logback.classic.Level previous=logger.getLevel();
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> sink=
                new ch.qos.logback.core.read.ListAppender<>();
        sink.start();
        logger.addAppender(sink);
        try {
            logger.setLevel(ch.qos.logback.classic.Level.ERROR);
            handler.handleException(new IllegalArgumentException(marker),request,response,new org.springframework.ui.ExtendedModelMap());
            assertEquals(500,response.getStatus());
            assertFalse(response.getContentAsString().contains(marker));
            assertFalse(sink.list.isEmpty());
            for(ch.qos.logback.classic.spi.ILoggingEvent event : sink.list) {
                assertFalse(event.getFormattedMessage().contains(marker));
                assertNull(event.getThrowableProxy());
            }
        } finally {
            logger.setLevel(previous);
            logger.detachAppender(sink);
            sink.stop();
        }
    }

    @Test void missingOrUnusableRoleCannotLeaveAnUnreachableIdentity() throws Exception {
        try (AccountDatabase db = new AccountDatabase()) {
            SysUserController controller = new SysUserController(db.users);
            authorizeCreation(controller);
            db.sql.execute("INSERT INTO sys_role(id,role_code,role_name) VALUES (3,'  ','missing-code')");
            for (Long roleId : new Long[]{null, 91013L, 3L}) {
                RespResult result = controller.addUser(NAME, secret(), NAME + "@example.invalid",
                        null, null, null, null, roleId, null, null, null, 0, null);
                assertEquals("FAIL", result.getCode());
                assertTrue(result.getMessage().contains("角色"));
                assertEquals(0, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class).intValue());
                assertEquals(0, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account", Integer.class).intValue());
            }
        }
    }

    @Test void persistedAuditCoversRejectedInsertSuccessAndDuplicateWithoutSensitiveInputs() throws Exception {
        RequestAttributes previous = RequestContextHolder.getRequestAttributes();
        try (AccountDatabase db = new AccountDatabase()) {
            SysUser actor = SysUser.builder().id(7013L).roleId(1L).userName("qa013operator").build();
            MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
            request.setRemoteAddr("192.0.2.50");
            request.getSession().setAttribute("loginUser", actor);
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            SysUserController target = new SysUserController(db.users);
            setField(target, "request", request);
            setField(target, "loginUser", actor);
            setField(target, "loginUserRoleCode", "admin");
            LogAspect logs = new LogAspect();
            setField(logs, "operationLogDao", db.audit);
            AspectJProxyFactory factory = new AspectJProxyFactory(target);
            factory.setProxyTargetClass(true);
            factory.addAspect(new AuthorAspect());
            factory.addAspect(logs);
            SysUserController controller = factory.getProxy();
            String password = secret();
            db.rejectAccountWrites();
            RespResult failure = create(controller, password);
            assertEquals("FAIL", failure.getCode());
            assertFalse(failure.getMessage().contains("QA013_FAIL_ACCOUNT"));
            assertFalse(failure.getMessage().contains(password));
            assertTrue(db.users.queryUserByUserName(NAME).isEmpty());
            db.allowAccountWrites();
            assertEquals("SUCCESS", create(controller, password).getCode());
            assertEquals("FAIL", create(controller, password).getCode());
            List<SysUser> users = db.users.queryUserByUserName(NAME);
            assertEquals(1, users.size());
            assertEquals(1, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account", Integer.class).intValue());
            List<Map<String,Object>> rows = db.sql.queryForList("SELECT * FROM operation_log ORDER BY id");
            assertEquals(3, rows.size());
            assertEquals("FAIL", rows.get(0).get("response"));
            assertEquals("SUCCESS", rows.get(1).get("response"));
            assertEquals("FAIL", rows.get(2).get("response"));
            for (Map<String,Object> row : rows) {
                assertEquals(actor.getId(), row.get("user_id"));
                assertEquals(PATH, row.get("url"));
                JSONObject safe = JSON.parseObject((String) row.get("request"));
                assertEquals("addUser-safe-v1", safe.getString("policy"));
                assertEquals(Boolean.TRUE, safe.getBoolean("roleIsStandard2"));
                assertEquals(Boolean.FALSE, safe.getBoolean("avatarArgumentNonNull"));
                assertFalse(row.toString().contains(password));
                assertFalse(row.toString().contains(users.get(0).getUserPwd()));
                assertFalse(row.toString().contains(NAME));
            }
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    @Test void openEditionNeedsAUsableLoginForNewOrdinaryUsers() throws Exception {
        try (AccountDatabase db = new AccountDatabase()) {
            SysUserController admin = new SysUserController(db.users);
            authorizeCreation(admin);
            String password = secret();
            for (String blank : new String[]{null, "", "  "}) {
                RespResult response = admin.addUser(NAME, password, blank, blank, null, null, null,
                        2L, null, null, null, 0, null);
                assertEquals("FAIL", response.getCode());
                assertTrue(response.getMessage().contains("手机号或邮箱"));
                assertTrue(db.users.queryUserByUserName(NAME).isEmpty());
            }
            assertEquals(0, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account",Integer.class).intValue());
            assertEquals("SUCCESS", admin.addUser(NAME, password, "", "13800000002", null, null, null,
                    2L, null, null, null, 0, null).getCode());
            assertEquals(1, db.users.queryByAccount("13800000002",2L).size());
            assertTrue(db.users.queryByAccount(NAME,2L).isEmpty());
        }
    }

    @Test void deniedRoleIsLoggedWithoutFormattingTheWholeUser() throws Exception {
        SysUser actor = SysUser.builder().id(9013L).roleId(2L).userName("private-marker")
                .userPwd(PasswordUtils.hash(secret())).build();
        SysUserController target = new SysUserController(null);
        setField(target, "loginUser", actor);
        setField(target, "loginUserRoleCode", "user");
        JoinPoint call = mock(JoinPoint.class);
        when(call.getTarget()).thenReturn(target);
        Signature signature = mock(Signature.class);
        when(signature.toString()).thenReturn("SysUserController.addUser");
        when(call.getSignature()).thenReturn(signature);
        AuthorityException rejected = assertThrows(AuthorityException.class,
                () -> new AuthorAspect().checkAdminPermission(call, mock(AuthorLimiter.class)));
        assertFalse(rejected.getMessage().contains(actor.getUserName()));
        assertFalse(rejected.getMessage().contains(actor.getUserPwd()));
        assertTrue(rejected.getMessage().contains("9013"));
    }

    @RestController
    static class DeniedOperation {
        @PostMapping("/qa013/only-test")
        public void denied() {
            // A checked exception from the aspect crosses a controller proxy.
            throw new UndeclaredThrowableException(new AuthorityException("private-actor-marker"));
        }
    }

    @Test void bothAdviceOrdersRecognizeWrappedDenialAndReturnSameHttpStatus() throws Exception {
        for (boolean restFirst : new boolean[]{false, true}) {
            GlobalExceptionHandler general = new GlobalExceptionHandler();
            GlobalRestExceptionHandler rest = new GlobalRestExceptionHandler();
            Object[] advice = restFirst ? new Object[]{rest, general} : new Object[]{general, rest};
            MockMvc mvc = MockMvcBuilders.standaloneSetup(new DeniedOperation()).setControllerAdvice(advice).build();
            MockHttpServletResponse response = mvc.perform(post("/qa013/only-test").accept("application/json"))
                    .andReturn().getResponse();
            assertEquals(403, response.getStatus());
            String body = response.getContentAsString();
            assertEquals("NO_AUTHORITY", JSON.parseObject(body).getString("code"));
            assertFalse(body.contains("private-actor-marker"));
            assertFalse(body.contains("AuthorityException"));
        }
    }

    @Test void expiredPostNeverEchoesSubmittedDataIntoRedirect() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        request.setParameter("userName", NAME);
        request.setParameter("userPwd", secret());
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(new LoginHandlerInterceptor().preHandle(request, response, new Object()));
        assertTrue("/user-login".equals(response.getRedirectedUrl()), "POST body must stay out of redirect");
    }

    @Test void expiredAjaxStillGetsUnauthorizedWithoutRedirect() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        request.addHeader("X-Requested-With", "XMLHttpRequest");
        String password = secret();
        request.setParameter("userPwd", password);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(new LoginHandlerInterceptor().preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
        assertNull(response.getRedirectedUrl());
        assertFalse(response.getContentAsString().contains(password));
    }

    @Test void anonymousDashboardNavigationStillReturnsToOriginalPage() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/dashboard");
        request.setQueryString("tab=overview");
        request.setParameter("tab","overview");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(new LoginHandlerInterceptor().preHandle(request, response, new Object()));
        assertEquals("/user-login?callback=%2Fdashboard%3Ftab%3Doverview", response.getRedirectedUrl());
    }

    private MockHttpServletRequest authorizeCreation(SysUserController controller) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
        request.setRemoteAddr("127.0.0.1");
        SysUser actor = SysUser.builder().id(7013L).roleId(1L).userName("qa013operator").build();
        request.getSession(true).setAttribute("loginUser",actor);
        setField(controller,"request",request);
        setField(controller,"loginUser",actor);
        setField(controller,"loginUserRoleCode","admin");
        return request;
    }

    @Test void auditWriteFailureRollsBackBothRowsAndCanBeRetried() throws Exception {
        RequestAttributes previous=RequestContextHolder.getRequestAttributes();
        try(AccountDatabase db=new AccountDatabase()){
            SysUserController target=new SysUserController(db.users);
            MockHttpServletRequest request=authorizeCreation(target);
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            request.addHeader("X-Forwarded-For","198.51.100.18");
            LogAspect logging=new LogAspect();
            setField(logging,"operationLogDao",db.audit);
            AspectJProxyFactory factory=new AspectJProxyFactory(target);
            factory.setProxyTargetClass(true);
            factory.addAspect(new AuthorAspect());factory.addAspect(logging);
            SysUserController audited=factory.getProxy();
            db.sql.execute("ALTER TABLE operation_log ADD CONSTRAINT qa013_audit_reject CHECK (response <> 'SUCCESS')");
            String password=secret();
            RespResult result=create(audited,password);
            assertEquals("FAIL",result.getCode());
            assertFalse(result.getMessage().contains(password));
            assertFalse(result.getMessage().contains("qa013_audit_reject"));
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user",Integer.class).intValue());
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account",Integer.class).intValue());
            assertEquals("FAIL",db.sql.queryForObject("SELECT response FROM operation_log",String.class));
            db.sql.execute("ALTER TABLE operation_log DROP CONSTRAINT qa013_audit_reject");
            assertEquals("SUCCESS",create(audited,password).getCode());
            assertEquals(1,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user",Integer.class).intValue());
            assertEquals(1,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account",Integer.class).intValue());
            assertEquals(2,db.sql.queryForObject("SELECT COUNT(*) FROM operation_log",Integer.class).intValue());
            for(Map<String,Object> row:db.sql.queryForList("SELECT * FROM operation_log")){
                assertEquals("127.0.0.1",row.get("ip"));
                assertEquals(7013L,((Number)row.get("user_id")).longValue());
                assertFalse(row.toString().contains(password));
                assertFalse(row.toString().contains(NAME));
                assertEquals("addUser-safe-v1",JSON.parseObject((String)row.get("request")).getString("policy"));
            }
        }finally{RequestContextHolder.setRequestAttributes(previous);}
    }

    @Test void zeroRowsFromAuditIsNotACommit() throws Exception {
        try(AccountDatabase db=new AccountDatabase()){
            SysUserController controller=new SysUserController(db.users);
            authorizeCreation(controller);
            setField(db.users,"operationLogDao",mock(com.kuocai.cdn.dao.OperationLogDao.class));
            assertEquals("FAIL",create(controller,secret()).getCode());
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user",Integer.class).intValue());
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account",Integer.class).intValue());
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM operation_log",Integer.class).intValue());
        }
    }

    @Test void missingOrMismatchedAdminSessionCannotCreate() throws Exception {
        try(AccountDatabase db=new AccountDatabase()) {
            SysUserController controller=new SysUserController(db.users);
            assertEquals("FAIL",create(controller,secret()).getCode());
            MockHttpServletRequest request=authorizeCreation(controller);
            request.getSession().setAttribute("loginUser",SysUser.builder().id(7014L).roleId(1L).userName("another").build());
            assertEquals("FAIL",create(controller,secret()).getCode());
            request.getSession().setAttribute("loginUser",SysUser.builder().id(7013L).roleId(2L).userName("another").build());
            assertEquals("FAIL",create(controller,secret()).getCode());
            request.getSession().invalidate();
            assertEquals("FAIL",create(controller,secret()).getCode());
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user",Integer.class).intValue());
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account",Integer.class).intValue());
        }
    }

    @Test void servletCallsCannotUseTheUnattributedProvisioningMethod() throws Exception {
        RequestAttributes previous=RequestContextHolder.getRequestAttributes();
        try(AccountDatabase db=new AccountDatabase()) {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest("POST",PATH)));
            assertThrows(com.kuocai.cdn.exception.BusinessException.class,()->db.users.addUser(NAME,secret(),
                    NAME+"@example.invalid",null,null,null,null,2L,null,null,null,null,0));
            assertEquals(0,db.sql.queryForObject("SELECT COUNT(*) FROM sys_user",Integer.class).intValue());
        }finally{RequestContextHolder.setRequestAttributes(previous);}
    }

    @Test void effectiveAddressNeverNeedsAHostnameOrUntrustedHeader() {
        MockHttpServletRequest request=new MockHttpServletRequest();
        request.addHeader("X-Forwarded-For","198.51.100.1, 127.0.0.1");
        request.addHeader("Proxy-Client-IP","198.51.100.2");
        request.addHeader("WL-Proxy-Client-IP","198.51.100.3");
        for(String peer:new String[]{"127.0.0.1","192.0.2.1","::1","2001:db8::1"}){
            request.setRemoteAddr(peer);
            assertEquals(peer,com.kuocai.cdn.util.BrowserUtils.getIp(request));
        }
        for(String invalid:new String[]{"","invalid.localhost","192.0.2.1:22","[::1]","fe80::1%en0",",","[bad]","192.0.2.5\n"}){
            request.setRemoteAddr(invalid);
            assertEquals("unknown",com.kuocai.cdn.util.BrowserUtils.getIp(request));
        }
        assertEquals("unknown",com.kuocai.cdn.util.BrowserUtils.getIp(null));
    }

    @Test void privateAndUnsupportedAddressesNeverLeaveTheLoginPath() {
        net.dreamlu.mica.ip2region.core.Ip2regionSearcher index=mock(net.dreamlu.mica.ip2region.core.Ip2regionSearcher.class);
        for(String ip:new String[]{null,"unknown","::1","127.0.0.1","127.0.0.8","172.16.5.2","192.168.2.3","10.0.0.1",
                "169.254.169.254","239.1.1.1","198.51.100.4","255.255.255.255","100.64.0.1","example.invalid","1.2.3.4&x=y"}){
            assertNull(com.kuocai.cdn.util.BrowserUtils.getIpInfo(ip,index));
        }
        verify(index,never()).memorySearch(anyString());
    }

    @Test void localRegionLookupKeepsMissingValuesExplicit() {
        net.dreamlu.mica.ip2region.core.Ip2regionSearcher index=mock(net.dreamlu.mica.ip2region.core.Ip2regionSearcher.class);
        net.dreamlu.mica.ip2region.core.IpInfo area=new net.dreamlu.mica.ip2region.core.IpInfo();
        area.setCountry("示例地区");area.setCity("0");
        when(index.memorySearch("1.1.1.1")).thenReturn(area);
        Map<String,Object> values=com.kuocai.cdn.util.BrowserUtils.getIpInfo("1.1.1.1",index);
        assertEquals("示例地区",values.get("country"));assertEquals("未知",values.get("city"));assertEquals("未知",values.get("districts"));
        assertNull(com.kuocai.cdn.util.BrowserUtils.getIpInfo("8.8.8.8",index));
        assertNull(com.kuocai.cdn.util.BrowserUtils.getIpInfo("1.1.1.1",null));
    }

    @Test void oversizeEmailIsRejectedBeforeRegistrationOrCreation() {
        SysUserController target = new SysUserController(null);
        com.kuocai.cdn.vo.UserVo input = new com.kuocai.cdn.vo.UserVo();
        String email = String.join("", java.util.Collections.nCopies(240, "x")) + "@example.invalid";
        input.setEmail(email);
        input.setUserName(NAME);
        input.setCode("0123");
        input.setUserPwd(secret());
        assertEquals("邮箱格式不正确", target.registerUserByEmail(input).getMessage());
        assertEquals("邮箱格式不正确", target.addUser(NAME,secret(),email,null,null,null,null,
                2L,null,null,null,0,null).getMessage());
    }
}
