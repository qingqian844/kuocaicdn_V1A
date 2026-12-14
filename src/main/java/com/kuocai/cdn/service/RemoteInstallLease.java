package com.kuocai.cdn.service;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.Session;
import com.kuocai.cdn.exception.BusinessException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Bounded local I/O. Cancellation, disconnect or a transport exit do not establish remote completion. */
final class RemoteInstallLease implements AutoCloseable {
    private static final String LOCK="/run/kuocai-edge-install.lock";
    private final Session session; private final ChannelExec exec; private final InputStream stdout; private final OutputStream stdin;
    private final String nonce,stage; private final Map<String,String> digests=new LinkedHashMap<>();
    private long stagingDeadline;
    static final List<String> MANIFEST = Collections.unmodifiableList(Arrays.asList(
        "kuocai-edge-agent.py", "kuocai-body-io-agent.py", "kuocai-edge-agent.json",
        "kuocai-edge-agent.service", "install.sh", "guard.py"));
    private final AtomicBoolean poisoned=new AtomicBoolean(false);
    private final AtomicBoolean inFlight=new AtomicBoolean(false);
    private RemoteInstallLease(Session s,ChannelExec e,InputStream out,OutputStream in,String n){session=s;exec=e;stdout=out;stdin=in;nonce=n;stage=LOCK+"/stage-"+n;}
    static RemoteInstallLease openManaged(Session session,String fragment)throws Exception {
        byte[] b=new byte[16];new SecureRandom().nextBytes(b);StringBuilder n=new StringBuilder();for(byte x:b)n.append(String.format(Locale.ROOT,"%02x",x&255));
        return openWithNonce(session,fragment,n.toString());
    }
    static RemoteInstallLease openWithNonce(Session session,String fragment,String nonce)throws Exception {
        return openWithBudget(session,fragment,nonce,TimeUnit.SECONDS.toNanos(120));
    }
    static RemoteInstallLease openWithBudget(Session session,String fragment,String nonce,long budgetNanos)throws Exception {
        return openWithBudgets(session,fragment,nonce,budgetNanos,TimeUnit.SECONDS.toNanos(40));
    }
    private static RemoteInstallLease openWithBudgets(Session session,String fragment,String nonce,long budgetNanos,long openNanos)throws Exception {
        if(budgetNanos<=0 || openNanos<=0 || nonce==null||!nonce.matches("[0-9a-f]{32}"))throw new BusinessException("远程安装锁参数无效");
        AtomicBoolean cancelled=new AtomicBoolean(false);AtomicReference<ChannelExec> channelRef=new AtomicReference<>();
        FutureTask<RemoteInstallLease> task=new FutureTask<>(()->{
            ChannelExec channel=null;
            try {
                if(cancelled.get())throw new IllegalStateException();
                channel=(ChannelExec)session.openChannel("exec");channelRef.set(channel);
                if(cancelled.get())throw new IllegalStateException();
                String script = bootstrap(fragment,nonce);
                channel.setCommand("/bin/bash -c "+quote(script));
                InputStream stdout=channel.getInputStream();OutputStream stdin=channel.getOutputStream();
                channel.setErrStream(new CappedOutput());channel.connect(15000);
                RemoteInstallLease lease=new RemoteInstallLease(session,channel,stdout,stdin,nonce);
                lease.awaitReady();if(cancelled.get())throw new IllegalStateException();
                lease.stagingDeadline=System.nanoTime()+budgetNanos;return lease;
            } catch(Exception e){if(channel!=null)channel.disconnect();throw e;}
        });
        long openDeadline=System.nanoTime()+openNanos;
        try {return submitAndAwait(task,openDeadline,cancelled,null,()->{ChannelExec c=channelRef.get();if(c!=null)c.disconnect();});}
        catch(BusinessException e){cancelled.set(true);throw e;}
    }
    void requireHeld() throws BusinessException {
        if(poisoned.get())throw new BusinessException("目标安装状态待核验");
        try {if(exec.isClosed()){poisoned.set(true);throw new BusinessException("目标安装锁已中断，需受控核验");}}
        catch(RuntimeException e){poisoned.set(true);throw e;}
    }
    private long remaining() throws BusinessException {
        long n=stagingDeadline-System.nanoTime();
        if(n<=0)throw new BusinessException("远程安装暂存超时，状态待核验");
        return n;
    }
    private static long until(long deadline) throws BusinessException {
        long n=deadline-System.nanoTime();if(n<=0)throw new BusinessException("远程安装超时，状态待核验");return n;
    }
    // SynchronousQueue has no waiting backlog. A stuck task keeps its actual worker occupied,
    // including after FutureTask.cancel; cleanup has separate bounded workers.
    private static final ThreadPoolExecutor IO_POOL=pool(8,"kuocai-ssh-io");
    private static final ThreadPoolExecutor CLEANUP_POOL=pool(2,"kuocai-ssh-cleanup");
    // Admit before opening a connection. A saturated cleanup pool must never
    // cause additional connections or fall back to blocking the request thread.
    private static final Semaphore SESSIONS = new Semaphore(IO_POOL.getMaximumPoolSize());
    static final class Admission implements AutoCloseable {
        private final AtomicBoolean held=new AtomicBoolean(true);
        private Admission() {}
        public void close() { if (held.compareAndSet(true,false)) SESSIONS.release(); }
    }
    static Admission admit() throws BusinessException {
        if (Thread.currentThread().isInterrupted()
                || IO_POOL.getActiveCount()>=IO_POOL.getMaximumPoolSize()
                || CLEANUP_POOL.getActiveCount()>=CLEANUP_POOL.getMaximumPoolSize()
                || !SESSIONS.tryAcquire())
            throw new BusinessException("节点操作资源繁忙，请稍后核查节点状态");
        return new Admission();
    }
    private static ThreadPoolExecutor pool(int capacity,String name) {
        return new ThreadPoolExecutor(capacity,capacity,0L,TimeUnit.MILLISECONDS,new SynchronousQueue<Runnable>(),
            r->{Thread t=new Thread(r,name);t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    }
    private static void submitIo(FutureTask<?> task)throws BusinessException {
        try {IO_POOL.execute(task);}catch(RejectedExecutionException e){throw new BusinessException("远程安装资源繁忙，状态待核验");}
    }
    private static void abandon(FutureTask<?> task,AtomicBoolean cancelled,AtomicBoolean ownerPoisoned,Runnable cleanup) {
        if(cancelled!=null)cancelled.set(true);
        if(ownerPoisoned!=null)ownerPoisoned.set(true);
        try {CLEANUP_POOL.execute(()->{try{task.cancel(true);}catch(Throwable ignored){}try{cleanup.run();}catch(Throwable ignored){}});}
        catch(RejectedExecutionException ignored) { /* Unknown: no caller-thread cancellation or close. */ }
    }
    private static <T> T submitAndAwait(FutureTask<T> task,long deadline,AtomicBoolean cancelled,AtomicBoolean ownerPoisoned,Runnable cleanup)throws BusinessException {
        if(deadline-System.nanoTime()<=0)throw new BusinessException("远程安装超时，状态待核验");
        submitIo(task);
        return awaitBounded(task,deadline-System.nanoTime(),cancelled,ownerPoisoned,cleanup);
    }
    private static <T> T awaitBounded(FutureTask<T> task,long nanos,AtomicBoolean cancelled,AtomicBoolean ownerPoisoned,Runnable cleanup)throws BusinessException {
        try {if(nanos<=0)throw new TimeoutException();return task.get(nanos,TimeUnit.NANOSECONDS);}
        catch(InterruptedException e){Thread.currentThread().interrupt();abandon(task,cancelled,ownerPoisoned,cleanup);throw new BusinessException("远程安装暂存中断，状态待核验");}
        catch(TimeoutException e){abandon(task,cancelled,ownerPoisoned,cleanup);throw new BusinessException("远程安装暂存超时，状态待核验");}
        catch(ExecutionException | CancellationException e){throw new BusinessException("远程安装暂存失败，状态待核验");}
    }
    private void beginOperation()throws BusinessException {
        if(!inFlight.compareAndSet(false,true)){poisoned.set(true);throw new BusinessException("目标安装操作冲突，状态待核验");}
    }
    void upload(String name,byte[] data)throws Exception {
        beginOperation();
        try {
            requireHeld();
            if(digests.size()>=MANIFEST.size() || !MANIFEST.get(digests.size()).equals(name) || data==null || data.length==0 || data.length>524288)throw new BusinessException("远程安装文件无效");
            remaining();AtomicBoolean cancelled=new AtomicBoolean(false);AtomicReference<ChannelSftp> channel=new AtomicReference<>();
            FutureTask<Void> task=new FutureTask<>(()->{
                ChannelSftp c=null;
                try {
                    if(cancelled.get()||poisoned.get())return null;
                    c=(ChannelSftp)session.openChannel("sftp");channel.set(c);
                    if(cancelled.get()||poisoned.get())return null;
                    c.connect(15000);if(cancelled.get()||poisoned.get())return null;
                    String path=stage+"/"+name;c.put(new ByteArrayInputStream(data),path);
                    if(cancelled.get()||poisoned.get())return null;
                    c.chmod(0600,path);return null;
                } finally {if(c!=null)c.disconnect();}
            });
            submitAndAwait(task,stagingDeadline,cancelled,poisoned,()->{ChannelSftp c=channel.get();if(c!=null)c.disconnect();});
            if(cancelled.get()||poisoned.get())throw new BusinessException("目标安装状态待核验");
            remaining();
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(data);StringBuilder h=new StringBuilder();for(byte x:hash)h.append(String.format(Locale.ROOT,"%02x",x&255));digests.put(name,h.toString());
        } catch(Exception e){poisoned.set(true);throw e;}
        finally {inFlight.set(false);}
    }
    // Runs only on an I/O worker; cancellation/expiry cannot retract an already-started write.
    private void writeWithin(byte[] commit,AtomicBoolean cancelled,long deadline)throws Exception {
        if(cancelled.get()||poisoned.get())return;
        until(deadline);stdin.write(commit);
        if(cancelled.get()||poisoned.get())return;
        until(deadline);stdin.flush();
    }
    private void awaitReady()throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);StringBuilder line=new StringBuilder();
        while(true){
            while(stdout.available()>0){until(deadline);int b=stdout.read();until(deadline);if(b<0)break;if(b=='\n'){if(!line.toString().equals("READY "+nonce))throw new BusinessException("远程安装锁握手无效");return;}if(line.length()>=128||b<32||b>126)throw new BusinessException("远程安装锁握手无效");line.append((char)b);}
            if(exec.isClosed())throw new BusinessException("目标安装锁不可用");
            if(System.nanoTime()-deadline>=0)throw new BusinessException("目标安装锁握手超时");
            Thread.sleep(25);
        }
    }
    private static boolean cleanupWithin(Callable<Boolean> action,long nanos) {
        if(nanos<=0)return false;
        long deadline=System.nanoTime()+nanos;
        FutureTask<Boolean> task=new FutureTask<>(action);
        try {CLEANUP_POOL.execute(task);long left=deadline-System.nanoTime();
            return left>0 && Boolean.TRUE.equals(task.get(left,TimeUnit.NANOSECONDS));}
        catch(InterruptedException e){Thread.currentThread().interrupt();return false;}
        catch(RejectedExecutionException | ExecutionException | CancellationException | TimeoutException e){return false;}
    }
    boolean closeBounded() {return closeWithin(TimeUnit.SECONDS.toNanos(3));}
    private boolean closeWithin(long nanos) {
        poisoned.set(true);
        return cleanupWithin(()->{exec.disconnect();return exec.isClosed();},nanos);
    }
    static boolean disconnectSessionBounded(Session session) {return disconnectSessionWithin(session,TimeUnit.SECONDS.toNanos(3));}
    private static boolean disconnectSessionWithin(Session session,long nanos) {
        if(session==null)return true;
        return cleanupWithin(()->{session.disconnect();return !session.isConnected();},nanos);
    }
    @Override public void close(){closeBounded();}
    private static String quote(String s){return "'"+s.replace("'","'\\''")+"'";}
    private static final class CappedOutput extends OutputStream {
        private int count;
        public void write(int b){if(count<8192)count++;}
        public void write(byte[] b,int off,int len){
            if(b==null)throw new NullPointerException();
            if(off<0||len<0||off>b.length-len)throw new IndexOutOfBoundsException();
            if(count<8192)count+=Math.min(8192-count,len);
        }
    }
    private static StringBuilder staging(String fragment,String nonce,List<String> names) throws BusinessException {
        if(fragment==null || !fragment.contains("kc_lock_acquire()") || !fragment.contains("kc_lock_release()")
                || nonce==null || !nonce.matches("[a-f0-9]{32}")) throw new BusinessException("远程安装锁参数无效");
        StringBuilder s=new StringBuilder("set -eu\nexport DEBIAN_FRONTEND=noninteractive\numask 077\n").append(fragment).append('\n');
        s.append("KC_STAGE=''\nKC_STAGE_ID=''\n")
         .append("kc_owner_ok() { [ \"$KC_LOCK_OWNED\" -eq 1 ] && [ -d \"$KC_LOCK_DIR\" ] && [ ! -L \"$KC_LOCK_DIR\" ] && [ \"$(stat -c '%d:%i' -- \"$KC_LOCK_DIR\" 2>/dev/null)\" = \"$KC_LOCK_ID\" ] && [ -f \"$KC_LOCK_DIR/owner\" ] && [ ! -L \"$KC_LOCK_DIR/owner\" ] && [ \"$(cat -- \"$KC_LOCK_DIR/owner\" 2>/dev/null)\" = \"$$:$KC_LOCK_TOKEN\" ]; }\n")
         .append("kc_cleanup() { rc=$?; trap - EXIT INT TERM; if [ \"$KC_LOCK_OWNED\" -eq 1 ]; then kc_owner_ok || exit 24; if [ -n \"$KC_STAGE\" ]; then [ -d \"$KC_STAGE\" ] && [ ! -L \"$KC_STAGE\" ] && [ -n \"$KC_STAGE_ID\" ] && [ \"$(stat -c '%d:%i' -- \"$KC_STAGE\" 2>/dev/null)\" = \"$KC_STAGE_ID\" ] || exit 24;\n");
        for(String name:names)s.append("rm -f -- \"$KC_STAGE/").append(name).append("\" || exit 24\n");
        s.append("rmdir -- \"$KC_STAGE\" || exit 24; fi; kc_lock_release || exit 24; fi; exit \"$rc\"; }\n")
         .append("trap kc_cleanup EXIT\ntrap 'exit 130' INT\ntrap 'exit 143' TERM\n")
         .append("kc_lock_acquire '").append(LOCK).append("' || exit $?\n")
         .append("KC_STAGE=\"$KC_LOCK_DIR/stage-").append(nonce).append("\"\nmkdir -m 700 -- \"$KC_STAGE\" || exit 24\nKC_STAGE_ID=$(stat -c '%d:%i' -- \"$KC_STAGE\") || exit 24\n")
         .append("kc_owner_ok || exit 24\nprintf '%s\\n' 'READY ").append(nonce).append("'\n");
        return s;
    }
    static String bootstrap(String fragment,String nonce) throws BusinessException {
        return staging(fragment,nonce,MANIFEST)
            .append("IFS=' ' read -r -t 120 op verify extra || exit 25\n")
            .append("[ \"$op\" = GUARD ] && [ -z \"$extra\" ] && [[ \"$verify\" =~ ^[a-f0-9]{64}$ ]] || exit 25\n")
            .append("kc_owner_ok && [ -d \"$KC_STAGE\" ] && [ ! -L \"$KC_STAGE\" ] && [ \"$(stat -c '%d:%i' -- \"$KC_STAGE\")\" = \"$KC_STAGE_ID\" ] && [ \"$(stat -c '%u:%a' -- \"$KC_STAGE\")\" = '0:700' ] || exit 24\n")
            .append("p=\"$KC_STAGE/guard.py\"\n[ -f \"$p\" ] && [ ! -L \"$p\" ] && [ \"$(stat -c '%u:%h:%a' -- \"$p\")\" = '0:1:600' ] || exit 26\n")
            .append("actual=$(sha256sum -- \"$p\")\n[ \"${actual%% *}\" = \"$verify\" ] || exit 26\n")
            .append("kc_owner_ok || exit 24\ntrap - EXIT INT TERM\nexec /usr/bin/python3 -I -B \"$p\"\n").toString();
    }

    String stageNonce() { return nonce; }

    String manifest() throws BusinessException {
        requireHeld();
        if (!MANIFEST.equals(new ArrayList<>(digests.keySet())))
            throw new BusinessException("节点安装材料不完整");
        return String.join(" ",digests.values());
    }

    private boolean validRequest(String wire,boolean staging,boolean last) throws BusinessException {
        if (wire==null || wire.length()>2048)return false;
        if (staging && !last) {
            if (wire.matches("COMMIT [0-9a-f]{64}\n"))return true;
            return wire.matches("GUARD [0-9a-f]{64}\nPREPARE [1-9][0-9]{0,18}( [0-9a-f]{64}){12}\n")
                    && wire.startsWith("GUARD "+digests.get("guard.py")+"\n")
                    && wire.endsWith(" "+manifest()+"\n");
        }
        if (staging)return false;
        if(last)return wire.matches("(?:RELEASE|CANCEL) [0-9a-f]{64}\n");
        return wire.matches("RESTORE [0-9a-f]{64} 0\n") || wire.matches("VERIFY [0-9a-f]{64} [0-9]{1,19}\n");
    }
    // Only one bounded exchange can own the channel. Never retry a write, even when flush failed.
    String exchange(String wire, int seconds, boolean staging, boolean last) throws BusinessException {
        beginOperation();
        try {
            if (seconds<1 || seconds>880 || !validRequest(wire,staging,last))
                throw new BusinessException("节点安装请求不完整");
            requireHeld();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
            final long writeDeadline=staging && stagingDeadline-deadline<0 ? stagingDeadline : deadline;
            AtomicBoolean cancelled=new AtomicBoolean(false);
            byte[] frame=wire.getBytes(StandardCharsets.US_ASCII);
            FutureTask<Void> writer=new FutureTask<>(()->{
                writeWithin(frame,cancelled,writeDeadline);
                return null;
            });
            submitAndAwait(writer,writeDeadline,cancelled,poisoned,exec::disconnect);
            until(writeDeadline);
            FutureTask<String> reader=new FutureTask<>(()->{
                StringBuilder line=new StringBuilder();
                boolean complete=false;
                for (;;) {
                    if(cancelled.get() || poisoned.get())throw new IOException();
                    until(deadline);
                    if (stdout.available()>0) {
                        int c=stdout.read();
                        if (complete || line.length()>=1536 || c<0) throw new IOException();
                        if (c=='\n') {
                            complete=true;
                            if(!last && !line.toString().startsWith("REFUSED "))return line.toString();
                        } else {
                            if (c<32 || c>126)throw new IOException();
                            line.append((char)c);
                        }
                        continue;
                    }
                    if (exec.isClosed()) {
                        if (stdout.available()>0)continue;
                        if (!complete || exec.getExitStatus()!=0)throw new IOException();
                        return line.toString();
                    }
                    Thread.sleep(10);
                }
            });
            String response=submitAndAwait(reader,deadline,cancelled,poisoned,exec::disconnect);
            until(deadline);
            if(cancelled.get() || poisoned.get())throw new BusinessException("节点响应中断，请核查本次操作");
            return response;
        } catch (BusinessException | RuntimeException e) {
            poisoned.set(true);
            throw new BusinessException("节点安装通道中断或回执无效，请保留现场核查");
        } finally { inFlight.set(false); }
    }
    static byte[] installationScript(String command) throws BusinessException {
        String body="set -eu\numask 077\nKC_STAGE=$(dirname -- \"$0\")\n"+command;
        for (String name:MANIFEST.subList(0,4)) {
            if (!body.contains("/tmp/"+name)) throw new BusinessException("远程安装脚本无效");
            body=body.replace("/tmp/"+name,"\"$KC_STAGE/"+name+"\"");
        }
        return body.getBytes(StandardCharsets.UTF_8);
    }
}
