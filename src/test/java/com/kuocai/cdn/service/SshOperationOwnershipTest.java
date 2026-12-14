package com.kuocai.cdn.service;

import com.kuocai.cdn.component.SshTrustSchemaReadiness;
import com.kuocai.cdn.exception.BusinessException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;

import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real transaction/row tests using a private synthetic database, without SSH. */
class SshOperationOwnershipTest {
    JdbcDataSource source;
    JdbcTemplate db;
    SshHostKeyTrustService trust;

    @BeforeEach void prepare() {
        source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE self_hosted_node(id BIGINT PRIMARY KEY,host VARCHAR(255),ssh_port INT,"+
                "status VARCHAR(32),last_error VARCHAR(1000),update_time TIMESTAMP,enabled INT,"+
                "agent_token_hash VARCHAR(255),cache_local_fallback INT)");
        new ResourceDatabasePopulator(new ClassPathResource("db/ssh-trust/V001__ssh_trust.sql")).execute(source);
        trust = new SshHostKeyTrustService(db, new DataSourceTransactionManager(source), () -> {});
        insert(1);
    }

    void insert(long id) {
        db.update("INSERT INTO self_hosted_node(id,host,ssh_port,status,enabled) VALUES(?, ?,22,'installing',1)",
                id, "node" + id + ".invalid");
        db.update("INSERT INTO self_hosted_ssh_trust(node_id) VALUES(?)", id);
    }

    @AfterEach void close() {
        // Let H2 close when JdbcTemplate releases its last connection. SHUTDOWN
        // closes it before Spring can read statement warnings in debug mode.
        db.execute("SET DB_CLOSE_DELAY 0");
    }

    String state() {
        return db.queryForObject("SELECT operation_state FROM self_hosted_ssh_trust WHERE node_id=1",String.class);
    }

    @Test void unapprovedSchemaCannotStartOperation() {
        SshHostKeyTrustService actual = new SshHostKeyTrustService(db, new DataSourceTransactionManager(source),
                new SshTrustSchemaReadiness(db));
        assertThrows(BusinessException.class, () -> actual.beginOperation(1));
        assertNull(state());
    }

    @Test void staleTokenCannotReleaseAnotherLease() throws Exception {
        String old = trust.beginOperation(1);
        trust.finishOperation(1, old, true);
        String current = trust.beginOperation(1);
        assertThrows(BusinessException.class, () -> trust.finishOperation(1,old,true));
        assertEquals("active", state());
        trust.finishOperation(1,current,true);
        assertNull(state());
    }

    @Test void replacementHostPortOrGenerationNeverClearsLease() throws Exception {
        int node=1;
        for (String mutation : Arrays.asList(
                "UPDATE self_hosted_node SET host='other.invalid' WHERE id=?",
                "UPDATE self_hosted_node SET ssh_port=23 WHERE id=?",
                "UPDATE self_hosted_ssh_trust SET endpoint_version=endpoint_version+1 WHERE node_id=?",
                "UPDATE self_hosted_ssh_trust SET operation_started_ms=NULL WHERE node_id=?",
                "UPDATE self_hosted_ssh_trust SET operation_key_fingerprint='changed' WHERE node_id=?")) {
            final int n = node++;
            if (n > 1) insert(n);
            String token = trust.beginOperation(n);
            db.update(mutation,n);
            assertThrows(BusinessException.class, () -> trust.finishOperation(n, token, true));
            assertEquals("orphaned", db.queryForObject(
                    "SELECT operation_state FROM self_hosted_ssh_trust WHERE node_id=?",String.class,n));
            assertThrows(BusinessException.class, () -> trust.beginOperation(n));
        }
    }

    @Test void changedConfirmedKeyCannotRelease() throws Exception {
        db.update("UPDATE self_hosted_ssh_trust SET confirmed_key='ssh-rsa AQID',confirmed_host='node1.invalid',confirmed_port=22 WHERE node_id=1");
        String token=trust.beginOperation(1);
        db.update("UPDATE self_hosted_ssh_trust SET confirmed_key='ssh-rsa AQIE' WHERE node_id=1");
        assertThrows(BusinessException.class, () -> trust.finishOperation(1,token,true));
        assertEquals("orphaned",state());
    }

    @Test void anotherOwnerCannotBeMutated() throws Exception {
        String token=trust.beginOperation(1);
        db.update("UPDATE self_hosted_ssh_trust SET operation_owner_instance='other-owner' WHERE node_id=1");
        assertThrows(BusinessException.class, () -> trust.finishOperation(1,token,true));
        assertEquals("active",state());
        assertThrows(BusinessException.class, () -> trust.markInstallFailedOwned(1,token,null));
    }

    @Test void failedInstallDoesNotOverwriteNewEndpoint() throws Exception {
        String token=trust.beginOperation(1);
        db.update("UPDATE self_hosted_ssh_trust SET endpoint_version=2 WHERE node_id=1");
        assertThrows(BusinessException.class, () -> trust.markInstallFailedOwned(1,token,"synthetic failure"));
        assertEquals("installing",db.queryForObject("SELECT status FROM self_hosted_node WHERE id=1",String.class));
    }

    @Test void unsafeFinishPersistsAcrossServiceInstances() throws Exception {
        String token=trust.beginOperation(1);
        trust.finishOperation(1,token,false);
        assertEquals("orphaned",state());
        SshHostKeyTrustService other=new SshHostKeyTrustService(db,new DataSourceTransactionManager(source),()->{});
        assertThrows(BusinessException.class, () -> other.beginOperation(1));
        assertThrows(BusinessException.class, () -> other.finishOperation(1,token,true));
        assertEquals("orphaned",state());
    }

    @Test void staleLeaseFieldsNeverCountAsIdle() {
        db.update("UPDATE self_hosted_ssh_trust SET operation_started_ms=42 WHERE node_id=1");
        assertThrows(BusinessException.class, () -> trust.beginOperation(1));
        assertEquals(42L,db.queryForObject("SELECT operation_started_ms FROM self_hosted_ssh_trust WHERE node_id=1",Long.class));
    }

    @Test void wrongDataSourceRejectedBeforeAnyMutation() {
        JdbcDataSource unrelated = new JdbcDataSource();
        unrelated.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        SshHostKeyTrustService other=new SshHostKeyTrustService(db,new DataSourceTransactionManager(unrelated),()->{});
        assertThrows(IllegalStateException.class, () -> other.beginOperation(1));
        assertNull(state());
    }

    @Test void concurrentAcquisitionExactlyOneOwner() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch ready = new CountDownLatch(6), go = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for(int i=0;i<6;i++) futures.add(pool.submit(()->{
                ready.countDown();
                assertTrue(go.await(5,TimeUnit.SECONDS));
                try { return trust.beginOperation(1); } catch(BusinessException conflict) { return null; }
            }));
            assertTrue(ready.await(5,TimeUnit.SECONDS));
            go.countDown();
            List<String> winners = new ArrayList<>();
            for(Future<String> future:futures) {
                String token = future.get(8,TimeUnit.SECONDS);
                if (token!=null) winners.add(token);
            }
            assertEquals(1,winners.size());
            trust.finishOperation(1,winners.get(0),true);
            assertNull(state());
        } finally {
            go.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));
        }
    }
}
