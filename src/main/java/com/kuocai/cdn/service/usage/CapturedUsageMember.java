package com.kuocai.cdn.service.usage;
import com.alibaba.fastjson.*;
import java.util.*;
public final class CapturedUsageMember {
 public final String memberCaptureId,requestId;
 public final NativeUsageCaptureRequest.Target target;
 public final FactReadRef factReadRef;
 public final LegacyUsageMember legacy;
 private final RawDtos raw;private final String provenanceJson;
 public CapturedUsageMember(String id,String request,NativeUsageCaptureRequest.Target target,RawDtos raw,FactReadRef read,JSONObject provenance){this.legacy=null;this.memberCaptureId=UsageJson.required(id);this.requestId=UsageJson.required(request);this.target=Objects.requireNonNull(target);this.raw=Objects.requireNonNull(raw);this.factReadRef=Objects.requireNonNull(read);this.provenanceJson=UsageJson.canonical(provenance);}
 public CapturedUsageMember(LegacyUsageMember legacy){this.legacy=Objects.requireNonNull(legacy);memberCaptureId=legacy.memberCaptureId;requestId=legacy.requestId;target=legacy.target;factReadRef=legacy.readRef;raw=null;provenanceJson=UsageJson.canonical(legacy.provenance());}
 public boolean isExact(){return legacy==null;}
 public JSONObject rawResourceDto(){return isExact()?raw.resource():legacy.rawResourceDto();}public JSONObject rawVisitsDto(){return isExact()?raw.visits():legacy.rawVisitsDto();}public JSONObject provenance(){return JSON.parseObject(provenanceJson);}
 public static final class RawDtos {
  public final String resourceJson,visitsJson,digest;
  public RawDtos(JSONObject resource,JSONObject visits){if(resource==null||visits==null||resource.containsKey("Resource")||visits.containsKey("Visits"))throw new IllegalArgumentException("NATIVE_CAPTURE_INNER_DTOS_REQUIRED");resourceJson=UsageJson.canonical(resource);visitsJson=UsageJson.canonical(visits);digest=UsageJson.hash(resourceJson+"\n"+visitsJson);}
  public JSONObject resource(){return JSON.parseObject(resourceJson);}public JSONObject visits(){return JSON.parseObject(visitsJson);}
 }
 public static final class FactReadRef {
  public final String readId,digest;
  public FactReadRef(String readId,String digest){this.readId=UsageJson.required(readId);this.digest=UsageJson.required(digest);}
 }
}
