package com.kuocai.cdn.service;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.exception.BusinessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Objects;

/** Review candidate: transaction completion and session cleanup are owned together. */
@Service
public class SshHostKeyConnectionService {
    private final SshHostKeyTrustService trust;
    private final SelfHostedCdnService nodes;
    private final TransactionTemplate tx;
    public SshHostKeyConnectionService(SshHostKeyTrustService trust,SelfHostedCdnService nodes,PlatformTransactionManager manager) {
        this.trust=trust; this.nodes=nodes; this.tx=new TransactionTemplate(manager); this.tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public static final class ConnectionFailure extends BusinessException {
        private final boolean cleaned;
        ConnectionFailure(boolean cleaned) { super("SSH 安全连接失败，请检查主机密钥或认证信息"); this.cleaned=cleaned; }
        boolean isCleaned() { return cleaned; }
    }
    private static final class ConnectAbort extends RuntimeException { ConnectAbort(Throwable cause) { super(cause); } }
    public Session connect(SelfHostedNode expected,String transientPassword,String operationToken) throws BusinessException {
        final Session[] owned={null};
        try {
            return tx.execute(status -> {
                try {
                    String pin=trust.trustedPinUnderLock(expected.getId(),expected.getHost(),expected.getSshPort(),operationToken);
                    SelfHostedNode fresh=nodes.getNode(expected.getId());
                    if (!Objects.equals(expected.getHost(),fresh.getHost()) || !Objects.equals(expected.getSshPort(),fresh.getSshPort()) ||
                        !Objects.equals(expected.getSshUsername(),fresh.getSshUsername()) || !Objects.equals(expected.getSshPasswordCipher(),fresh.getSshPasswordCipher()))
                        throw new BusinessException("节点认证信息已变化，请重试");
                    JSch j=new JSch(); Session session=j.getSession(fresh.getSshUsername(),fresh.getHost(),fresh.getSshPort()); owned[0]=session;
                    PinnedSshHostKey.configure(j,session,pin);
                    String password=transientPassword==null || transientPassword.isEmpty() ? nodes.decryptSshPassword(fresh) : transientPassword;
                    session.setPassword(password); session.setConfig("PreferredAuthentications","password,keyboard-interactive");
                    session.connect(15_000); return session;
                } catch(Exception e) { throw new ConnectAbort(e); }
            });
        } catch (Throwable failure) {
            boolean cleaned=RemoteInstallLease.disconnectSessionBounded(owned[0]);
            if (failure instanceof Error) throw (Error)failure;
            throw new ConnectionFailure(cleaned);
        }
    }
}
