package com.kuocai.cdn.service;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.SftpException;
import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.exception.BusinessException;
import com.jcraft.jsch.Session;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** ClassLoader resources and the real installer wiring; no SSH or Linux runtime claim. */
class SelfHostedNodeInstallResourceTest {
    private static final String EDGE = "self-hosted/kuocai-edge-agent.py";
    private static final String BODY = "self-hosted/kuocai-body-io-agent.py";

    @Test
    void actualClassLoaderEdgeResourceVersionMatchesInstaller() throws Exception {
        assertEquals(compiledVersion(),
                declaredVersion(resource(EDGE), "AGENT_VERSION"));
    }

    @Test
    void actualClassLoaderCompanionResourceVersionMatchesInstaller() throws Exception {
        assertEquals(compiledVersion(),
                declaredVersion(resource(BODY), "VERSION"));
    }

    @Test
    void realResourceLoaderPreservesBothClassLoaderResourcesExactly() throws Exception {
        SelfHostedNodeInstallService installer = new SelfHostedNodeInstallService(null, null, null);
        Method read = SelfHostedNodeInstallService.class.getDeclaredMethod("readResource", String.class);
        read.setAccessible(true);
        for (String path : Arrays.asList(EDGE,BODY,"self-hosted/kuocai-install-lock.sh","self-hosted/kuocai-install-guard.py")) {
            assertArrayEquals(resource(path), (byte[]) read.invoke(installer, path), path);
        }
    }

    @Test
    void sixUnmodifiedStagedFilesAreBoundBeforeCredentialChange() throws Exception {
        InstallHarness h=new InstallHarness(false,0,false);
        assertThrows(BusinessException.class,h::install);
        assertEquals(6,h.uploads.size());
        assertArrayEquals(resource(EDGE),h.uploads.get(0));
        assertArrayEquals(resource(BODY),h.uploads.get(1));
        assertArrayEquals(resource("self-hosted/kuocai-install-guard.py"),h.uploads.get(5));
        assertArrayEquals(RemoteInstallLease.installationScript(SelfHostedNodeInstallService.installCommand()),h.uploads.get(4));
        String stage="/run/kuocai-edge-install.lock/stage-"+h.nonce.get()+"/";
        for (int i=0;i<4;i++)assertEquals(stage+RemoteInstallLease.MANIFEST.get(i),h.stagedPaths.get(i));
        assertEquals(stage+"install.sh",h.stagedPaths.get(4));
        assertEquals(stage+"guard.py",h.stagedPaths.get(5));
        String script=new String(h.uploads.get(4),StandardCharsets.UTF_8);
        for(String name:RemoteInstallLease.MANIFEST.subList(0,4)) {
            assertFalse(script.contains("/tmp/"+name));
            assertTrue(script.contains("$KC_STAGE/"+name));
        }
        assertFalse(script.contains("setsebool"));
        String[] parts=h.commitBytes.toString("US-ASCII").split("\n");
        assertEquals(2,parts.length);
        assertEquals("GUARD "+SshInstallPlan.hash(h.uploads.get(5)),parts[0]);
        String[] fields=parts[1].split(" ");
        assertEquals(14,fields.length);
        assertEquals(fields[5],fields[7]);
        assertEquals("PREPARE",fields[0]);assertEquals("1",fields[1]);
        assertEquals(NodeInstallSession.hash("synthetic-operation"),fields[2]);
        assertEquals(h.endpoint,fields[3]);
        assertEquals(String.join("",Collections.nCopies(64,"0")),fields[5]);
        for(int i=0;i<6;i++)assertEquals(SshInstallPlan.hash(h.uploads.get(i)),fields[8+i]);
        com.alibaba.fastjson.JSONObject config=com.alibaba.fastjson.JSON.parseObject(h.uploads.get(2),com.alibaba.fastjson.JSONObject.class);
        assertEquals("https://synthetic.invalid",config.getString("controlPlane"));
        assertEquals(30,config.getIntValue("pollIntervalSeconds"));
        assertEquals(1,config.getLongValue("nodeId"));
        assertTrue(config.getString("token").matches("[A-Za-z0-9_-]{48}"));
        assertEquals(NodeInstallSession.hash(config.getString("token")),fields[6]);
        assertFalse(parts[1].contains(config.getString("token")));
        assertFalse(parts[1].contains("synthetic-operation"));
        assertTrue(new String(h.uploads.get(3),StandardCharsets.UTF_8).contains("ExecStart=/usr/bin/python3 /opt/kuocai-edge/agent.py"));
        verify(h.trust,never()).claimPrepared(any(),any());
        verify(h.cdn,never()).markInstallPending(any(),anyString(),anyString());
        h.assertClosed(6);
    }

    @Test
    void rejectedTargetLockDoesNotIssueTokenOrUpload() throws Exception {
        InstallHarness h=new InstallHarness(true,0,false);
        assertThrows(BusinessException.class,h::install);
        assertEquals(Arrays.asList("open","ready-rejected"),h.businessEvents());
        assertEquals(0,h.commitBytes.size());
        verify(h.trust,never()).claimPrepared(any(),any());
        h.assertClosed(0);
    }

    @Test
    void failedUploadAtEveryStageStopsBeforeClaim() throws Exception {
        for(int i=1;i<=6;i++) {
            InstallHarness h=new InstallHarness(false,i,false);
            assertThrows(BusinessException.class,h::install);
            assertEquals(i-1,h.uploads.size());
            assertEquals(0,h.commitBytes.size());
            verify(h.trust,never()).claimPrepared(any(),any());
            verify(h.trust,never()).recordTerminal(any(),any());
            h.assertClosed(i);
        }
    }

    @Test
    void lostPrepareIsUnknownEvenWhenChannelClosesSuccessfully() throws Exception {
        InstallHarness h=new InstallHarness(false,0,true);
        assertThrows(BusinessException.class,h::install);
        assertTrue(h.commitBytes.size()>0);
        assertFalse(h.commitBytes.toString("US-ASCII").contains("COMMIT"));
        verify(h.trust,never()).claimPrepared(any(),any());
        verify(h.trust,never()).consumeTerminal(any(),any(),any());
        h.assertClosed(6);
    }

    @Test
    void missingActorOrSessionStopsBeforeAnyBusinessCall() throws Exception {
        InstallHarness h=new InstallHarness(false,0,false);
        assertThrows(BusinessException.class,()->h.service.install(1L,"x",null,h.endpoint,null,"session"));
        assertThrows(BusinessException.class,()->h.service.install(1L,"x",null,h.endpoint,1L,""));
        verifyNoInteractions(h.trust,h.cdn,h.connection);
    }


    @Test
    void changedPlanStopsBeforeConnectionAndTokenCreation() throws Exception {
        InstallHarness h=new InstallHarness(false,0,false);
        String ref=h.service.describeInstall(1L,h.endpoint).getString("installRef");
        h.service.configureSite(h.site,"https://replacement.invalid");
        assertThrows(BusinessException.class,()->h.service.install(1L,ref,null,h.endpoint,1L,"synthetic-session"));
        verify(h.trust).finishOperation(1L,"synthetic-operation",true);
        verify(h.cdn,never()).issueAgentToken(anyLong(),anyString());
        assertTrue(h.businessEvents().isEmpty());
        org.mockito.Mockito.verifyNoInteractions(h.connection);
    }

    private static final class InstallHarness {
        final String endpoint=String.join("",Collections.nCopies(64,"a"));
        final InstallationStateService site = mock(InstallationStateService.class);
        final SelfHostedCdnService cdn = mock(SelfHostedCdnService.class);
        final SshHostKeyConnectionService connection = mock(SshHostKeyConnectionService.class);
        final SshHostKeyTrustService trust = mock(SshHostKeyTrustService.class);
        final Session session = mock(Session.class);
        final ChannelExec exec = mock(ChannelExec.class);
        final ChannelSftp sftp = mock(ChannelSftp.class);
        final SelfHostedNode node = SelfHostedNode.builder().id(1L).enabled(1).status("pending").sshUsername("root").build();
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final List<byte[]> uploads = Collections.synchronizedList(new ArrayList<>());
        final List<String> stagedPaths = Collections.synchronizedList(new ArrayList<>());
        final List<String> transportEvents = Collections.synchronizedList(new ArrayList<>());
        final ByteArrayOutputStream commitBytes = new ByteArrayOutputStream();
        final AtomicBoolean closed = new AtomicBoolean(false), sessionClosed = new AtomicBoolean(false);
        final AtomicReference<String> nonce = new AtomicReference<>();
        final SelfHostedNodeInstallService service = new SelfHostedNodeInstallService(cdn, connection, trust);

        InstallHarness(boolean rejectReady, int failUploadAt, boolean failCommit) throws Exception {
            when(cdn.getNode(1L)).thenReturn(node);
            com.jcraft.jsch.HostKey key=mock(com.jcraft.jsch.HostKey.class);
            when(key.getKey()).thenReturn("AQID");
            when(session.getHostKey()).thenReturn(key);
            when(site.getState()).thenReturn(com.kuocai.cdn.vo.InstallationStateVo.completed());
            service.configureSite(site,"https://synthetic.invalid");
            when(trust.beginInstallOperation(1L,endpoint)).thenReturn("synthetic-operation");
            when(connection.connect(node, null, "synthetic-operation")).thenReturn(session);
            when(session.openChannel("exec")).thenReturn(exec);
            when(session.openChannel("sftp")).thenReturn(sftp);
            doAnswer(i -> {String command = i.getArgument(0); Matcher m = Pattern.compile("READY ([0-9a-f]{32})").matcher(command);
                assertTrue(m.find(), "actual generated command must include READY nonce"); nonce.set(m.group(1)); events.add("open"); return null;}).when(exec).setCommand(anyString());
            when(exec.getInputStream()).thenAnswer(i -> new ByteArrayInputStream((rejectReady ? "REJECTED\n" : "READY " + nonce.get() + "\n").getBytes(StandardCharsets.US_ASCII)) {
                @Override public synchronized int read() {int b = super.read(); if (b == '\n') events.add(rejectReady ? "ready-rejected" : "ready"); return b;}
            });
            OutputStream out = new OutputStream() {
                @Override public void write(int b) {commitBytes.write(b);}
                @Override public void flush() throws IOException {events.add(failCommit ? "commit-attempt" : "commit"); if (failCommit) throw new IOException("synthetic"); closed.set(true);}
            };
            when(exec.getOutputStream()).thenReturn(out);
            when(exec.isClosed()).thenAnswer(i -> closed.get());
            when(exec.getExitStatus()).thenReturn(0);
            doAnswer(i -> {closed.set(true); return null;}).when(exec).disconnect();
            AtomicInteger count = new AtomicInteger();
            doAnswer(i -> {transportEvents.add("connect"); return null;}).when(sftp).connect(anyInt());
            doAnswer(i -> {String path = i.getArgument(1); stagedPaths.add(path); transportEvents.add("put:" + path); events.add("upload:" + path.substring(path.lastIndexOf('/') + 1));
                int nth = count.incrementAndGet(); if (nth == failUploadAt) throw new SftpException(4, "synthetic");
                uploads.add(bytes(i.getArgument(0))); return null;}).when(sftp).put(any(InputStream.class), anyString());
            doAnswer(i -> {transportEvents.add("chmod:" + i.getArgument(1) + ":" + i.getArgument(0)); return null;}).when(sftp).chmod(anyInt(), anyString());
            doAnswer(i -> {transportEvents.add("disconnect"); return null;}).when(sftp).disconnect();
            doAnswer(i -> {sessionClosed.set(true); return null;}).when(session).disconnect();
            when(session.isConnected()).thenAnswer(i -> !sessionClosed.get());
        }
        String install() throws BusinessException {return service.install(1L, service.describeInstall(1L,endpoint).getString("installRef"), null,endpoint,1L,"synthetic-session");}
        List<String> businessEvents() {synchronized (events) {return new ArrayList<>(events);}}
        void assertClosed(int uploadsAttempted) throws Exception {
            verify(sftp, times(uploadsAttempted)).disconnect();
            verify(sftp, times(uploadsAttempted)).connect(anyInt());
            verify(sftp, times(uploads.size())).chmod(eq(0600), anyString());
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < stagedPaths.size(); i++) {
                String path = stagedPaths.get(i);
                expected.add("connect"); expected.add("put:" + path);
                if (i < uploads.size()) expected.add("chmod:" + path + ":384");
                expected.add("disconnect");
            }
            assertEquals(expected, new ArrayList<>(transportEvents));
            verify(exec, atLeastOnce()).disconnect();
            verify(session).disconnect();
            verify(trust).finishOperation(1L, "synthetic-operation", false);
        }
    }

    @Test
    void installScriptInstallsAndChecksBothExactVersionsBeforeRestartAndCleanup() throws Exception {
        String command = SelfHostedNodeInstallService.installCommand();
        String current = compiledVersion();
        int edgeInstall = require(command, "install -m 700 /tmp/kuocai-edge-agent.py /opt/kuocai-edge/agent.py");
        int bodyInstall = require(command, "install -m 700 /tmp/kuocai-body-io-agent.py /opt/kuocai-edge/kuocai-body-io-agent.py");
        int bodyCli = require(command, "/usr/bin/python3 /opt/kuocai-edge/kuocai-body-io-agent.py --version");
        int bodyCheck = require(command, "[ \"$BODY_IO_AGENT_VERSION\" = \"" + current + "\" ] ||");
        int bodyFailure = require(command, "Body I/O companion version validation failed' >&2; exit 17;");
        int edgeCli = require(command, "/usr/bin/python3 /opt/kuocai-edge/agent.py --version");
        int edgeCheck = require(command, "if [ \"$INSTALLED_AGENT_VERSION\" != \"" + current + "\" ]; then");
        int edgeFailure = require(command, "exit 16;");
        int configInstall = require(command, "install -m 600 /tmp/kuocai-edge-agent.json");
        int unitInstall = require(command, "install -m 644 /tmp/kuocai-edge-agent.service");
        int restart = require(command, "systemctl restart kuocai-edge-agent");
        int active = require(command, "systemctl is-active --quiet kuocai-edge-agent");
        int cleanup = require(command, "rm -f /tmp/kuocai-edge-agent.py /tmp/kuocai-body-io-agent.py");
        List<Integer> sequence = Arrays.asList(edgeInstall, bodyInstall, bodyCli, bodyCheck, bodyFailure,
                edgeCli, edgeCheck, edgeFailure, configInstall, unitInstall, restart, active, cleanup);
        for (int i = 1; i < sequence.size(); i++) {
            assertTrue(sequence.get(i) > sequence.get(i - 1), "installer order: " + sequence);
        }
    }

    private static int require(String value, String part) {
        int offset = value.indexOf(part);
        assertTrue(offset >= 0, "installer must contain: " + part);
        return offset;
    }

    private static String compiledVersion() throws Exception {
        // Read the loaded class field, avoiding javac's static-final constant inlining in this test.
        Field version = SelfHostedNodeInstallService.class.getDeclaredField("CURRENT_AGENT_VERSION");
        version.setAccessible(true);
        return (String) version.get(null);
    }

    private static byte[] resource(String name) throws Exception {
        try (InputStream input = SelfHostedNodeInstallService.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull(input, "actual ClassLoader resource missing: " + name);
            return bytes(input);
        }
    }

    private static byte[] bytes(InputStream input) throws Exception {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) result.write(buffer, 0, count);
        return result.toByteArray();
    }

    private static String declaredVersion(byte[] content, String field) {
        Matcher match = Pattern.compile("(?m)^" + Pattern.quote(field) + "\\s*=\\s*['\"]([^'\"\\r\\n]+)['\"]\\s*$")
                .matcher(new String(content, StandardCharsets.UTF_8));
        assertTrue(match.find(), "actual resource must declare " + field);
        String version = match.group(1);
        assertFalse(match.find(), "resource must have one unambiguous " + field);
        return version;
    }
}
