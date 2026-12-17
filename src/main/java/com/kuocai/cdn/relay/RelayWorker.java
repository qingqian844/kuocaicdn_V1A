package com.kuocai.cdn.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/** One instance of the bundled worker. Child code always comes from the application JAR. */
final class RelayWorker implements AutoCloseable {
    private static final String PREFIX="/kuocai-relay-worker/";
    private static final String RUNTIME="/kuocai-relay-runtime/";
    private static final String LINUX_X64_SHA="33a44002e9325102d5c6b62ded489d780fa5de598991538bc3c83187718ce48f";
    private static final SecureRandom RANDOM=new SecureRandom();
    private final String secret, edition, build;
    final String site;
    private final Path code;
    private final Process child;
    private int port;

    static class Failure extends IOException {
        final String code;
        Failure(String code){super(code);this.code=code;}
    }
    private RelayWorker(String site,PluginProductPolicy product,Path code,Process child) {
        byte[] bytes=new byte[32];
        RANDOM.nextBytes(bytes);
        this.secret=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        this.site=site;
        this.edition=product.edition();
        this.build=product.productBuild();
        this.code=code;
        this.child=child;
    }
    static RelayWorker start(String site,PluginProductPolicy product,Path dir,String node) throws Exception {
        Path code=Files.createTempDirectory(dir,"kuocai-worker-",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        RelayWorker peer=null;
        boolean ok=false;
        try {
            Files.createFile(code.resolve(".managed"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            extract(code);
            String binary=nodePath(code,node);
            ProcessBuilder builder=new ProcessBuilder(binary,"--no-warnings",code.resolve("managed.mjs").toString());
            builder.directory(dir.toFile());
            builder.environment().clear();
            builder.environment().put("LANG","C");
            builder.environment().put("TZ","Asia/Shanghai");
            builder.redirectError(new File("/dev/null"));
            try {
                peer=new RelayWorker(site,product,code,builder.start());
            } catch(IOException e) {throw new Failure("NODE_VERSION");}
            peer.init(product.profile());
            ok=true;
            return peer;
        } finally {
            if(!ok){
                if(peer!=null)peer.close();
                else clean(code);
            }
        }
    }
    private static String nodePath(Path code,String configured) throws Exception {
        if(!configured.isEmpty()){
            Path explicit=Paths.get(configured);
            if(!explicit.isAbsolute()||!Files.isRegularFile(explicit)||!Files.isExecutable(explicit))throw new Failure("NODE_VERSION");
            return explicit.toRealPath().toString();
        }
        String arch=System.getProperty("os.arch","");
        if("Linux".equals(System.getProperty("os.name")) && ("amd64".equals(arch)||"x86_64".equals(arch))){
            InputStream bundle=RelayWorker.class.getResourceAsStream(RUNTIME+"node-linux-x64.gz");
            if(bundle!=null){
                Path binary=code.resolve("node");
                try(InputStream in=bundle; GZIPInputStream gzip=new GZIPInputStream(in)){
                    copy(gzip,binary,LINUX_X64_SHA,150000000L);
                }
                Files.setPosixFilePermissions(binary,PosixFilePermissions.fromString("r-x------"));
                return binary.toString();
            }
        }
        for(String name:Arrays.asList("/usr/local/bin/node","/opt/homebrew/bin/node","/usr/bin/node")){
            Path candidate=Paths.get(name);
            if(Files.isRegularFile(candidate)&&Files.isExecutable(candidate))return candidate.toRealPath().toString();
        }
        throw new Failure("NODE_VERSION");
    }
    private static void extract(Path code) throws Exception {
        try(InputStream manifest=resource("manifest.sha256");
            BufferedReader lines=new BufferedReader(new InputStreamReader(manifest,StandardCharsets.US_ASCII))) {
            Set<String> names=new HashSet<>();
            String row;
            while((row=lines.readLine())!=null){
                if(!row.matches("[a-f0-9]{64}  (app/[a-z-]+\\.mjs|public/model-spec\\.js|package\\.json|managed\\.mjs)"))
                    throw new Failure("BUNDLE");
                String name=row.substring(66);
                if(!names.add(name)||names.size()>40)throw new Failure("BUNDLE");
                Path dst=code.resolve(name);
                if(!dst.getParent().equals(code)&&!Files.exists(dst.getParent(),LinkOption.NOFOLLOW_LINKS))
                    Files.createDirectory(dst.getParent(),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                try(InputStream in=resource(name)){
                    copy(in,dst,row.substring(0,64),2097152L);
                }
            }
            if(!names.containsAll(Arrays.asList("managed.mjs","package.json","app/service.mjs","public/model-spec.js")))
                throw new Failure("BUNDLE");
        }
    }
    private static InputStream resource(String name)throws IOException{
        InputStream in=RelayWorker.class.getResourceAsStream(PREFIX+name);
        if(in==null)throw new Failure("BUNDLE");
        return in;
    }
    private static void copy(InputStream in,Path dst,String expected,long limit)throws Exception{
        MessageDigest sha=MessageDigest.getInstance("SHA-256");
        Files.createFile(dst,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try(OutputStream out=Files.newOutputStream(dst,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
            byte[] block=new byte[65536];int n;
            while((n=in.read(block))!=-1){
                if((limit-=n)<0)throw new Failure("BUNDLE");
                sha.update(block,0,n);
                out.write(block,0,n);
            }
        }
        StringBuilder hex=new StringBuilder();
        for(byte b:sha.digest())hex.append(String.format(Locale.ROOT,"%02x",b&255));
        if(!expected.equals(hex.toString()))throw new Failure("BUNDLE");
    }
    private void init(String profile)throws Exception{
        Map<String,String> config=new LinkedHashMap<>();
        config.put("bridge",secret);config.put("site",site);config.put("edition",edition);
        config.put("profile",profile);config.put("build",build);
        OutputStream pipe=child.getOutputStream();
        pipe.write(new ObjectMapper().writeValueAsBytes(config));
        pipe.write('\n');
        pipe.flush(); // EOF is the parent's liveness signal. Keep the pipe open.
        InputStream input=child.getInputStream();
        StringBuilder text=new StringBuilder();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        while(System.nanoTime()<until&&text.length()<64){
            if(input.available()==0){
                if(!alive())break;
                Thread.sleep(20);
                continue;
            }
            int b=input.read();
            if(b<0)break;
            if(b=='\n'){
                String line=text.toString();
                if(line.matches("ERROR (NODE_VERSION|KEY_MISSING|DATA|LISTENER)"))throw new Failure(line.substring(6));
                if(!line.matches("READY [1-9][0-9]{3,4}"))break;
                port=Integer.parseInt(line.substring(6));
                if(port>=1024&&port<=65535&&ready())return;
                break;
            }
            text.append((char)b);
        }
        throw new Failure("WORKER_START");
    }
    boolean alive(){return child.isAlive();}
    boolean ready(){
        HttpURLConnection c=null;
        try{
            c=connect("/internal/ready",false);
            c.setConnectTimeout(800);c.setReadTimeout(2000);
            if(c.getResponseCode()!=200)return false;
            try(InputStream in=c.getInputStream()){
                for(byte b:"ready".getBytes(StandardCharsets.US_ASCII))if(in.read()!=b)return false;
                return in.read()==-1;
            }
        }catch(IOException unavailable){return false;}
        finally{if(c!=null)c.disconnect();}
    }
    HttpURLConnection connect(String path,boolean post)throws IOException{
        if(!alive())throw new IOException("worker offline");
        URL url=new URL("http","127.0.0.1",port,path);
        HttpURLConnection c=(HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
        c.setConnectTimeout(2500);c.setReadTimeout(125000);
        c.setInstanceFollowRedirects(false);c.setRequestMethod(post?"POST":"GET");c.setUseCaches(false);
        c.setRequestProperty("X-KC-Bridge",secret);c.setRequestProperty("X-KC-Site",site);
        c.setRequestProperty("X-KC-Edition",edition);c.setRequestProperty("X-KC-Build",build);
        return c;
    }
    @Override public void close(){
        try{child.getOutputStream().close();}catch(IOException ignored){}
        try{
            if(!child.waitFor(6,TimeUnit.SECONDS)){
                child.destroyForcibly();
                child.waitFor(2,TimeUnit.SECONDS);
            }
        }catch(InterruptedException e){child.destroyForcibly();Thread.currentThread().interrupt();}
        try{child.getInputStream().close();}catch(IOException ignored){}
        clean(code);
    }
    static void clean(Path code){
        if(!code.getFileName().toString().matches("kuocai-worker-[0-9]+")||
            !Files.isDirectory(code,LinkOption.NOFOLLOW_LINKS)||!Files.isRegularFile(code.resolve(".managed"),LinkOption.NOFOLLOW_LINKS))return;
        try(java.util.stream.Stream<Path> files=Files.walk(code,3)){
            files.sorted(Comparator.reverseOrder()).forEach(p->{try{Files.deleteIfExists(p);}catch(IOException ignored){}});
        }catch(IOException ignored){}
    }
}
