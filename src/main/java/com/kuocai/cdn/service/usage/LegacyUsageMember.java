package com.kuocai.cdn.service.usage;
import com.alibaba.fastjson.*;
import java.util.Objects;
/** Explicit original-host statistics evidence. No synthetic generation, exact facts or source finality. */
public final class LegacyUsageMember {
 public final String memberCaptureId,requestId;
 public final NativeUsageCaptureRequest.Target target;
 public final CapturedUsageMember.FactReadRef readRef;
 private final RawDtos raw;private final String provenanceJson;
 public LegacyUsageMember(String id,String requestId,NativeUsageCaptureRequest.Target target,RawDtos raw,CapturedUsageMember.FactReadRef ref,JSONObject provenance){this.memberCaptureId=id;this.requestId=requestId;this.target=Objects.requireNonNull(target);this.raw=Objects.requireNonNull(raw);this.readRef=Objects.requireNonNull(ref);provenanceJson=UsageJson.canonical(provenance);}
 public JSONObject rawResourceDto(){return raw.resource();}public JSONObject rawVisitsDto(){return raw.visits();}public JSONObject provenance(){return JSON.parseObject(provenanceJson);}
 public static final class RawDtos {
  public final String resourceJson,visitsJson,digest;
  public RawDtos(JSONObject resource,JSONObject visits){if(resource==null&&visits==null||resource!=null&&resource.containsKey("Resource")||visits!=null&&visits.containsKey("Visits"))throw new IllegalArgumentException("NATIVE_LEGACY_INNER_DTOS_REQUIRED");resourceJson=UsageJson.canonical(resource);visitsJson=UsageJson.canonical(visits);digest=UsageJson.hash(resourceJson+"\n"+visitsJson);}
  public JSONObject resource(){return JSON.parseObject(resourceJson);}public JSONObject visits(){return JSON.parseObject(visitsJson);}
 }
}
