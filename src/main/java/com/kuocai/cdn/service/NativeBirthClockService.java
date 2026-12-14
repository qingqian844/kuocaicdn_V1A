package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.service.usage.UsageJson;
import org.springframework.stereotype.Service;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Actual host clock brackets. Missing synchronization remains explicit and cannot certify a birth. */
@Service
public class NativeBirthClockService {
    private static final String EPOCH=UUID.randomUUID().toString();
    private static final DateTimeFormatter REFERENCE=DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss uuuu",Locale.US).withResolverStyle(ResolverStyle.STRICT);

    public JSONObject capture() {
        long beforeUtc=System.currentTimeMillis(),beforeMono=System.nanoTime();
        String tracking=null,reason=null;
        try { tracking=tracking(); } catch(Exception unavailable) { if(unavailable instanceof InterruptedException)Thread.currentThread().interrupt();reason=unavailable.getClass().getSimpleName(); }
        long afterMono=System.nanoTime(),afterUtc=System.currentTimeMillis();
        JSONObject result=new JSONObject(true);
        result.put("issuerEpoch",EPOCH);result.put("beforeUtcMs",beforeUtc);result.put("afterUtcMs",afterUtc);
        result.put("beforeMonoNs",String.valueOf(beforeMono));result.put("afterMonoNs",String.valueOf(afterMono));
        result.put("status","UNAVAILABLE");result.put("reason",reason==null?"CALIBRATION_NOT_ACCEPTED":reason);
        if(tracking!=null) {
            result.put("trackingSha256",UsageJson.hash(tracking));
            try {
                long error=calibrationBoundMs(tracking,beforeUtc,afterUtc,beforeMono,afterMono);
                result.put("status","SYNCHRONIZED");result.put("reason","");result.put("errorBoundMs",error);
            } catch(RuntimeException invalid) { result.put("reason",invalid.getMessage()); }
        }
        return result;
    }

    protected String tracking() throws Exception {
        Process process=startTrackingProcess();
        try {
            if(!process.waitFor(2,TimeUnit.SECONDS)){process.destroyForcibly();throw new IOException("HOST_CLOCK_TIMEOUT");}
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(InputStream input=process.getInputStream()){byte[] buffer=new byte[1024];int count;while((count=input.read(buffer))>=0){if(bytes.size()+count>16384)throw new IOException("HOST_CLOCK_OUTPUT_LIMIT");bytes.write(buffer,0,count);}}
            if(process.exitValue()!=0)throw new IOException("HOST_CLOCK_EXIT");
            return new String(bytes.toByteArray(),StandardCharsets.UTF_8);
        } finally {
            close(process.getOutputStream());close(process.getInputStream());close(process.getErrorStream());
            process.destroy();
            if(process.isAlive()){
                process.destroyForcibly();
                try {process.waitFor(200,TimeUnit.MILLISECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            }
        }
    }

    protected Process startTrackingProcess() throws IOException {return new ProcessBuilder("chronyc","-n","tracking").redirectErrorStream(true).start();}
    private static void close(Closeable stream){try {if(stream!=null)stream.close();}catch(IOException ignored){/* Already unavailable; no positive calibration is manufactured. */}}

    static long calibrationBoundMs(String tracking,long beforeUtc,long afterUtc,long beforeMono,long afterMono) {
        if(afterUtc<beforeUtc||afterMono<beforeMono)throw new IllegalStateException("HOST_CLOCK_MOVED_BACKWARDS");
        long elapsed=afterMono-beforeMono,wall=Math.multiplyExact(afterUtc-beforeUtc,1000000L);
        // Millisecond wall observations have at most two milliseconds of endpoint quantization.
        long difference=Math.subtractExact(elapsed,wall);
        if(difference>2000000L||difference< -2000000L)throw new IllegalStateException("HOST_CLOCK_STEP");
        Map<String,String> fields=new HashMap<>();
        for(String line:tracking.split("\\r?\\n")){int split=line.indexOf(':');if(split>0){String key=line.substring(0,split).trim();if(fields.put(key,line.substring(split+1).trim())!=null)throw new IllegalStateException("HOST_CLOCK_DUPLICATE_FIELD");}}
        int stratum=Integer.parseInt(required(fields,"Stratum"));
        if(!"Normal".equals(required(fields,"Leap status"))||stratum<1||stratum>15)throw new IllegalStateException("HOST_CLOCK_UNSYNCHRONIZED");
        long reference=LocalDateTime.parse(required(fields,"Ref time (UTC)"),REFERENCE).toInstant(ZoneOffset.UTC).toEpochMilli();
        double age=(afterUtc-reference)/1000d;
        if(age<0||age>600)throw new IllegalStateException("HOST_CLOCK_STALE");
        double seconds=number(fields,"System time")+number(fields,"Root delay")/2+number(fields,"Root dispersion")+age*number(fields,"Skew")/1000000d+(afterUtc-beforeUtc)/1000d+0.002d;
        if(!Double.isFinite(seconds)||seconds<0||seconds>60)throw new IllegalStateException("HOST_CLOCK_BOUND");
        return Math.max(1L,(long)Math.ceil(seconds*1000d));
    }

    private static String required(Map<String,String> fields,String key){String value=fields.get(key);if(value==null||value.isEmpty())throw new IllegalStateException("HOST_CLOCK_MISSING_FIELD:"+key);return value;}
    private static double number(Map<String,String> fields,String key){
        String text=required(fields,key),numeric="[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?";
        String unit="Skew".equals(key)?"ppm":"System time".equals(key)?"seconds (?:fast|slow) of NTP time":"seconds";
        if(!text.matches(numeric+"\\s+"+unit))throw new IllegalStateException("HOST_CLOCK_FIELD_UNIT:"+key);
        double value=Double.parseDouble(text.split("\\s+")[0]);if(!Double.isFinite(value))throw new IllegalStateException("HOST_CLOCK_NONFINITE");return Math.abs(value);
    }
}
