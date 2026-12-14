package com.kuocai.cdn.service.usage;
import com.alibaba.fastjson.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
/** Canonical persistent JSON and defensive copies; never carries mutable caller DTOs. */
public final class UsageJson {
 private UsageJson(){}
 public static String canonical(Object v){if(v instanceof Map){Map<String,Object> m=new TreeMap<>();for(Map.Entry<?,?> e:((Map<?,?>)v).entrySet())m.put(String.valueOf(e.getKey()),JSON.parse(canonical(e.getValue())));return JSON.toJSONString(m);}if(v instanceof Collection){List<Object> a=new ArrayList<>();for(Object x:(Collection<?>)v)a.add(JSON.parse(canonical(x)));return JSON.toJSONString(a);}return JSON.toJSONString(v);}
 public static JSONObject copy(JSONObject v){return v==null?null:JSON.parseObject(canonical(v));}
 public static String hash(String v){try{byte[] b=MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8));StringBuilder s=new StringBuilder();for(byte x:b)s.append(String.format("%02x",x&255));return s.toString();}catch(Exception e){throw new IllegalStateException(e);}}
 public static String required(String v){if(v==null||v.trim().isEmpty())throw new IllegalArgumentException("NATIVE_USAGE_REQUIRED_ID");return v;}
}
