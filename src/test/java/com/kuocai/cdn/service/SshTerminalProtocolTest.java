package com.kuocai.cdn.service;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.Session;
import com.kuocai.cdn.exception.BusinessException;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Deterministic protocol faults with real H2 transactions. No network or trusted evidence producer. */
class SshTerminalProtocolTest {
    private final SshOperationOwnershipTest fixture=new SshOperationOwnershipTest();
    private JdbcTemplate db;
    private SshHostKeyTrustService trust;
    private String operation,endpoint,pin;
    private final String revision=repeat("a",64),next=repeat("b",64),third=repeat("c",64);
    private Wire wire;
    private RemoteInstallLease lease;
    private NodeInstallSession job;
    private static String repeat(String text,int count){return String.join("",Collections.nCopies(count,text));}

    private static class QueueInput extends InputStream {
        final Queue<Integer> bytes=new ConcurrentLinkedQueue<>();
        void offer(String value){for(byte b:(value+"\n").getBytes(StandardCharsets.US_ASCII))bytes.add(b&255);}
        public int read(){Integer v=bytes.poll();return v==null?-1:v;}
        public int available(){return bytes.size();}
    }
    private static class Wire extends ByteArrayOutputStream {
        final QueueInput input=new QueueInput();
        final String nonce=UUID.randomUUID().toString().replace("-","");
        String identity,job,challenge,binding;
        String fault="";
        String outcome="INSTALLED";
        volatile boolean closed=false;
        final List<String> verbs=new ArrayList<>();
        Wire(){input.offer("READY "+nonce);}
        public void flush() throws IOException {
            String payload=toString("US-ASCII").trim();reset();
            String[] fields=payload.split(" ");
            String verb=fields[0];verbs.add(verb);
            if(verb.equals("GUARD")) {
                String[] parts=payload.split("\nPREPARE ",-1);
                if(parts.length!=2 || parts[1].split(" ",-1).length!=13)throw new IOException();
                try {binding=NodeInstallSession.hash(nonce+" "+parts[1]);}
                catch (BusinessException e) {throw new IOException();}
                identity=binding+" "+repeat("1",32)+" "+repeat("2",64)+" "+repeat("3",64)+" "+repeat("4",64);
                if (fault.equals("refused")) {input.offer("REFUSED "+binding);closed=true;return;}
                if (fault.equals("hold")) {input.offer("HOLD "+binding);closed=true;return;}
                if (fault.equals("long")) {input.offer(repeat("X",1700));return;}
                input.offer("PREPARED "+(fault.equals("wrongStage")?identity.substring(1):identity));
            } else if (verb.equals("CANCEL")) {
                input.offer("CANCELLED "+binding);closed=true;
            } else if(verb.equals("COMMIT") || verb.equals("RESTORE")) {
                if (!binding.equals(fields[1]))throw new IOException();
                if (fault.equals("flush"))throw new IOException();
                if (fault.equals("lost")) {closed=true;return;}
                boolean rollback=verb.equals("RESTORE");
                String id=rollback&&!fault.equals("reuse")?"7":"5";
                job=identity+" "+repeat(id,32)+" "+repeat(rollback?"8":"6",64)+" "+(rollback?"RESTORED":outcome);
                if (fault.equals("boot"))job=job.replace(" "+repeat("1",32)+" "," "+repeat("9",32)+" ");
                if (fault.equals("malformed"))job+=" extra";
                input.offer("JOB "+job);
            } else if(verb.equals("VERIFY")){
                challenge=fields[1];
                input.offer("FINAL "+job+" "+(fault.equals("challenge")?repeat("1",64):challenge)
                        +" "+(fault.equals("version")?"0":fields[2]));
            } else if(verb.equals("RELEASE")){
                if(!fields[1].equals(challenge))throw new IOException();
                if (!fault.equals("lostAck"))input.offer("RELEASED "+binding+" "+challenge);
                if (fault.equals("trailer"))input.offer("extra");
                closed=true;
            } else throw new IOException();
        }
    }

    @BeforeEach void start() throws Exception {
        fixture.prepare();db=fixture.db;trust=fixture.trust;
        for(String field:Arrays.asList("ssh_username VARCHAR(20) DEFAULT 'root'","last_heartbeat TIMESTAMP",
                "agent_version VARCHAR(20)","desired_config_version BIGINT DEFAULT 1","applied_config_version BIGINT DEFAULT 0"))
            db.execute("ALTER TABLE self_hosted_node ADD "+field);
        db.update("UPDATE self_hosted_node SET status='pending' WHERE id=1");
        db.update("UPDATE self_hosted_ssh_trust SET confirmed_key='ssh-rsa AQID',confirmed_host='node1.invalid',confirmed_port=22 WHERE node_id=1");
        endpoint=trust.operationStatus(1).getString("endpointRef");
        pin="SHA256:"+Base64.getEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(new byte[]{1,2,3}));
        attempt(null,null,next);
    }
    private void attempt(String prior,String previous,String credential) throws Exception {
        if(lease!=null)lease.close();
        operation=trust.beginInstallOperation(1,endpoint);
        wire=new Wire();
        Session session=mock(Session.class);
        ChannelExec exec=mock(ChannelExec.class);
        ChannelSftp sftp=mock(ChannelSftp.class);
        when(session.openChannel("exec")).thenReturn(exec);
        when(session.openChannel("sftp")).thenReturn(sftp);
        when(exec.getInputStream()).thenReturn(wire.input);
        when(exec.getOutputStream()).thenReturn(wire);
        when(exec.isClosed()).thenAnswer(i->wire.closed);
        when(exec.getExitStatus()).thenReturn(0);
        doAnswer(i->{wire.closed=true;return null;}).when(exec).disconnect();
        String fragment=new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(
                "src/main/resources/self-hosted/kuocai-install-lock.sh")), StandardCharsets.UTF_8);
        lease=RemoteInstallLease.openWithNonce(session,fragment,wire.nonce);
        for(String name:RemoteInstallLease.MANIFEST)lease.upload(name,name.getBytes(StandardCharsets.UTF_8));
        job=new NodeInstallSession(lease,1,41,"test-admin-session",operation,endpoint,pin,revision,prior,credential,previous);
    }
    @AfterEach void close(){if(lease!=null)lease.close();fixture.close();}
    private String credential(){return db.queryForObject("SELECT agent_token_hash FROM self_hosted_node WHERE id=1",String.class);}
    private void prepare() throws Exception {
        assertTrue(job.prepare());trust.claimPrepared(job,operation);
        assertEquals(job.next,credential());
        assertNull(db.queryForObject("SELECT last_heartbeat FROM self_hosted_node WHERE id=1",String.class));
    }
    private void report() {
        db.update("UPDATE self_hosted_node SET status='online',last_heartbeat=?,agent_version='1.7.0',"
                +"applied_config_version=desired_config_version WHERE id=1",new java.sql.Timestamp(System.currentTimeMillis()-1000));
    }
    private void executeJob() throws Exception {prepare();job.run(false);report();}
    private String evidence(){return db.queryForObject("SELECT evidence FROM self_hosted_ssh_recovery_audit ORDER BY id DESC LIMIT 1",String.class);}
    private void complete() throws Exception {
        String proof=trust.recordTerminal(job,operation);
        assertEquals("active",fixture.state());assertEquals(proof,evidence());
        job.release();
        assertEquals("active",fixture.state());
        trust.consumeTerminal(job,operation,proof);
        assertNull(fixture.state());assertTrue(evidence().contains("\"released\":true"));
        assertFalse(evidence().contains("test-admin-session"));
        assertFalse(evidence().contains(operation));
        assertFalse(evidence().contains(job.next));
        assertThrows(BusinessException.class,()->trust.consumeTerminal(job,operation,proof));
    }


    @Test void signedChannelTranscriptAndAuditAreConsumedOnce() throws Exception {
        executeJob();complete();
        assertEquals(Arrays.asList("GUARD","COMMIT","VERIFY","RELEASE"),wire.verbs);
        assertEquals(wire.binding,trust.lastInstallation(1,revision));
        assertEquals("idle",trust.operationSummary().get(1L));
        assertThrows(BusinessException.class,()->job.run(false));
        assertThrows(BusinessException.class,()->job.release());
        assertThrows(BusinessException.class,()->trust.lastInstallation(1,third));
    }
    @Test void secondProcessCannotClaimOrActDuringAcknowledgement() throws Exception {
        executeJob();
        String receipt=trust.recordTerminal(job,operation);
        SshHostKeyTrustService other=new SshHostKeyTrustService(db,new DataSourceTransactionManager(fixture.source),()->{});
        assertThrows(BusinessException.class,()->other.beginInstallOperation(1,endpoint));
        assertThrows(BusinessException.class,()->other.lastInstallation(1,revision));
        assertThrows(BusinessException.class,()->trust.consumeTerminal(job,operation,receipt));
        assertEquals("active",fixture.state());assertEquals(receipt,evidence());
        job.release();trust.consumeTerminal(job,operation,receipt);
        assertNull(fixture.state());
    }
    @Test void rejectsCrossedManifestAndSilentHoldBeforeChangingSecrets() throws Exception {
        for(String fault:Arrays.asList("wrongStage","long","hold")){
            wire.fault=fault;
            assertThrows(BusinessException.class,job::prepare);
            assertThrows(BusinessException.class,()->trust.claimPrepared(job,operation));
            assertNull(credential());assertEquals("active",fixture.state());
            trust.finishOperation(1,operation,true);
            attempt(null,null,next);
        }
    }
    @Test void refusedTargetOrExplicitCancelNeverClaims() throws Exception {
        wire.fault="refused";assertFalse(job.prepare());
        assertNull(credential());assertThrows(BusinessException.class,()->job.run(false));
        trust.finishOperation(1,operation,true);
        attempt(null,null,next);
        assertTrue(job.prepare());job.cancel();
        assertThrows(BusinessException.class,()->trust.claimPrepared(job,operation));
        assertEquals(Arrays.asList("GUARD","CANCEL"),wire.verbs);
        assertNull(credential());
    }
    @Test void lostCommitOrInvalidJobCanNeverBeReplayed() throws Exception {
        for(String fault:Arrays.asList("flush","lost","boot","malformed")){
            prepare();wire.fault=fault;
            assertThrows(BusinessException.class,()->job.run(false));
            assertThrows(BusinessException.class,()->job.run(false));
            assertEquals(Arrays.asList("GUARD","COMMIT"),wire.verbs);
            report();
            assertThrows(BusinessException.class,()->trust.recordTerminal(job,operation));
            assertEquals("active",fixture.state());
            // Each fault needs a fresh independent fixture.
            lease.close();fixture.close();start();
        }
    }
    @Test void heartbeatCannotSubstituteForFinalChallenge() throws Exception {
        for(String fault:Arrays.asList("version","challenge")){
            executeJob();wire.fault=fault;
            assertThrows(BusinessException.class,()->trust.recordTerminal(job,operation));
            assertEquals(Integer.valueOf(0),db.queryForObject("SELECT COUNT(*) FROM self_hosted_ssh_recovery_audit",Integer.class));
            trust.finishOperation(1,operation,false);
            assertEquals("orphaned",trust.operationSummary().get(1L));
            lease.close();fixture.close();start();
        }
    }
    @Test void missingOrExtraAckNeverMarksReleased() throws Exception {
        for(String fault:Arrays.asList("lostAck","trailer")){
            executeJob();String receipt=trust.recordTerminal(job,operation);wire.fault=fault;
            assertThrows(BusinessException.class,job::release);
            assertThrows(BusinessException.class,()->trust.consumeTerminal(job,operation,receipt));
            assertEquals("active",fixture.state());assertEquals(receipt,evidence());
            assertThrows(BusinessException.class,()->trust.lastInstallation(1,revision));
            lease.close();fixture.close();start();
        }
    }
    @Test void staleClockAndLateConsumptionLeaveLeaseOccupied() throws Exception {
        for(String key:Arrays.asList("checkedNanos","checkedWallMs")){
            executeJob();String receipt=trust.recordTerminal(job,operation);job.release();
            Field field=NodeInstallSession.class.getDeclaredField(key);field.setAccessible(true);
            if(key.equals("checkedNanos"))field.setLong(job,System.nanoTime()-TimeUnit.SECONDS.toNanos(24));
            else field.setLong(job,System.currentTimeMillis()+6000L);
            assertThrows(BusinessException.class,()->trust.consumeTerminal(job,operation,receipt));
            assertEquals("active",fixture.state());assertEquals(receipt,evidence());
            lease.close();fixture.close();start();
        }
    }
    @Test void changedRowOwnerConfigurationOrEvidenceRollsBackFinalConsumption() throws Exception {
        for(String sql:Arrays.asList(
                "UPDATE self_hosted_node SET agent_token_hash='replacement'",
                "UPDATE self_hosted_node SET desired_config_version=desired_config_version+1",
                "UPDATE self_hosted_node SET host='replaced.invalid'",
                "UPDATE self_hosted_ssh_trust SET endpoint_version=endpoint_version+1",
                "UPDATE self_hosted_ssh_trust SET operation_owner_runtime='new'",
                "UPDATE self_hosted_ssh_recovery_audit SET evidence='different'")){
            executeJob();String receipt=trust.recordTerminal(job,operation);job.release();
            assertEquals(1,db.update(sql));
            assertThrows(BusinessException.class,()->trust.consumeTerminal(job,operation,receipt));
            assertEquals("active",fixture.state());assertFalse(evidence().contains("\"released\":true"));
            lease.close();fixture.close();start();
        }
    }
    @Test void verifiedPreStartFailureDoesNotReportAHealthyNode() throws Exception {
        prepare();wire.outcome="UNCHANGED";
        assertEquals(NodeInstallSession.Outcome.UNCHANGED,job.run(false));
        complete();
        assertNull(credential());
        assertEquals("install_failed",db.queryForObject("SELECT status FROM self_hosted_node WHERE id=1",String.class));
        assertThrows(BusinessException.class,()->trust.lastInstallation(1,revision));
    }
    @Test void rollbackRequiresNewProofAndFreshHeartbeatEvenWithOldCredential() throws Exception {
        executeJob();complete();
        String original=wire.binding;
        attempt(next,original,third);
        prepare();
        assertEquals(NodeInstallSession.Outcome.INSTALLED,job.run(false));
        assertThrows(BusinessException.class,()->trust.rollbackCredential(job,operation));
        assertEquals(NodeInstallSession.Outcome.RESTORED,job.run(true));
        trust.rollbackCredential(job,operation);
        assertEquals(next,credential());
        assertThrows(BusinessException.class,()->trust.recordTerminal(job,operation));
        report();complete();
        String restored=trust.lastInstallation(1,revision);
        assertNotEquals(original,restored);
        assertNotEquals(NodeInstallSession.approvalGeneration(next,original),
                NodeInstallSession.approvalGeneration(next,restored));
        attempt(next,original,third);assertTrue(job.prepare());
        assertThrows(BusinessException.class,()->trust.claimPrepared(job,operation));
        assertEquals(next,credential());
    }
    @Test void sameInvocationCannotClaimRestoreOrReusePriorCredential() throws Exception {
        executeJob();complete();String original=wire.binding;
        attempt(next,original,third);prepare();job.run(false);wire.fault="reuse";
        assertThrows(BusinessException.class,()->job.run(true));
        assertThrows(BusinessException.class,()->trust.rollbackCredential(job,operation));
        assertEquals(third,credential());assertEquals("active",fixture.state());
    }
}
