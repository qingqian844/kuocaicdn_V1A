package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * One install on one live, pinned SSH channel. Never accepts an HTTP-supplied proof.
 * The peer is the trusted OS of the dedicated node. A hostile root on that machine is
 * outside this model. Connection loss never proves that a workload has exited.
 */
final class NodeInstallSession {
    private enum Phase { NEW, PREPARED, RUNNING, DONE, VERIFIED, RELEASED, CLOSED }
    enum Outcome { INSTALLED, RESTORED, UNCHANGED }
    private static final String ZERO = String.join("", java.util.Collections.nCopies(64,"0"));
    private static final SecureRandom RANDOM = new SecureRandom();
    private final RemoteInstallLease lease;
    final long id, actor;
    final String sessionHash, operationHash, endpoint, hostKey, revision, prior, next, previous;
    private String identity, binding, invocation, group, challenge;
    private String[] prepared;
    private long checkedWallMs, checkedNanos, version;
    private Outcome outcome;
    private Phase phase=Phase.NEW;

    static String credential() {
        byte[] b = new byte[36];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
    static String hash(String value) throws BusinessException {
        return SshInstallPlan.hash(value.getBytes(StandardCharsets.UTF_8));
    }
    private static void check(boolean valid) throws BusinessException {
        if (!valid) throw new BusinessException("安装回执与本次操作不匹配，请保留现场核查");
    }
    private static boolean hex(String s,int length) {
        return s!=null && s.length()==length && s.matches("[0-9a-f]+") && !s.matches("0+");
    }
    NodeInstallSession(RemoteInstallLease lease, long id, long actor, String sessionId, String operation,
            String endpoint, String hostKey, String revision, String prior, String next, String previous) throws BusinessException {
        check(lease!=null && id>0 && actor>0 && sessionId!=null && !sessionId.isEmpty() &&
                operation!=null && !operation.isEmpty() && hex(endpoint,64) && hex(revision,64) &&
                hostKey!=null && hostKey.matches("SHA256:[a-zA-Z0-9+/]{43}") &&
                (prior==null || hex(prior,64)) && hex(next,64) && !next.equals(prior));
        check(prior==null ? previous==null : hex(previous,64));
        this.previous=previous;
        this.lease=lease;
        this.id=id;
        this.actor=actor;
        this.sessionHash=hash(sessionId);
        this.operationHash=hash(operation);
        this.endpoint=endpoint;
        this.hostKey=hostKey;
        this.revision=revision;
        this.prior=prior;
        this.next=next;
    }
    static String approvalGeneration(String prior,String previous) throws BusinessException {
        check(prior==null ? previous==null : hex(prior,64) && hex(previous,64));
        return prior==null ? null : hash(prior+"\n"+previous);
    }
    boolean prepare() throws BusinessException {
        check(phase==Phase.NEW);
        phase=Phase.CLOSED;
        String manifest=lease.manifest();
        String fields=String.join(" ",Long.toString(id),operationHash,endpoint,revision,
                prior==null ? ZERO : prior,next,previous==null ? ZERO : previous,manifest);
        binding=hash(lease.stageNonce()+" "+fields);
        String response=lease.exchange("GUARD "+manifest.substring(manifest.lastIndexOf(' ')+1)
                +"\nPREPARE "+fields+"\n",40,true,false);
        if (response.equals("REFUSED "+binding))return false; // Transport also checked clean exit.
        prepared=response.split(" ",-1);
        check(prepared.length==6 && prepared[0].equals("PREPARED") && prepared[1].equals(binding)
                && hex(prepared[2],32) && hex(prepared[3],64) && hex(prepared[4],64) && hex(prepared[5],64));
        identity=response.substring("PREPARED ".length());
        lease.requireHeld();
        phase=Phase.PREPARED;
        return true;
    }
    void requirePrepared() throws BusinessException {
        check(phase==Phase.PREPARED);
        lease.requireHeld();
    }
    void cancel() throws BusinessException {
        requirePrepared();
        phase=Phase.CLOSED;
        check(("CANCELLED "+binding).equals(lease.exchange("CANCEL "+binding+"\n",8,false,true)));
    }
    Outcome run(boolean restore) throws BusinessException {
        if (restore) check(phase==Phase.DONE && outcome==Outcome.INSTALLED && prior!=null);
        else requirePrepared();
        phase=Phase.RUNNING;
        String result=restore ? lease.exchange("RESTORE "+binding+" 0\n",180,false,false)
                : lease.exchange("COMMIT "+binding+"\n",870,true,false);
        String[] fields=result.split(" ",-1);
        check(result.startsWith("JOB "+identity+" ") && fields.length==9 &&
                hex(fields[6],32) && !fields[6].equals(invocation) &&
                hex(fields[7],64) && !fields[7].equals(group));
        check(fields[8].equals("INSTALLED") || fields[8].equals("RESTORED") || fields[8].equals("UNCHANGED"));
        outcome=Outcome.valueOf(fields[8]);
        check((!restore || outcome==Outcome.RESTORED) &&
                (outcome!=Outcome.RESTORED || prior!=null) && (outcome!=Outcome.UNCHANGED || prior==null));
        invocation=fields[6];
        group=fields[7];
        lease.requireHeld();
        phase=Phase.DONE;
        return outcome;
    }
    Outcome outcome() { return outcome; }
    void requireRestored() throws BusinessException {
        check(phase==Phase.DONE && outcome==Outcome.RESTORED && prior!=null);
        lease.requireHeld();
    }
    // Called with both DB rows locked. No time from a remote clock is trusted.
    void verify(long appliedVersion) throws BusinessException {
        check(phase==Phase.DONE && (outcome==Outcome.UNCHANGED ? appliedVersion==0 : appliedVersion>0));
        phase=Phase.CLOSED;
        version=appliedVersion;
        challenge=hash(credential());
        checkedWallMs=System.currentTimeMillis();
        checkedNanos=System.nanoTime();
        String response=lease.exchange("VERIFY "+challenge+" "+version+"\n",12,false,false);
        check(response.equals("FINAL "+identity+" "+invocation+" "+group+" "+outcome+" "+challenge+" "+version));
        phase=Phase.VERIFIED;
        requireFresh(false);
    }
    void requireFresh(boolean released) throws BusinessException {
        check(phase==(released ? Phase.RELEASED : Phase.VERIFIED));
        if (!released)lease.requireHeld();
        long wall=System.currentTimeMillis()-checkedWallMs;
        long elapsed=System.nanoTime()-checkedNanos;
        check(wall>=0 && wall<20000 && elapsed>=0 && elapsed<TimeUnit.SECONDS.toNanos(20)
                && Math.abs(wall-TimeUnit.NANOSECONDS.toMillis(elapsed))<=1500);
    }
    void release() throws BusinessException {
        requireFresh(false);
        phase=Phase.CLOSED;
        String ack=lease.exchange("RELEASE "+challenge+"\n",6,false,true);
        check(ack.equals("RELEASED "+binding+" "+challenge));
        phase=Phase.RELEASED;
        requireFresh(true);
    }
    long checkedVersion(){return version;}
    String evidence(boolean released) throws BusinessException {
        requireFresh(released);
        JSONObject obj=new JSONObject(true);
        obj.put("protocol",2);
        if(previous!=null)obj.put("previous",previous);
        obj.put("reinstall",prior!=null);
        obj.put("outcome",outcome.name());
        obj.put("revision",revision);
        obj.put("binding",binding);
        obj.put("boot",prepared[2]);
        obj.put("machine",prepared[3]);
        obj.put("peer",prepared[4]);
        obj.put("fence",prepared[5]);
        obj.put("invocation",invocation);
        obj.put("group",group);
        obj.put("challengeHash",hash(challenge));
        obj.put("version",version);
        obj.put("checkedMs",checkedWallMs);
        obj.put("released",released);
        String text=obj.toJSONString();
        check(text.length()<=1000);
        return text;
    }
}
