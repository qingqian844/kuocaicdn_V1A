package com.kuocai.cdn.component;

import org.junit.jupiter.api.Test;

/** Synthetic policy and JDBC adapter coverage; not a live MySQL test. */
public class SshTrustCombinedPolicyJUnitTest {
    @Test void endpointUniqueIndexContract() throws Exception { SshTrustEndpointUniqueIndexTest.main(new String[0]); }
    @Test void explicitMigrationIdentityAndLock() throws Exception { SshTrustMigrationLockTest.main(new String[0]); }
}