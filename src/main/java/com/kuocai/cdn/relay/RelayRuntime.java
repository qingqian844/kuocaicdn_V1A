package com.kuocai.cdn.relay;

import com.kuocai.cdn.plugin.PluginProductPolicy;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import javax.annotation.PreDestroy;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

/** Single-writer lifecycle. Business traffic only sees a fully started, committed worker. */
@Component
public class RelayRuntime {
    private final PluginProductPolicy product;
    private final String node,configuredSite;
    private final Path root,file;
    private volatile RelayWorker running;
    private String site="",revision="0",failure="",association="";
    private boolean installed,enabled,closed,invalid;
    private FileChannel lockChannel;
    private FileLock lock;
    private long retryAfter;
    private int misses;
    private static final Set<PosixFilePermission> PRIVATE=PosixFilePermissions.fromString("rwx------");
    private static final FileAttribute<Set<PosixFilePermission>> PRIVATE_FILE=
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    public RelayRuntime(Environment env,PluginProductPolicy product){
        this.product=product;
        this.node=env.getProperty("kuocai.relay.node","");
        this.configuredSite=env.getProperty("plugin-platform.site-host","");
        String secrets=env.getProperty("installation.secrets-dir","");
        Path home=!secrets.isEmpty()&&Files.isDirectory(Paths.get(secrets),LinkOption.NOFOLLOW_LINKS)
            ?Paths.get(secrets):Paths.get(System.getProperty("user.dir"));
        this.root=Paths.get(env.getProperty("kuocai.relay.data-dir",
            home.resolve(".kuocai-ai-relay").toString())).toAbsolutePath().normalize();
        this.file=root.resolve("state.properties");
        try{read();}catch(Exception e){invalid=true;failure="DATA";}
    }
    static final class Rejected extends RuntimeException {
        final int status; final String code;
        Rejected(int status,String code){super(code);this.status=status;this.code=code;}
    }
    private void read()throws Exception{
        if(Files.notExists(root,LinkOption.NOFOLLOW_LINKS))return;
        privateRoot();
        if(Files.notExists(file,LinkOption.NOFOLLOW_LINKS))return;
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>2048)throw new IOException();
        Properties state=new Properties();
        try(InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){state.load(in);}
        String host=state.getProperty("site",""),rev=state.getProperty("revision","");
        String status=state.getProperty("state","");
        if(!host.matches("[a-z0-9.-]{1,253}")||!rev.matches("[0-9a-f-]{36}")||
           !Arrays.asList("ENABLED","DISABLED","NOT_INSTALLED").contains(status)||
           !product.profile().equals(state.getProperty("profile"))||!"1".equals(state.getProperty("schema")))
            throw new IOException();
        association=state.getProperty("association","");
        if(!association.matches("[A-Za-z0-9_-]{43}")&&!"NOT_INSTALLED".equals(status))throw new IOException();
        site=host;revision=rev;installed=!"NOT_INSTALLED".equals(status);enabled="ENABLED".equals(status);
    }
    private void privateRoot()throws IOException{
        if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)||!Files.getPosixFilePermissions(root,LinkOption.NOFOLLOW_LINKS).equals(PRIVATE))
            throw new RelayWorker.Failure("DIRECTORY");
    }
    private void acquire()throws Exception{
        if(lock!=null&&lock.isValid())return;
        if(Files.notExists(root,LinkOption.NOFOLLOW_LINKS))
            Files.createDirectory(root,PosixFilePermissions.asFileAttribute(PRIVATE));
        privateRoot();
        Path target=root.resolve("instance.lock");
        lockChannel=FileChannel.open(target,new HashSet<OpenOption>(Arrays.asList(StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)),PRIVATE_FILE);
        try{
            try{lock=lockChannel.tryLock();}catch(OverlappingFileLockException unavailable){lock=null;}
            if(lock==null)throw new RelayWorker.Failure("BUSY");
            String expected=revision;
            read();
            if(!expected.equals(revision))throw new Rejected(409,"REVISION");
            // Clean up interrupted extractions only while we own the instance lock.
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(root,"kuocai-worker-*")){
                for(Path path:entries)RelayWorker.clean(path);
            }
        }catch(Exception e){release();throw e;}
    }
    private void release(){
        if(lock!=null)try{lock.release();}catch(IOException ignored){}
        if(lockChannel!=null)try{lockChannel.close();}catch(IOException ignored){}
        lock=null;lockChannel=null;
    }
    private void save(String host,boolean keep,boolean enable,String receipt)throws IOException{
        String next=UUID.randomUUID().toString();
        Properties state=new Properties();
        state.setProperty("association",keep?receipt:"");
        state.setProperty("schema","1");state.setProperty("site",host);
        state.setProperty("profile",product.profile());state.setProperty("version",product.productBuild());
        state.setProperty("revision",next);
        state.setProperty("state",enable?"ENABLED":keep?"DISABLED":"NOT_INSTALLED");
        Path temp=Files.createTempFile(root,".relay-",".tmp",PRIVATE_FILE);
        try{
            try(FileChannel handle=FileChannel.open(temp,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
                state.store(Channels.newOutputStream(handle),"Kuocai CDN");
                handle.force(true);
            }
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temp);}
        association=keep?receipt:"";
        site=host;installed=keep;enabled=enable;revision=next;failure="";retryAfter=0;misses=0;
    }
    private void check(String host){
        if(!site.isEmpty()&&!host.equals(site))throw new Rejected(403,"SITE");
        if(!configuredSite.isEmpty()&&!host.equalsIgnoreCase(java.net.IDN.toASCII(configuredSite)))throw new Rejected(403,"SITE");
        try{product.requireValid(host);}catch(RuntimeException denied){throw new Rejected(403,"LICENSE");}
    }
    RelayWorker current(){
        RelayWorker worker=running;
        return worker!=null&&worker.alive()?worker:null;
    }
    boolean visible(String host){
        RelayWorker worker=current();
        if(worker==null||!worker.site.equalsIgnoreCase(host))return false;
        try{product.requireValid(worker.site);return true;}catch(RuntimeException denied){return false;}
    }
    synchronized Map<String,Object> status(String host){
        check(host);
        Map<String,Object> value=new LinkedHashMap<>();
        boolean available=current()!=null;
        value.put("version",product.productBuild());value.put("profile",product.profile());value.put("host",host);
        value.put("installed",installed);value.put("enabled",available);value.put("revision",revision);
        value.put("state",available?"ENABLED":enabled||invalid?"FAILED":installed?"DISABLED":"NOT_INSTALLED");
        value.put("error",enabled&&!available&&failure.isEmpty()?"WORKER_START":failure);
        value.put("mode","simulation");
        return value;
    }
    synchronized void preflight(String host,String expected,String action){
        check(host);
        if(invalid||closed)throw new Rejected(503,"DATA");
        if(!revision.equals(expected))throw new Rejected(409,"REVISION");
        if(!Arrays.asList("enable","install","disable","uninstall").contains(action)
            ||("install".equals(action)==installed)||("enable".equals(action)&&current()!=null)
            ||("disable".equals(action)&&!enabled))throw new Rejected(409,"STATE");
    }
    synchronized void change(String host,String expected,String action,String receipt){
        preflight(host,expected,action);
        boolean start="enable".equals(action)||"install".equals(action);
        if(start&&(receipt==null||!receipt.matches("[A-Za-z0-9_-]{43}")))throw new Rejected(403,"LINK_REQUIRED");
        RelayWorker pending=null;
        try{
            acquire();
            if(start){
                stop();
                pending=RelayWorker.start(host,product,root,node);
                check(host);
                save(host,true,true,receipt);
                running=pending;
                pending=null;
            }else{
                save(host,!"uninstall".equals(action),false,association);
                stop();
            }
        }catch(Rejected e){throw e;}
        catch(Exception e){
            failure=e instanceof RelayWorker.Failure?((RelayWorker.Failure)e).code:"DATA";
            retryAfter=System.currentTimeMillis()+60000L;
            throw new Rejected(503,failure);
        }finally{
            if(pending!=null)pending.close();
            if(!enabled)release();
        }
    }
    private void stop(){
        RelayWorker previous=running;
        running=null;
        if(previous!=null)previous.close();
        misses=0;
    }
    @EventListener(ApplicationReadyEvent.class)
    public void restore(){supervise();}
    @Scheduled(initialDelay=30000L,fixedDelay=30000L)
    public synchronized void supervise(){
        if(invalid||closed||!enabled||System.currentTimeMillis()<retryAfter)return;
        try{
            check(site);
            if(current()!=null){
                if(running.ready()){misses=0;return;}
                if(++misses<2)return;
            }
            stop();acquire();
            running=RelayWorker.start(site,product,root,node);
            failure="";
        }catch(Exception e){
            stop();
            failure=e instanceof Rejected?((Rejected)e).code:e instanceof RelayWorker.Failure?((RelayWorker.Failure)e).code:"DATA";
            retryAfter=System.currentTimeMillis()+60000L;
        }
    }
    @PreDestroy
    public synchronized void shutdown(){
        closed=true;
        stop();release();
    }
}
