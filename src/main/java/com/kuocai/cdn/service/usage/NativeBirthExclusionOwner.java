package com.kuocai.cdn.service.usage;
import com.alibaba.fastjson.JSONObject;
import java.util.*;
/** Internal original-create/source authority. A producer/token cannot submit a birth exclusion proof. */
public interface NativeBirthExclusionOwner {
 Proof resolve(NativeResourceIdentity identity,long periodStart,long periodEnd,JSONObject actualCoverage);
 final class Proof {
  public final String evidenceRef,generationId,identityDigest,coverageDigest;public final long birthObservedFrom;public final Map<Long,Long> excludedThroughByNode;
  public Proof(String ref,String gen,String identityDigest,String coverageDigest,long birthObservedFrom,Map<Long,Long> through){this.evidenceRef=UsageJson.required(ref);this.generationId=UsageJson.required(gen);this.identityDigest=UsageJson.required(identityDigest);this.coverageDigest=UsageJson.required(coverageDigest);this.birthObservedFrom=birthObservedFrom;this.excludedThroughByNode=Collections.unmodifiableMap(new TreeMap<>(through));}
  public JSONObject json(){JSONObject j=new JSONObject(true);j.put("evidenceRef",evidenceRef);j.put("generationId",generationId);j.put("identityDigest",identityDigest);j.put("coverageDigest",coverageDigest);j.put("birthObservedFrom",birthObservedFrom);j.put("excludedThroughByNode",excludedThroughByNode);return j;}
 }
}
