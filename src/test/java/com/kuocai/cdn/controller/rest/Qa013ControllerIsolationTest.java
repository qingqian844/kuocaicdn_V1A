package com.kuocai.cdn.controller.rest;

import com.kuocai.cdn.annotation.AuthorLimiter;
import com.kuocai.cdn.aspect.AuthorAspect;
import com.kuocai.cdn.controller.login.LoginController;
import com.kuocai.cdn.controller.system.DashboardPageController;
import com.kuocai.cdn.controller.system.FrontPageController;
import com.kuocai.cdn.controller.system.SystemSettingsPageController;
import com.kuocai.cdn.controller.system.UserManagePageController;
import com.kuocai.cdn.exception.AuthorityException;
import org.aspectj.lang.JoinPoint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedGenericBeanDefinition;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationScopeMetadataResolver;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.RequestScope;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.SessionScope;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A poll and a foreground operation can share an HTTP session, never request fields. */
class Qa013ControllerIsolationTest {
    private static String scope(Class<?> type) {
        return new AnnotationScopeMetadataResolver()
                .resolveScopeMetadata(new AnnotatedGenericBeanDefinition(type)).getScopeName();
    }

    @Test
    void entryAndInstallHandlersKeepTheirRequestStateSeparate() {
        for (Class<?> type : new Class<?>[]{LoginController.class, FrontPageController.class,
                DashboardPageController.class, UserManagePageController.class, SystemSettingsPageController.class,
                SysConfigController.class, SysUserController.class, SelfHostedNodeController.class}) {
            assertEquals("request", scope(type), type.getName());
        }
    }

    private static ServletRequestAttributes request(MockHttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        return new ServletRequestAttributes(request);
    }

    private static void authorize(SelfHostedNodeController controller) throws Exception {
        JoinPoint call = mock(JoinPoint.class);
        when(call.getTarget()).thenReturn(controller);
        new AuthorAspect().checkAdminPermission(call,
                SelfHostedNodeController.class.getMethod("list").getAnnotation(AuthorLimiter.class));
    }

    @Test
    void aSecondRequestDuringPermissionCheckCannotResetOrInheritTheFirstRole() throws Exception {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerScope("request", new RequestScope());
        beans.registerScope("session", new SessionScope());
        AnnotatedGenericBeanDefinition def = new AnnotatedGenericBeanDefinition(SelfHostedNodeController.class);
        def.setScope(scope(SelfHostedNodeController.class));
        def.setInstanceSupplier(() -> new SelfHostedNodeController(null, null, null, null));
        beans.registerBeanDefinition("node", def);
        RequestAttributes original = RequestContextHolder.getRequestAttributes();
        MockHttpSession session = new MockHttpSession();
        ServletRequestAttributes poll = request(session), foreground = request(session);
        try {
            // Interleave two live request lifetimes deterministically, without a timing race.
            RequestContextHolder.setRequestAttributes(poll);
            SelfHostedNodeController first = beans.getBean("node", SelfHostedNodeController.class);
            first.setLoginUserRoleCode("admin");
            first.setLoginUserId(71L);
            authorize(first);

            RequestContextHolder.setRequestAttributes(foreground);
            SelfHostedNodeController next = beans.getBean("node", SelfHostedNodeController.class);
            assertSame(poll.getRequest().getSession(), foreground.getRequest().getSession());
            assertNotSame(first, next);
            assertNull(next.getLoginUserRoleCode());
            assertNull(next.getLoginUserId());
            assertThrows(AuthorityException.class, () -> authorize(next));
            next.setLoginUserRoleCode("user");
            next.setLoginUserId(72L);
            assertThrows(AuthorityException.class, () -> authorize(next));

            RequestContextHolder.setRequestAttributes(poll);
            assertSame(first, beans.getBean("node"));
            assertEquals(Long.valueOf(71L), first.getLoginUserId());
            authorize(first);
        } finally {
            RequestContextHolder.setRequestAttributes(original);
            foreground.requestCompleted();
            poll.requestCompleted();
            beans.destroySingletons();
        }
    }
}
