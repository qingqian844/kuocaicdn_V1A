package com.kuocai.cdn.service;

import com.kuocai.cdn.exception.BusinessException;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Local V001 DDL, actual JDBC transactions. A channel return never establishes installation success. */
class SshInstallStateTest {
    private final SshOperationOwnershipTest fixture = new SshOperationOwnershipTest();
    private JdbcTemplate db;
    private SshHostKeyTrustService trust;
    private String ticket;
    private static final String HASH = String.join("",Collections.nCopies(64,"1"));
    private static final String OTHER = String.join("",Collections.nCopies(64,"2"));

    @BeforeEach void setup() throws Exception {
        fixture.prepare();
        db=fixture.db;
        trust=fixture.trust;
        db.update("UPDATE self_hosted_node SET status='pending',cache_local_fallback=1,last_error='prior' WHERE id=1");
        db.update("UPDATE self_hosted_ssh_trust SET confirmed_key='ssh-rsa AQID',confirmed_host='node1.invalid',confirmed_port=22 WHERE node_id=1");
        ticket=trust.beginOperation(1);
    }
    @AfterEach void close() {fixture.close();}
    String current(String field) {
        return db.queryForObject("SELECT "+field+" FROM self_hosted_node WHERE id=1", String.class);
    }

    @Test void initialClaimAndPendingStayOwnedUntilVerified() throws Exception {
        trust.claimInstallOwned(1,ticket,HASH);
        assertEquals(HASH,current("agent_token_hash"));
        assertEquals("installing",current("status"));
        assertNull(current("last_error"));
        assertTrue(trust.markInstallPendingOwned(1,ticket,HASH));
        assertEquals("pending",current("status"));
        assertEquals("0",current("cache_local_fallback"));
        assertEquals("active",fixture.state());
        trust.finishOperation(1,ticket,false);
        assertEquals("orphaned",fixture.state());
        assertThrows(BusinessException.class,()->trust.beginOperation(1));
        assertEquals(HASH,current("agent_token_hash"));
    }

    @Test void reconnectCannotOverwriteAnyExistingCredential() {
        for(String existing : Arrays.asList(OTHER," ","legacy")) {
            db.update("UPDATE self_hosted_node SET agent_token_hash=? WHERE id=1",existing);
            assertThrows(BusinessException.class,()->trust.claimInstallOwned(1,ticket,HASH));
            assertEquals(existing,current("agent_token_hash"));
            assertEquals("pending",current("status"));
            assertEquals("prior",current("last_error"));
        }
    }

    @Test void staleOwnerAndInvalidInputDoNotChangeNode() {
        assertThrows(BusinessException.class,()->trust.claimInstallOwned(1,"stale",HASH));
        assertThrows(BusinessException.class,()->trust.claimInstallOwned(1,ticket,"x"));
        assertThrows(BusinessException.class,()->trust.markInstallPendingOwned(1,ticket,null));
        assertEquals("pending",current("status"));
        assertNull(current("agent_token_hash"));
    }

    @Test void changedGenerationStopsTheCredentialWrite() {
        db.update("UPDATE self_hosted_ssh_trust SET endpoint_version=2 WHERE node_id=1");
        assertThrows(BusinessException.class,()->trust.claimInstallOwned(1,ticket,HASH));
        assertNull(current("agent_token_hash"));
    }

    @Test void unconfirmedNodeCannotIssueCredential() throws Exception {
        fixture.insert(2);
        db.update("UPDATE self_hosted_node SET status='pending' WHERE id=2");
        String token=trust.beginOperation(2);
        assertThrows(BusinessException.class,()->trust.claimInstallOwned(2,token,HASH));
        assertNull(db.queryForObject("SELECT agent_token_hash FROM self_hosted_node WHERE id=2", String.class));
    }

    @Test void disabledAndInProgressNeverEnterNewInstallation() {
        db.update("UPDATE self_hosted_node SET enabled=0 WHERE id=1");
        assertThrows(BusinessException.class,()->trust.claimInstallOwned(1,ticket,HASH));
        db.update("UPDATE self_hosted_node SET enabled=1,status='installing' WHERE id=1");
        assertThrows(BusinessException.class,()->trust.claimInstallOwned(1,ticket,HASH));
        assertNull(current("agent_token_hash"));
    }

    @Test void newerHeartbeatIsNeverOverwrittenByLateCallbacks() throws Exception {
        trust.claimInstallOwned(1,ticket,HASH);
        db.update("UPDATE self_hosted_node SET status='online',last_error='newer callback' WHERE id=1");
        assertFalse(trust.markInstallPendingOwned(1,ticket,HASH));
        assertFalse(trust.markInstallFailedOwned(1,ticket,"earlier failure"));
        assertEquals("online",current("status"));
        assertEquals("newer callback",current("last_error"));
        assertEquals("1",current("cache_local_fallback"));
    }

    @Test void changedCredentialCannotAdvanceToPending() throws Exception {
        trust.claimInstallOwned(1,ticket,HASH);
        db.update("UPDATE self_hosted_node SET agent_token_hash=? WHERE id=1",OTHER);
        assertThrows(BusinessException.class,()->trust.markInstallPendingOwned(1,ticket,HASH));
        assertEquals(OTHER,current("agent_token_hash"));
        assertEquals("installing",current("status"));
    }

    @Test void failureBeforeSubmitUpdatesOnceAndProtectsCredential() throws Exception {
        trust.claimInstallOwned(1,ticket,HASH);
        assertTrue(trust.markInstallFailedOwned(1,ticket,"staging failed"));
        assertFalse(trust.markInstallFailedOwned(1,ticket,"late duplicate"));
        assertEquals("install_failed",current("status"));
        assertEquals("staging failed",current("last_error"));
        assertEquals(HASH,current("agent_token_hash"));
        assertThrows(BusinessException.class,()->trust.claimInstallOwned(1,ticket,OTHER));
    }

    @Test void independentTransactionAndRollbackBehaveAsRecorded() throws Exception {
        new TransactionTemplate(new DataSourceTransactionManager(fixture.source)).execute(outer -> {
            try { trust.claimInstallOwned(1,ticket,HASH); }
            catch(BusinessException error) { throw new IllegalStateException(error); }
            outer.setRollbackOnly();
            return null;
        });
        assertEquals("installing",current("status"));
        assertEquals(HASH,current("agent_token_hash"));
        db.execute("ALTER TABLE self_hosted_node ADD CONSTRAINT reject_pending CHECK(status<>'pending')");
        assertThrows(org.springframework.dao.DataAccessException.class,()->trust.markInstallPendingOwned(1,ticket,HASH));
        assertEquals("installing",current("status"));
        assertEquals("1",current("cache_local_fallback"));
        assertEquals("active",fixture.state());
    }

    @Test void operationStatusDistinguishesIdleActiveAndUnknown() throws Exception {
        assertEquals("active",trust.operationStatus(1).getString("state"));
        assertFalse(trust.operationStatus(1).toJSONString().contains(ticket));
        trust.finishOperation(1,ticket,true);
        assertEquals("idle",trust.operationStatus(1).getString("state"));
        String next=trust.beginOperation(1);
        trust.finishOperation(1,next,false);
        assertEquals("orphaned",trust.operationStatus(1).getString("state"));
    }

    @Test void consoleReferenceBoundToRevisionAndHost() throws Exception {
        trust.finishOperation(1,ticket,true);
        String reference=trust.operationStatus(1).getString("endpointRef");
        assertNotNull(reference);
        assertTrue(reference.matches("[a-f0-9]{64}"));
        assertFalse(trust.operationStatus(1).toJSONString().contains("ssh-rsa"));
        assertThrows(BusinessException.class,()->trust.beginInstallOperation(1,null));
        assertThrows(BusinessException.class,()->trust.beginInstallOperation(1,""));
        db.update("UPDATE self_hosted_ssh_trust SET endpoint_version=endpoint_version+1 WHERE node_id=1");
        assertThrows(BusinessException.class,()->trust.beginInstallOperation(1,reference));
        assertEquals("idle",trust.operationStatus(1).getString("state"));
        String fresh=trust.operationStatus(1).getString("endpointRef");
        assertNotEquals(reference,fresh);
        String next=trust.beginInstallOperation(1,fresh);
        assertThrows(BusinessException.class,()->trust.beginInstallOperation(1,fresh));
        trust.finishOperation(1,next,true);
        db.update("UPDATE self_hosted_ssh_trust SET confirmed_key='ssh-rsa AQIE' WHERE node_id=1");
        assertThrows(BusinessException.class,()->trust.beginInstallOperation(1,fresh));
        assertEquals("idle",trust.operationStatus(1).getString("state"));
    }

    @Test void missingPinDoesNotGiveConsoleAnInstallationReference() throws Exception {
        fixture.insert(2);
        assertNull(trust.operationStatus(2).getString("endpointRef"));
        assertThrows(BusinessException.class,()->trust.beginInstallOperation(2,HASH));
    }
}
