package com.kuocai.cdn.service;

import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.exception.BusinessException;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.Session;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SelfHostedNodeInstallServiceTest {

    @Test
    void installCommandUsesArchivedRepositoriesForCentos7() {
        String command = SelfHostedNodeInstallService.installCommand();

        assertTrue(command.contains("${ID:-}\" = \"centos"));
        assertTrue(command.contains("${VERSION_ID%%.*}\" = \"7"));
        assertTrue(command.contains("mirrors.aliyun.com/centos-vault/7.9.2009"));
        assertTrue(command.contains("mirrors.aliyun.com/epel-archive/7/$basearch"));
        assertTrue(command.contains("--disablerepo='*' --enablerepo='kuocai-centos7-*'"));
        assertTrue(command.contains("rpm -q ca-certificates"));
        assertTrue(command.contains("--setopt=timeout=30"));
    }

    private static String installLockResource() throws Exception {
        try (InputStream input = SelfHostedNodeInstallService.class.getClassLoader()
                .getResourceAsStream("self-hosted/kuocai-install-lock.sh")) {
            assertNotNull(input, "the target lock resource must be packaged");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) != -1;) out.write(buffer, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void targetLeaseAcquiresPackagedLockBeforeReadyAndVerifiedCoordinator() throws Exception {
        String fragment = installLockResource();
        String nonce = "0123456789abcdef0123456789abcdef";
        String script = RemoteInstallLease.bootstrap(fragment, nonce);
        int acquireFunction = script.indexOf("kc_lock_acquire() {");
        int releaseFunction = script.indexOf("kc_lock_release() {");
        assertTrue(acquireFunction >= 0 && releaseFunction > acquireFunction);
        String acquire = script.substring(acquireFunction, releaseFunction);
        assertTrue(acquire.contains("if ! mkdir -- \"$KC_LOCK_DIR\" 2>/dev/null; then\n    return 23"));
        assertFalse(acquire.contains("rm "), "a busy lock must not be deleted and reclaimed");
        int trap = script.indexOf("trap kc_cleanup EXIT");
        int lock = script.indexOf("kc_lock_acquire '/run/kuocai-edge-install.lock' || exit $?");
        int ready = script.indexOf("READY " + nonce);
        int commit = script.indexOf("read -r -t 120 op verify extra");
        int install = script.indexOf("exec /usr/bin/python3 -I -B");
        assertTrue(script.contains(fragment), "the packaged fragment must be used verbatim");
        assertTrue(trap >= 0 && lock > trap && ready > lock && commit > ready && install > commit);
    }

    @Test
    void targetLeaseRejectsClosedLockBeforeAnyUploadOrCommit() throws Exception {
        Session session = mock(Session.class);
        ChannelExec exec = mock(ChannelExec.class);
        ByteArrayOutputStream control = new ByteArrayOutputStream();
        when(session.openChannel("exec")).thenReturn(exec);
        when(exec.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(exec.getOutputStream()).thenReturn(control);
        when(exec.isClosed()).thenReturn(true);
        assertThrows(BusinessException.class, () -> RemoteInstallLease.openWithNonce(
                session, installLockResource(),
                "0123456789abcdef0123456789abcdef"));
        verify(session, never()).openChannel("sftp");
        verify(exec).disconnect();
        assertEquals(0, control.size(), "no COMMIT may be written without READY");
    }

    @Test
    void installCommandVerifiesRuntimeBeforeCreatingNginxLink() {
        String command = SelfHostedNodeInstallService.installCommand();

        int nginxCheck = command.indexOf("command -v nginx");
        int nginxDirectory = command.indexOf("/etc/nginx /etc/nginx/conf.d");
        int nginxLink = command.indexOf("ln -sfn /etc/kuocai-edge/releases/0 /etc/nginx/kuocai-edge");

        assertTrue(nginxCheck >= 0);
        assertTrue(nginxDirectory > nginxCheck);
        assertTrue(nginxLink > nginxDirectory);
    }

    @Test
    void reinstallRestartsRunningAgentAndVerifiesItIsActive() {
        String command = SelfHostedNodeInstallService.installCommand();

        int installAgent = command.indexOf("install -m 700 /tmp/kuocai-edge-agent.py");
        int verifyAgentVersion = command.indexOf("/opt/kuocai-edge/agent.py --version");
        int restartAgent = command.indexOf("systemctl restart kuocai-edge-agent");
        int verifyAgent = command.indexOf("systemctl is-active --quiet kuocai-edge-agent");

        assertTrue(verifyAgentVersion > installAgent);
        assertTrue(command.contains("expected " + SelfHostedNodeInstallService.CURRENT_AGENT_VERSION));
        assertTrue(command.contains("exit 16"));
        assertTrue(restartAgent > installAgent);
        assertTrue(verifyAgent > restartAgent);
    }

    @Test
    void installationSuccessRequiresFreshCurrentAgentHeartbeatAndAppliedConfig() {
        Date startedAt = new Date(1_000L);
        SelfHostedNode ready = SelfHostedNode.builder().id(1L).status("online")
                .agentVersion(SelfHostedNodeInstallService.CURRENT_AGENT_VERSION)
                .lastHeartbeat(new Date(2_000L)).desiredConfigVersion(9L)
                .appliedConfigVersion(9L).build();

        assertNull(SelfHostedNodeInstallService.installationPendingReason(ready, startedAt));

        ready.setAgentVersion("1.5.11");
        assertEquals("节点仍在运行旧版 Agent 1.5.11",
                SelfHostedNodeInstallService.installationPendingReason(ready, startedAt));

        ready.setAgentVersion(SelfHostedNodeInstallService.CURRENT_AGENT_VERSION);
        ready.setAppliedConfigVersion(8L);
        assertEquals("等待端口转发配置下发完成",
                SelfHostedNodeInstallService.installationPendingReason(ready, startedAt));
    }

    @Test
    void installRequiresStreamModuleBeforeReportingSuccess() {
        String command = SelfHostedNodeInstallService.installCommand();

        int streamValidation = command.lastIndexOf("install_nginx_stream_module");
        int installAgent = command.indexOf("install -m 700 /tmp/kuocai-edge-agent.py");

        assertTrue(command.contains("libnginx-mod-stream"));
        assertTrue(command.contains("nginx-mod-stream"));
        assertTrue(command.contains("nginx-module-stream"));
        assertTrue(command.contains("nginx -t"));
        assertTrue(command.contains("stream {}"));
        assertTrue(command.contains("nginx -t -c"));
        assertTrue(command.contains("exit 15"));
        assertFalse(command.contains("install nginx-mod-stream || true"));
        assertTrue(streamValidation >= 0);
        assertTrue(installAgent > streamValidation);
    }
}
