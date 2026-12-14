package com.kuocai.cdn.service;

import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.exception.BusinessException;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.lang.reflect.Field;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InstallCapacityTest {
    private final SshHostKeyTrustService trust=mock(SshHostKeyTrustService.class);
    private final SshHostKeyConnectionService connection=mock(SshHostKeyConnectionService.class);
    private final SelfHostedCdnService nodes=mock(SelfHostedCdnService.class);
    private final SelfHostedNodeInstallService installer=new SelfHostedNodeInstallService(nodes,connection,trust);

    @Test void excessRequestIsRefusedBeforeAnyStateOrSession() throws Exception {
        List<RemoteInstallLease.Admission> slots=new ArrayList<>();
        try {
            for(int i=0;i<8;i++) slots.add(RemoteInstallLease.admit());
            assertThrows(BusinessException.class,()->installer.install(1L,"https://control.invalid",null,"fixture-ref",11L,"qa-session"));
            assertThrows(BusinessException.class,()->installer.test(1L));
            verifyNoInteractions(trust,connection,nodes);
        } finally {
            for (RemoteInstallLease.Admission slot:slots) { slot.close(); slot.close(); }
        }
        try (RemoteInstallLease.Admission next=RemoteInstallLease.admit()) { assertNotNull(next); }
    }

    @Test void interruptedRequestDoesNotOpenConnection() {
        try {
            Thread.currentThread().interrupt();
            assertThrows(BusinessException.class,RemoteInstallLease::admit);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {Thread.interrupted();}
    }

    @Test void saturatedCleanupPoolBlocksNewConnections() throws Exception {
        Field field=RemoteInstallLease.class.getDeclaredField("CLEANUP_POOL");
        field.setAccessible(true);
        ThreadPoolExecutor pool=(ThreadPoolExecutor)field.get(null);
        CountDownLatch started=new CountDownLatch(2),finish=new CountDownLatch(1);
        Runnable blocker=()->{
            started.countDown();
            try {finish.await(5,TimeUnit.SECONDS);}
            catch(InterruptedException ignored){Thread.currentThread().interrupt();}
        };
        try {
            pool.execute(blocker);pool.execute(blocker);
            assertTrue(started.await(2,TimeUnit.SECONDS));
            assertThrows(BusinessException.class,()->installer.install(1L,"https://control.invalid",null,"fixture-ref",11L,"qa-session"));
            verifyNoInteractions(trust,connection,nodes);
        } finally {
            finish.countDown();
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(pool.getActiveCount()!=0 && end-System.nanoTime()>0) Thread.sleep(5);
        }
        assertEquals(0,pool.getActiveCount());
    }

    @Test void repeatedReinstallRefusalsReturnEveryPermit() throws Exception {
        when(trust.beginInstallOperation(1L,"fixture-ref")).thenReturn("local-operation");
        when(nodes.getNode(1L)).thenReturn(SelfHostedNode.builder().id(1L).enabled(1).sshUsername("root").agentTokenHash("existing").build());
        for (int i=0;i<20;i++)
            assertThrows(BusinessException.class,()->installer.install(1L,"https://control.invalid",null,"fixture-ref",11L,"qa-session"));
        verify(trust,times(20)).finishOperation(1L,"local-operation",true);
        verifyNoInteractions(connection);
    }

    @Test void disabledOrBusyNodeDoesNotRequestPasswordOrOpenConnection() throws Exception {
        when(trust.beginInstallOperation(1L,"fixture-ref")).thenReturn("local-operation");
        when(nodes.getNode(1L)).thenReturn(
                SelfHostedNode.builder().id(1L).enabled(0).sshUsername("root").build(),
                SelfHostedNode.builder().id(1L).enabled(1).status("installing").sshUsername("root").build());
        for (int i=0;i<2;i++) assertThrows(BusinessException.class,()->installer.install(1L,"https://control.invalid",null,"fixture-ref",11L,"qa-session"));
        verify(trust,times(2)).finishOperation(1L,"local-operation",true);
        verifyNoInteractions(connection);
    }
}
