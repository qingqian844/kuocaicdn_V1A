package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONObject;
import com.jcraft.jsch.Session;
import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.exception.BusinessException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Date;

@Service
public class SelfHostedNodeInstallService {
    static final String CURRENT_AGENT_VERSION = "1.7.0";
    private static final long INSTALL_VERIFICATION_TIMEOUT_MS = 90_000L;
    private static final long INSTALL_VERIFICATION_POLL_MS = 1_000L;

    private final SelfHostedCdnService selfHostedCdnService;
    private final SshHostKeyConnectionService sshConnectionService;
    private final SshHostKeyTrustService sshHostKeyTrustService;

    public SelfHostedNodeInstallService(SelfHostedCdnService selfHostedCdnService,
                                        SshHostKeyConnectionService sshConnectionService,
                                        SshHostKeyTrustService sshHostKeyTrustService) {
        this.selfHostedCdnService = selfHostedCdnService;
        this.sshConnectionService = sshConnectionService;
        this.sshHostKeyTrustService = sshHostKeyTrustService;
    }

    private InstallationStateService installation;
    private String configuredControlPlane;
    @org.springframework.beans.factory.annotation.Autowired
    void configureSite(InstallationStateService installation,
            @org.springframework.beans.factory.annotation.Value("${KUOCAI_EDGE_CONTROL_PLANE:}") String configuredControlPlane) {
        this.installation = installation;
        this.configuredControlPlane = configuredControlPlane;
    }

    private SshInstallPlan preparePlan() throws BusinessException {
        if (installation == null) throw new BusinessException("站点安装信息不可用");
        try {
            String control = SshInstallPlan.resolve(installation.getState(), configuredControlPlane);
            return new SshInstallPlan(control, readResource("self-hosted/kuocai-edge-agent.py"),
                    readResource("self-hosted/kuocai-body-io-agent.py"), readResource("self-hosted/kuocai-install-lock.sh"),
                    systemdUnit(), RemoteInstallLease.installationScript(installCommand()),
                    readResource("self-hosted/kuocai-install-guard.py"));
        } catch (BusinessException e) { throw e; }
        catch (Exception unavailable) { throw new BusinessException("站点或安装资源未就绪，请核对当前版本"); }
    }

    static String prior(SelfHostedNode node) {
        String hash=node.getAgentTokenHash();
        return hash==null || hash.isEmpty() ? null : hash;
    }

    public JSONObject describeInstall(long nodeId, String endpointRef) throws BusinessException {
        SshInstallPlan plan=preparePlan();
        String prior=prior(selfHostedCdnService.getNode(nodeId));
        String previous=prior==null ? null : sshHostKeyTrustService.lastInstallation(nodeId,plan.revision);
        return plan.describe(nodeId,endpointRef,NodeInstallSession.approvalGeneration(prior,previous));
    }

    public String install(Long nodeId, String installRef, String transientPassword, String endpointRef,
                          Long actor, String sessionId) throws BusinessException {
        if (nodeId==null || nodeId<=0 || actor==null || actor<=0 || sessionId==null || sessionId.isEmpty())
            throw new BusinessException("安装需要有效的管理员会话");
        try (RemoteInstallLease.Admission ignored = RemoteInstallLease.admit()) {
            return installWithinCapacity(nodeId,installRef,transientPassword,endpointRef,actor,sessionId);
        }
    }

    private String installWithinCapacity(long nodeId, String installRef, String transientPassword,
                                         String endpointRef, long actor, String sessionId) throws BusinessException {
        String operationToken=sshHostKeyTrustService.beginInstallOperation(nodeId,endpointRef);
        Session session=null;
        RemoteInstallLease targetLease=null;
        boolean safeToRelease=true;
        boolean consumed=false;
        Throwable primaryFailure=null;
        try {
            SelfHostedNode node=selfHostedCdnService.getNode(nodeId);
            String prior=prior(node);
            if (!Integer.valueOf(1).equals(node.getEnabled()) || "disabled".equals(node.getStatus()))
                throw new BusinessException("节点已停用，无法开始安装");
            if ("installing".equals(node.getStatus()))
                throw new BusinessException("节点已有安装任务，请先核查操作状态");
            if (!"root".equals(node.getSshUsername())) throw new BusinessException("一键安装需要专用节点的 root SSH 账号");
            if (prior!=null && installationPendingReason(node,new Date(System.currentTimeMillis()-120_000L))!=null)
                throw new BusinessException("同版本重装需要近期在线、版本一致且配置已生效的节点");
            SshInstallPlan plan=preparePlan();
            String previous=prior==null ? null : sshHostKeyTrustService.lastInstallation(nodeId,plan.revision);
            String generation=NodeInstallSession.approvalGeneration(prior,previous);
            plan.confirm(nodeId,endpointRef,generation,installRef);
            safeToRelease=false;
            try { session=sshConnectionService.connect(node,transientPassword,operationToken); }
            catch (SshHostKeyConnectionService.ConnectionFailure e) { safeToRelease=e.isCleaned(); throw e; }
            String pin=fingerprint(session.getHostKey().getKey());
            targetLease=RemoteInstallLease.openManaged(session,plan.lock);
            targetLease.requireHeld();
            String token=NodeInstallSession.credential();
            NodeInstallSession job=new NodeInstallSession(targetLease,nodeId,actor,sessionId,operationToken,
                    endpointRef,pin,plan.revision,prior,NodeInstallSession.hash(token),previous);
            targetLease.upload("kuocai-edge-agent.py",plan.edge());
            targetLease.upload("kuocai-body-io-agent.py",plan.body());
            targetLease.upload("kuocai-edge-agent.json",agentConfig(nodeId,token,plan.control));
            targetLease.upload("kuocai-edge-agent.service",plan.unit());
            targetLease.upload("install.sh",plan.script());
            targetLease.upload("guard.py",plan.guard());
            if (!job.prepare()) {
                safeToRelease=true;
                throw new BusinessException("节点预检未通过，未切换凭证。请核对系统、已有服务与上次安装记录");
            }
            // Detect a changed origin or package after the transfer, before any credential change.
            try {
                preparePlan().confirm(nodeId,endpointRef,generation,installRef);
                sshHostKeyTrustService.claimPrepared(job,operationToken);
            } catch (BusinessException rejected) {
                // A domain rejection rolled back. An ambiguous transaction/runtime error never cancels.
                job.cancel();
                safeToRelease=true;
                throw rejected;
            }
            Date started=heartbeatFloor();
            NodeInstallSession.Outcome outcome=job.run(false);
            if (outcome==NodeInstallSession.Outcome.INSTALLED) {
                selfHostedCdnService.markInstallPending(node,operationToken,token);
                if (!waitForInstallationVerified(nodeId,started,targetLease)) {
                    if (prior==null) throw new BusinessException("新版 Agent 心跳或配置验收超时，请保留安装现场");
                    outcome=job.run(true);
                }
            }
            if (outcome==NodeInstallSession.Outcome.RESTORED) {
                sshHostKeyTrustService.rollbackCredential(job,operationToken);
                if (!waitForInstallationVerified(nodeId,heartbeatFloor(),targetLease))
                    throw new BusinessException("原凭证已恢复，尚未确认原服务心跳，请保留现场");
            }
            String record=sshHostKeyTrustService.recordTerminal(job,operationToken);
            job.release();
            sshHostKeyTrustService.consumeTerminal(job,operationToken,record);
            consumed=true;
            if (outcome==NodeInstallSession.Outcome.RESTORED)
                throw new BusinessException("重装失败，原配置和凭证已恢复，原服务心跳已核验");
            if (outcome==NodeInstallSession.Outcome.UNCHANGED)
                throw new BusinessException("安装未执行，已确认目标未启用新服务");
            return prior==null ? "安装完成，Agent 版本、在线心跳和生效配置已核验"
                    : "同版本重装完成，新凭证、在线心跳和生效配置已核验";
        } catch (BusinessException e) {
            primaryFailure=e;
            throw e;
        } catch (Exception e) {
            BusinessException wrapped=new BusinessException("安装结果待核查，请查看节点操作状态，勿重复提交");
            primaryFailure=wrapped;
            throw wrapped;
        } catch (Error e) {
            primaryFailure=e;
            throw e;
        } finally {
            boolean targetClosed=false;
            boolean disconnected=false;
            Throwable cleanupFailure=null;
            try { targetClosed=targetLease==null || targetLease.closeBounded(); }
            catch (RuntimeException | Error e) { cleanupFailure=e; }
            try { disconnected=RemoteInstallLease.disconnectSessionBounded(session); }
            catch (RuntimeException | Error e) { cleanupFailure=appendFailure(cleanupFailure,e); }
            if (!consumed) {
                try { sshHostKeyTrustService.finishOperation(nodeId,operationToken,targetClosed && disconnected && safeToRelease); }
                catch (BusinessException | RuntimeException | Error e) { cleanupFailure=appendFailure(cleanupFailure,e); }
            }
            if ((!disconnected || !targetClosed) && cleanupFailure==null)
                cleanupFailure=new BusinessException("SSH 会话清理待核验，请先查看操作记录");
            if (cleanupFailure!=null) {
                if (primaryFailure!=null)appendFailure(primaryFailure,cleanupFailure);
                else if (cleanupFailure instanceof BusinessException)throw (BusinessException)cleanupFailure;
                else if (cleanupFailure instanceof RuntimeException)throw (RuntimeException)cleanupFailure;
                else throw (Error)cleanupFailure;
            }
        }
    }

    private static Throwable appendFailure(Throwable first,Throwable next) {
        if (first==null)return next;
        if (first!=next)first.addSuppressed(next);
        return first;
    }

    // MySQL DATETIME here has one-second precision. Claims also clear the previous heartbeat.
    private static Date heartbeatFloor() {
        return new Date(System.currentTimeMillis()/1000L*1000L);
    }

    private boolean waitForInstallationVerified(long id,Date started,RemoteInstallLease lease) throws BusinessException {
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(INSTALL_VERIFICATION_TIMEOUT_MS);
        while (deadline-System.nanoTime()>0) {
            lease.requireHeld();
            if (installationPendingReason(selfHostedCdnService.getNode(id),started)==null)return true;
            try { Thread.sleep(INSTALL_VERIFICATION_POLL_MS); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BusinessException("节点验收中断，安装结果待核查");
            }
        }
        return false;
    }


    static String installationPendingReason(SelfHostedNode node, Date startedAt) {
        if (node == null || node.getLastHeartbeat() == null
                || (startedAt != null && node.getLastHeartbeat().getTime() < startedAt.getTime())) {
            return "等待新版 Agent 首次心跳";
        }
        if (node.getLastHeartbeat().getTime() > System.currentTimeMillis()) return "节点心跳时间异常";
        String version = node.getAgentVersion();
        if (version == null || !version.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}"))
            return "节点版本格式无法核验";
        if (compareVersions(version, CURRENT_AGENT_VERSION) < 0) {
            return "节点仍在运行旧版 Agent "
                    + (node.getAgentVersion() == null ? "未知版本" : node.getAgentVersion());
        }
        if (!CURRENT_AGENT_VERSION.equals(version)) return "节点版本与本次安装包不一致";
        if (node.getLastError() != null && !node.getLastError().trim().isEmpty()) {
            return "节点报告异常，请核查运行状态";
        }
        if (!"online".equals(node.getStatus())) {
            return "等待节点上线";
        }
        if (node.getDesiredConfigVersion() == null || node.getAppliedConfigVersion() == null
                || node.getDesiredConfigVersion()<0 || !node.getDesiredConfigVersion().equals(node.getAppliedConfigVersion())) {
            return "等待端口转发配置下发完成";
        }
        return null;
    }

    private static int compareVersions(String left, String right) {
        String[] leftParts = left == null ? new String[0] : left.trim().split("\\.");
        String[] rightParts = right == null ? new String[0] : right.trim().split("\\.");
        int length = Math.max(leftParts.length, rightParts.length);
        for (int index = 0; index < length; index++) {
            int leftValue = versionPart(leftParts, index);
            int rightValue = versionPart(rightParts, index);
            if (leftValue != rightValue) {
                return Integer.compare(leftValue, rightValue);
            }
        }
        return 0;
    }

    private static int versionPart(String[] parts, int index) {
        if (index >= parts.length) {
            return 0;
        }
        String digits = parts[index].replaceFirst("[^0-9].*$", "");
        try {
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    public String test(Long nodeId) throws BusinessException {
        try (RemoteInstallLease.Admission ignored = RemoteInstallLease.admit()) {
            String operationToken=sshHostKeyTrustService.beginOperation(nodeId);
            Session session = null;
            boolean safeToRelease = true;
            String result;
            try {
                SelfHostedNode node = selfHostedCdnService.getNode(nodeId);
                safeToRelease = false;
                try { session = sshConnectionService.connect(node, null, operationToken); }
                catch (SshHostKeyConnectionService.ConnectionFailure e) { safeToRelease=e.isCleaned(); throw e; }
                result="SSH 连接成功，主机指纹：" + fingerprint(session.getHostKey().getKey());
                safeToRelease=true;
            } catch (Exception e) {
                throw new BusinessException("SSH 连接未能完成，请核查节点和主机身份");
            } finally {
                boolean disconnected = RemoteInstallLease.disconnectSessionBounded(session);
                sshHostKeyTrustService.finishOperation(nodeId,operationToken,disconnected && safeToRelease);
                if (!disconnected) throw new BusinessException("SSH 连接状态待核查，操作保持锁定");
            }
            return result;
        }
    }

    private byte[] readResource(String path) throws Exception {
        ClassLoader loader = SelfHostedNodeInstallService.class.getClassLoader();
        java.util.Enumeration<java.net.URL> found=loader.getResources(path);
        if (!found.hasMoreElements()) throw new IllegalStateException("missing resource");
        found.nextElement();
        if (found.hasMoreElements()) throw new IllegalStateException("ambiguous resource");
        ClassPathResource resource = new ClassPathResource(path, loader);
        try (InputStream stream = resource.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) >= 0) {
                if (output.size()+count > 524288) throw new IllegalStateException("resource limit");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private byte[] agentConfig(Long nodeId, String token, String controlPlaneUrl) {
        JSONObject json = new JSONObject(true);
        json.put("controlPlane", controlPlaneUrl);
        json.put("nodeId", nodeId);
        json.put("token", token);
        json.put("pollIntervalSeconds", 30);
        return json.toJSONString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] systemdUnit() {
        String unit = "[Unit]\n" +
                "Description=Kuocai Self-hosted CDN Edge Agent\n" +
                "After=network-online.target nginx.service\n" +
                "Wants=network-online.target\n\n" +
                "[Service]\n" +
                "Type=simple\n" +
                "ExecStart=/usr/bin/python3 /opt/kuocai-edge/agent.py\n" +
                "Restart=always\n" +
                "RestartSec=5\n" +
                "User=root\n" +
                "NoNewPrivileges=true\n" +
                "PrivateTmp=true\n\n" +
                "[Install]\n" +
                "WantedBy=multi-user.target\n";
        return unit.getBytes(StandardCharsets.UTF_8);
    }

    static String installCommand() {
        return "set -eu\n" +
                "export DEBIAN_FRONTEND=noninteractive\n" +
                "install_yum_packages() {\n" +
                "  if [ -r /etc/os-release ]; then . /etc/os-release; fi\n" +
                "  if [ \"${ID:-}\" = \"centos\" ] && [ \"${VERSION_ID%%.*}\" = \"7\" ]; then\n" +
                "    cat > /etc/yum.repos.d/kuocai-centos7-vault.repo <<'KUOCAI_REPO'\n" +
                "[kuocai-centos7-base]\n" +
                "name=Kuocai CentOS 7 Base Vault\n" +
                "baseurl=https://mirrors.aliyun.com/centos-vault/7.9.2009/os/$basearch/\n" +
                "enabled=1\n" +
                "gpgcheck=1\n" +
                "gpgkey=file:///etc/pki/rpm-gpg/RPM-GPG-KEY-CentOS-7\n" +
                "\n" +
                "[kuocai-centos7-updates]\n" +
                "name=Kuocai CentOS 7 Updates Vault\n" +
                "baseurl=https://mirrors.aliyun.com/centos-vault/7.9.2009/updates/$basearch/\n" +
                "enabled=1\n" +
                "gpgcheck=1\n" +
                "gpgkey=file:///etc/pki/rpm-gpg/RPM-GPG-KEY-CentOS-7\n" +
                "\n" +
                "[kuocai-centos7-extras]\n" +
                "name=Kuocai CentOS 7 Extras Vault\n" +
                "baseurl=https://mirrors.aliyun.com/centos-vault/7.9.2009/extras/$basearch/\n" +
                "enabled=1\n" +
                "gpgcheck=1\n" +
                "gpgkey=file:///etc/pki/rpm-gpg/RPM-GPG-KEY-CentOS-7\n" +
                "\n" +
                "[kuocai-centos7-epel]\n" +
                "name=Kuocai EPEL 7 Archive\n" +
                "baseurl=https://mirrors.aliyun.com/epel-archive/7/$basearch/\n" +
                "enabled=1\n" +
                "gpgcheck=1\n" +
                "gpgkey=https://mirrors.aliyun.com/epel/RPM-GPG-KEY-EPEL-7\n" +
                "KUOCAI_REPO\n" +
                "    yum clean metadata >/dev/null 2>&1 || true\n" +
                "    if command -v python3 >/dev/null 2>&1 && command -v nginx >/dev/null 2>&1 && command -v curl >/dev/null 2>&1 && rpm -q ca-certificates >/dev/null 2>&1; then return 0; fi\n" +
                "    yum -y --setopt=timeout=30 --setopt=retries=2 --setopt=skip_if_unavailable=True --disablerepo='*' --enablerepo='kuocai-centos7-*' install python3 nginx ca-certificates curl\n" +
                "  else\n" +
                "    if command -v python3 >/dev/null 2>&1 && command -v nginx >/dev/null 2>&1 && command -v curl >/dev/null 2>&1 && rpm -q ca-certificates >/dev/null 2>&1; then return 0; fi\n" +
                "    yum -y --setopt=timeout=30 --setopt=retries=2 --setopt=skip_if_unavailable=True install python3 nginx ca-certificates curl\n" +
                "  fi\n" +
                "}\n" +
                "install_yum_stream_module() {\n" +
                "  if [ -r /etc/os-release ]; then . /etc/os-release; fi\n" +
                "  if [ \"${ID:-}\" = \"centos\" ] && [ \"${VERSION_ID%%.*}\" = \"7\" ]; then\n" +
                "    yum -y --setopt=timeout=30 --setopt=retries=2 --setopt=skip_if_unavailable=True --disablerepo='*' --enablerepo='kuocai-centos7-*' install nginx-mod-stream || " +
                "yum -y --setopt=timeout=30 --setopt=retries=2 --setopt=skip_if_unavailable=True --disablerepo='*' --enablerepo='kuocai-centos7-*' install nginx-module-stream\n" +
                "  else\n" +
                "    yum -y --setopt=timeout=30 --setopt=retries=2 --setopt=skip_if_unavailable=True install nginx-mod-stream || " +
                "yum -y --setopt=timeout=30 --setopt=retries=2 --setopt=skip_if_unavailable=True install nginx-module-stream\n" +
                "  fi\n" +
                "}\n" +
                "activate_nginx_stream_module() {\n" +
                "  NGINX_ARGS=$(nginx -V 2>&1 || true)\n" +
                "  MODULES_PATH=$(printf '%s\\n' \"$NGINX_ARGS\" | sed -n 's/.*--modules-path=\\([^ ]*\\).*/\\1/p')\n" +
                "  STREAM_MODULE=''\n" +
                "  for CANDIDATE in \"${MODULES_PATH:-/usr/lib64/nginx/modules}/ngx_stream_module.so\" /usr/lib64/nginx/modules/ngx_stream_module.so /usr/lib/nginx/modules/ngx_stream_module.so /usr/share/nginx/modules/ngx_stream_module.so; do\n" +
                "    if [ -f \"$CANDIDATE\" ]; then STREAM_MODULE=$CANDIDATE; break; fi\n" +
                "  done\n" +
                "  if [ -n \"$STREAM_MODULE\" ]; then\n" +
                "    if ! nginx -T 2>&1 | grep -q 'ngx_stream_module\\.so'; then\n" +
                "      if ! grep -RqsE '^[[:space:]]*load_module[[:space:]].*ngx_stream_module\\.so;' /etc/nginx/nginx.conf /etc/nginx/modules-enabled /usr/share/nginx/modules 2>/dev/null; then\n" +
                "        STREAM_TMP=$(mktemp)\n" +
                "        printf 'load_module %s;\\n' \"$STREAM_MODULE\" > \"$STREAM_TMP\"\n" +
                "        cat /etc/nginx/nginx.conf >> \"$STREAM_TMP\"\n" +
                "        cat \"$STREAM_TMP\" > /etc/nginx/nginx.conf\n" +
                "        rm -f \"$STREAM_TMP\"\n" +
                "      fi\n" +
                "    fi\n" +
                "  elif ! printf '%s\\n' \"$NGINX_ARGS\" | grep -Eq -- '(^| )--with-stream( |$)'; then\n" +
                "    return 1\n" +
                "  fi\n" +
                "  if ! nginx -t >/tmp/kuocai-nginx-stream-test.log 2>&1; then cat /tmp/kuocai-nginx-stream-test.log >&2; return 1; fi\n" +
                "  STREAM_TEST=$(mktemp)\n" +
                "  if [ -n \"$STREAM_MODULE\" ]; then printf 'load_module %s;\\n' \"$STREAM_MODULE\" > \"$STREAM_TEST\"; else : > \"$STREAM_TEST\"; fi\n" +
                "  printf 'error_log stderr;\\npid /tmp/kuocai-nginx-stream-test.pid;\\nevents {}\\nstream {}\\n' >> \"$STREAM_TEST\"\n" +
                "  if ! nginx -t -c \"$STREAM_TEST\" >/tmp/kuocai-nginx-stream-directive-test.log 2>&1; then cat /tmp/kuocai-nginx-stream-directive-test.log >&2; rm -f \"$STREAM_TEST\"; return 1; fi\n" +
                "  rm -f \"$STREAM_TEST\" /tmp/kuocai-nginx-stream-test.pid\n" +
                "}\n" +
                "install_nginx_stream_module() {\n" +
                "  if activate_nginx_stream_module; then return 0; fi\n" +
                "  if command -v apt-get >/dev/null 2>&1; then (apt-get install -y --no-remove libnginx-mod-stream || apt-get install -y --no-remove nginx-full); " +
                "elif command -v dnf >/dev/null 2>&1; then dnf install -y nginx-mod-stream || dnf install -y nginx-module-stream; " +
                "elif command -v yum >/dev/null 2>&1; then install_yum_stream_module; " +
                "else return 1; fi\n" +
                "  activate_nginx_stream_module\n" +
                "}\n" +
                "if command -v apt-get >/dev/null 2>&1; then apt-get install -y --no-upgrade --no-remove python3 nginx ca-certificates curl; " +
                "elif command -v dnf >/dev/null 2>&1; then dnf install -y python3 nginx ca-certificates curl; " +
                "elif command -v yum >/dev/null 2>&1; then install_yum_packages; " +
                "else echo 'unsupported package manager' >&2; exit 12; fi\n" +
                "command -v python3 >/dev/null 2>&1 || { echo 'python3 installation failed' >&2; exit 13; }\n" +
                "command -v nginx >/dev/null 2>&1 || { echo 'nginx installation failed' >&2; exit 14; }\n" +
                "install_nginx_stream_module || { echo 'Nginx stream module installation or validation failed' >&2; exit 15; }\n" +
                "install -d -m 700 /etc/kuocai-edge /etc/kuocai-edge/releases /opt/kuocai-edge\n" +
                "install -d -m 755 /etc/nginx /etc/nginx/conf.d /var/cache/kuocai-cdn /var/log/nginx\n" +
                "if id www-data >/dev/null 2>&1; then chown www-data:www-data /var/cache/kuocai-cdn; elif id nginx >/dev/null 2>&1; then chown nginx:nginx /var/cache/kuocai-cdn; fi\n" +
                "install -m 700 /tmp/kuocai-edge-agent.py /opt/kuocai-edge/agent.py\n" +
                "install -m 700 /tmp/kuocai-body-io-agent.py /opt/kuocai-edge/kuocai-body-io-agent.py\n" +
                "BODY_IO_AGENT_VERSION=$(/usr/bin/python3 /opt/kuocai-edge/kuocai-body-io-agent.py --version 2>/dev/null || true)\n" +
                "[ \"$BODY_IO_AGENT_VERSION\" = \"" + CURRENT_AGENT_VERSION + "\" ] || { echo 'Body I/O companion version validation failed' >&2; exit 17; }\n" +
                "INSTALLED_AGENT_VERSION=$(/usr/bin/python3 /opt/kuocai-edge/agent.py --version 2>/dev/null || true)\n" +
                "if [ \"$INSTALLED_AGENT_VERSION\" != \"" + CURRENT_AGENT_VERSION + "\" ]; then " +
                "echo \"Agent version validation failed: expected " + CURRENT_AGENT_VERSION
                + ", got ${INSTALLED_AGENT_VERSION:-unknown}\" >&2; exit 16; fi\n" +
                "install -m 600 /tmp/kuocai-edge-agent.json /etc/kuocai-edge/agent.json\n" +
                "install -m 644 /tmp/kuocai-edge-agent.service /etc/systemd/system/kuocai-edge-agent.service\n" +
                "mkdir -p /etc/kuocai-edge/releases/0\n" +
                "ln -sfn /etc/kuocai-edge/releases/0 /etc/nginx/kuocai-edge\n" +
                "systemctl daemon-reload\n" +
                "systemctl enable --now nginx\n" +
                "systemctl enable kuocai-edge-agent\n" +
                "systemctl restart kuocai-edge-agent\n" +
                "systemctl is-active --quiet kuocai-edge-agent\n" +
                "rm -f /tmp/kuocai-edge-agent.py /tmp/kuocai-body-io-agent.py /tmp/kuocai-edge-agent.json /tmp/kuocai-edge-agent.service\n";
    }

    private String fingerprint(String base64Key) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(base64Key));
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
    }

}
