package com.kuocai.cdn.service;

import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UserInfo;
import com.kuocai.cdn.exception.BusinessException;
import java.security.MessageDigest;
import java.util.Base64;

/** Review candidate only: the application has no authenticated enrollment state yet. */
final class PinnedSshHostKey {
    private static final String ALIAS = "kuocai-pinned-host";
    private PinnedSshHostKey() { }

    static String trustedPinForNode() throws BusinessException {
        // Legacy sshHostKey is an unauthenticated TOFU observation, not evidence of approval.
        // Fail closed until a separately authenticated, endpoint-bound enrollment exists.
        throw new BusinessException("SSH 主机密钥尚未独立确认，已拒绝连接");
    }

    static void configure(JSch jsch, Session session, String trustedPin) throws Exception {
        if (trustedPin == null) throw new IllegalArgumentException("missing trusted host key");
        String[] parts = trustedPin.split(" ", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty())
            throw new IllegalArgumentException("invalid trusted host key");
        byte[] bytes = Base64.getDecoder().decode(parts[1]);
        HostKey pin = new HostKey(ALIAS, bytes);
        if (!parts[0].equals(pin.getType()) || !parts[1].equals(pin.getKey()))
            throw new IllegalArgumentException("host key type or encoding mismatch");
        session.setHostKeyAlias(ALIAS);
        session.setHostKeyRepository(new PinRepository(bytes));
        session.setConfig("StrictHostKeyChecking", "yes");
    }

    private static final class PinRepository implements HostKeyRepository {
        private final byte[] trusted;
        PinRepository(byte[] trusted) { this.trusted = trusted.clone(); }
        public int check(String host, byte[] key) {
            return ALIAS.equals(host) && key != null && MessageDigest.isEqual(trusted, key)
                    ? OK : CHANGED;
        }
        public void add(HostKey key, UserInfo ui) { throw new UnsupportedOperationException(); }
        public void remove(String host, String type) { throw new UnsupportedOperationException(); }
        public void remove(String host, String type, byte[] key) { throw new UnsupportedOperationException(); }
        public String getKnownHostsRepositoryID() { return "endpoint-bound-key"; }
        public HostKey[] getHostKey() { return new HostKey[0]; }
        public HostKey[] getHostKey(String host, String type) { return new HostKey[0]; }
    }
}
