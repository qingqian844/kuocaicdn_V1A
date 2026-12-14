package com.kuocai.cdn.component;

import com.kuocai.cdn.KuocaiCdnBootApplication;
import com.kuocai.cdn.common.lagback.RabbitAppender;
import com.kuocai.cdn.common.rabbitmq.RabbitFastStart;
import com.kuocai.cdn.controller.base.BaseController;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import java.io.IOException;
import java.util.Date;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeLifecycleTest {
    static class Cookies extends BaseController {
        String[] roundTrip(boolean https, String scheme, boolean remember) {
            MockHttpServletRequest req=new MockHttpServletRequest();
            req.setSecure(https);
            if (scheme!=null) req.addHeader("X-Forwarded-Proto",scheme);
            // Capture the exact calls. Spring mock responses reorder attributes and add an Expires value.
            HttpServletResponse out=mock(HttpServletResponse.class);
            response=out;
            addAuthCookie("qa-session-only",remember,req);
            deleteAuthCookie(req);
            ArgumentCaptor<String> headers=ArgumentCaptor.forClass(String.class);
            verify(out,times(2)).addHeader(eq("Set-Cookie"),headers.capture());
            return headers.getAllValues().toArray(new String[0]);
        }
    }

    private static void verifyCookies(boolean https, String forwarded, boolean keep, boolean secure) {
        String[] headers=new Cookies().roundTrip(https,forwarded,keep);
        String flags="; Path=/; HttpOnly; SameSite=Strict";
        String transport=secure?"; Secure":"";
        assertArrayEquals(new String[]{
            "kuocai_cdn_token=qa-session-only"+flags+(keep ? "; Max-Age=604800":"")+transport,
            "kuocai_cdn_token=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"+transport
        },headers);
    }
    @Test void proxyHttpsForSession() { verifyCookies(false,"https",false,true); }
    @Test void proxyHttpsForRememberedLogin() { verifyCookies(false,"HTTPS",true,true); }
    @Test void localWizardOverHttp() { verifyCookies(false,null,false,false); }
    @Test void directTlsCannotBeDowngradedByProxy() { verifyCookies(true,"http",true,true); }

    @Test void disabledAppenderHasNoBrokerAndClosesTwice() {
        assertNull(System.getenv("RABBITMQ_LOG_ENABLED"));
        assertNull(RabbitFastStart.getConnectionFactory());
        RabbitAppender a=new RabbitAppender();
        a.start();
        a.start();
        assertTrue(a.isStarted());
        a.stop();
        a.stop();
        assertFalse(a.isStarted());
    }

    @Test void connectionClosesEvenIfChannelCloseFails() throws Exception {
        RabbitAppender a=new RabbitAppender();
        Connection c=mock(Connection.class);
        Channel channel=mock(Channel.class);
        when(channel.isOpen()).thenReturn(true);
        doThrow(new IOException("fixture")).when(channel).close();
        ReflectionTestUtils.setField(a,"channel",channel);
        ReflectionTestUtils.setField(a,"connection",c);
        a.stop();
        a.stop();
        verify(channel,times(1)).close();
        verify(c,times(1)).close(3000);
        assertNull(ReflectionTestUtils.getField(a,"channel"));
        assertNull(ReflectionTestUtils.getField(a,"connection"));
    }

    @Test void delayedWorkAndPeriodicWorkDoNotSurviveShutdown() throws Exception {
        KuocaiCdnBootApplication app=new KuocaiCdnBootApplication();
        ReflectionTestUtils.setField(app,"schedulingPoolSize",1);
        ThreadPoolTaskScheduler pool=(ThreadPoolTaskScheduler)app.taskScheduler();
        pool.setAwaitTerminationSeconds(1);
        pool.initialize();
        java.util.concurrent.ScheduledThreadPoolExecutor executor=pool.getScheduledThreadPoolExecutor();
        try {
            assertTrue(executor.getRemoveOnCancelPolicy());
            assertFalse(executor.getExecuteExistingDelayedTasksAfterShutdownPolicy());
            assertFalse(executor.getContinueExistingPeriodicTasksAfterShutdownPolicy());
            Date later=new Date(System.currentTimeMillis()+3600000L);
            ScheduledFuture<?> once=pool.schedule(()->fail("unexpected delayed work"),later);
            ScheduledFuture<?> periodic=pool.scheduleAtFixedRate(()->fail("unexpected periodic work"),later,60000);
            assertEquals(2,executor.getQueue().size());
            pool.destroy();
            assertTrue(executor.awaitTermination(2,TimeUnit.SECONDS));
            assertTrue(once.isCancelled());
            assertTrue(periodic.isCancelled());
            assertTrue(executor.getQueue().isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }
}
