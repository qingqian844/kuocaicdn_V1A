package com.kuocai.cdn.service;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Isolated mocks only: remote shell semantics and real Linux remain unverified. */
public final class RemoteInstallLeaseTest {
 static int passed;interface Checked{void run()throws Exception;}
 static void test(String name,Checked c)throws Exception{c.run();passed++;System.out.println("PASS "+name);}
 static void check(boolean b){if(!b)throw new AssertionError();}
 static void reject(Checked c)throws Exception{try{c.run();throw new AssertionError("expected failure");}catch(com.kuocai.cdn.exception.BusinessException expected){}}
 static final String NONCE="0123456789abcdef0123456789abcdef";
 static String fragment(String root)throws Exception{return new String(Files.readAllBytes(Paths.get(root,"src/main/resources/self-hosted/kuocai-install-lock.sh")),StandardCharsets.UTF_8);}
 static String hex(byte[] b)throws Exception{StringBuilder x=new StringBuilder();for(byte k:MessageDigest.getInstance("SHA-256").digest(b))x.append(String.format("%02x",k&255));return x.toString();}
 public static void main(String[] args)throws Exception {
  String root=args[0],fragment=fragment(root);String script=RemoteInstallLease.bootstrap(fragment,NONCE);
  Files.write(Paths.get(root,"generated-remote-script-r1.sh"),script.getBytes(StandardCharsets.UTF_8));
  test("uses exact reviewed lock fragment",()->{check(hex(fragment.getBytes(StandardCharsets.UTF_8)).equals("bb5d57250cffdfabaf58c611215711c6d620cdccc04ba48bb8e47cc70a03893a"));check(script.contains(fragment));});
  test("lock acquisition precedes READY and commit",()->{check(script.indexOf("kc_lock_acquire '/run/kuocai-edge-install.lock'")<script.indexOf("READY "+NONCE));check(script.indexOf("READY "+NONCE)<script.indexOf("read -r -t 120 op verify extra"));check(script.indexOf("read -r -t 120 op verify extra")<script.indexOf("exec /usr/bin/python3 -I -B"));});
  test("no legacy fixed upload paths remain",()->{for(String n:RemoteInstallLease.MANIFEST){check(!script.contains("/tmp/"+n));check(script.contains("$KC_STAGE/"+n));}});
  test("permission, symlink, owner, links and hashes required",()->{check(script.contains("[ ! -L \"$p\" ]"));check(script.contains("0:1:600"));check(script.contains("0:700"));check(script.contains("sha256sum"));check(script.contains("kc_owner_ok"));});
  test("bad nonce is denied before opening a channel",()->{Session session=mock(Session.class);reject(()->RemoteInstallLease.openWithNonce(session,fragment,"bad"));verifyNoInteractions(session);});
  test("rejected lock does not start SFTP",()->{Session session=mock(Session.class);ChannelExec exec=mock(ChannelExec.class);when(session.openChannel("exec")).thenReturn(exec);when(exec.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));when(exec.getOutputStream()).thenReturn(new ByteArrayOutputStream());when(exec.isClosed()).thenReturn(true);reject(()->RemoteInstallLease.openWithNonce(session,fragment,NONCE));verify(session,never()).openChannel("sftp");verify(exec).disconnect();});
  test("READY before SFTP; manifest matches the six digests and contains no secret",()->{
   Session session=mock(Session.class);ChannelExec exec=mock(ChannelExec.class);ChannelSftp sftp=mock(ChannelSftp.class);
   when(session.openChannel("exec")).thenReturn(exec);when(session.openChannel("sftp")).thenReturn(sftp);
   when(exec.getInputStream()).thenReturn(new ByteArrayInputStream(("READY "+NONCE+"\n").getBytes(StandardCharsets.US_ASCII)));
   ByteArrayOutputStream control=new ByteArrayOutputStream();when(exec.getOutputStream()).thenReturn(control);when(exec.isClosed()).thenAnswer(i->control.size()>0);when(exec.getExitStatus()).thenReturn(0);
   RemoteInstallLease lease=RemoteInstallLease.openWithNonce(session,fragment,NONCE);
   verify(session,never()).openChannel("sftp");byte[] data="synthetic-secret-token".getBytes(StandardCharsets.UTF_8);
   for(String name:RemoteInstallLease.MANIFEST)lease.upload(name,data);
   String manifest=lease.manifest();
   check(manifest.equals(String.join(" ",Collections.nCopies(6,hex(data)))));
   check(!manifest.contains("synthetic-secret-token"));
   check(control.size()==0);
   verify(session,times(6)).openChannel("sftp");verify(sftp,times(6)).chmod(eq(0600),startsWith("/run/kuocai-edge-install.lock/stage-"+NONCE+"/"));
   org.mockito.ArgumentCaptor<String> command=org.mockito.ArgumentCaptor.forClass(String.class);verify(exec).setCommand(command.capture());check(!command.getValue().contains("synthetic-secret-token"));lease.close();verify(exec).disconnect();
  });
  test("closed lock refuses upload and COMMIT",()->{Session session=mock(Session.class);ChannelExec exec=mock(ChannelExec.class);when(session.openChannel("exec")).thenReturn(exec);when(exec.getInputStream()).thenReturn(new ByteArrayInputStream(("READY "+NONCE+"\n").getBytes(StandardCharsets.US_ASCII)));when(exec.getOutputStream()).thenReturn(new ByteArrayOutputStream());RemoteInstallLease lease=RemoteInstallLease.openWithNonce(session,fragment,NONCE);when(exec.isClosed()).thenReturn(true);reject(()->lease.upload(RemoteInstallLease.MANIFEST.get(0),new byte[]{1}));reject(lease::manifest);verify(session,never()).openChannel("sftp");lease.close();});
  test("failed SFTP never sends COMMIT and closes channel",()->{Session session=mock(Session.class);ChannelExec exec=mock(ChannelExec.class);ChannelSftp sftp=mock(ChannelSftp.class);when(session.openChannel("exec")).thenReturn(exec);when(session.openChannel("sftp")).thenReturn(sftp);when(exec.getInputStream()).thenReturn(new ByteArrayInputStream(("READY "+NONCE+"\n").getBytes(StandardCharsets.US_ASCII)));ByteArrayOutputStream out=new ByteArrayOutputStream();when(exec.getOutputStream()).thenReturn(out);doThrow(new SftpException(4,"synthetic")).when(sftp).put(any(InputStream.class),anyString());RemoteInstallLease lease=RemoteInstallLease.openWithNonce(session,fragment,NONCE);try{lease.upload(RemoteInstallLease.MANIFEST.get(0),new byte[]{1});throw new AssertionError();}catch(com.kuocai.cdn.exception.BusinessException expected){}check(out.size()==0);verify(sftp).disconnect();lease.close();verify(exec).disconnect();});
  test("cleanup uses ownership checks and no recursive deletion",()->{check(script.indexOf("trap kc_cleanup EXIT")<script.indexOf("kc_lock_acquire '/run/kuocai-edge-install.lock'"));check(script.contains("kc_owner_ok || exit 24"));check(!script.contains("rm -rf"));});
  test("uninterruptible SFTP wait is bounded and never commits",()->{Session session=mock(Session.class);ChannelExec exec=mock(ChannelExec.class);ChannelSftp sftp=mock(ChannelSftp.class);when(session.openChannel("exec")).thenReturn(exec);when(session.openChannel("sftp")).thenReturn(sftp);when(exec.getInputStream()).thenReturn(new ByteArrayInputStream(("READY "+NONCE+"\n").getBytes(StandardCharsets.US_ASCII)));ByteArrayOutputStream out=new ByteArrayOutputStream();when(exec.getOutputStream()).thenReturn(out);java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);doAnswer(i->{entered.countDown();while(true){try{if(release.await(1,java.util.concurrent.TimeUnit.SECONDS))break;}catch(InterruptedException ignored){}}return null;}).when(sftp).put(any(InputStream.class),anyString());RemoteInstallLease lease=RemoteInstallLease.openWithBudget(session,fragment,NONCE,java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(250));long start=System.nanoTime();try{reject(()->lease.upload(RemoteInstallLease.MANIFEST.get(0),new byte[]{1}));check(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<2000);check(entered.await(1,java.util.concurrent.TimeUnit.SECONDS));check(out.size()==0);reject(lease::manifest);}finally{release.countDown();lease.close();}});
  test("controller never declares success from channel exit alone",()->{
   String src=new String(Files.readAllBytes(Paths.get(root,"src/main/java/com/kuocai/cdn/service/SelfHostedNodeInstallService.java")),StandardCharsets.UTF_8);
   int job=src.indexOf("job.run(false)");
   int confirmed=src.indexOf("consumeTerminal(",job);
   int complete=src.indexOf("return prior==null",confirmed);
   check(job>=0 && confirmed>job && complete>confirmed && !src.substring(job,complete).contains("safeToRelease=true") && !src.contains("commitAndWait()"));
  });
  test("partial staging refuses COMMIT",()->{Session session=mock(Session.class);ChannelExec exec=mock(ChannelExec.class);when(session.openChannel("exec")).thenReturn(exec);when(exec.getInputStream()).thenReturn(new ByteArrayInputStream(("READY "+NONCE+"\n").getBytes(StandardCharsets.US_ASCII)));ByteArrayOutputStream out=new ByteArrayOutputStream();when(exec.getOutputStream()).thenReturn(out);RemoteInstallLease lease=RemoteInstallLease.openWithNonce(session,fragment,NONCE);reject(lease::manifest);check(out.size()==0);lease.close();});
  test("controller stages before any credential claim or job",()->{
   String src=new String(Files.readAllBytes(Paths.get(root,"src/main/java/com/kuocai/cdn/service/SelfHostedNodeInstallService.java")),StandardCharsets.UTF_8);
   int lock=src.indexOf("targetLease=RemoteInstallLease.openManaged");
   int upload=src.indexOf("targetLease.upload(",lock);
   int prepared=src.indexOf("job.prepare()",upload);
   int claim=src.indexOf("claimPrepared(",prepared);
   int run=src.indexOf("job.run(false)",claim);
   int record=src.indexOf("recordTerminal(",run);
   int ack=src.indexOf("job.release()",record);
   int consume=src.indexOf("consumeTerminal(",ack);
   check(lock>=0 && upload>lock && prepared>upload && claim>prepared && run>claim && record>run && ack>record && consume>ack);
   check(!src.contains("issueAgentToken("));
  });
  System.out.println("PASS total="+passed+"; Mockito/state and generated shell only; not real Linux");
 }
}
