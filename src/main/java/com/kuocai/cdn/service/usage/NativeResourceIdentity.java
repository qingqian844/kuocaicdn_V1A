package com.kuocai.cdn.service.usage;
import com.alibaba.fastjson.*;
/** A physical resource identity. Alias/parent placement never creates a new generation. */
public final class NativeResourceIdentity {
 public enum SourceKind { DIRECT_PROVIDER, SELF_HOSTED, UPSTREAM }
 public final String generationId,nativeRoute,providerResourceId,birthOperationId,identityState;
 public final SourceKind sourceKind;
 public final Long userId,nativeLocalDomainId,nativeConfigId,ownerAccountId;
 public final long observedFrom;
 public NativeResourceIdentity(String generationId,SourceKind sourceKind,Long userId,String nativeRoute,Long nativeLocalDomainId,Long nativeConfigId,Long ownerAccountId,String providerResourceId,String birthOperationId,long observedFrom,String identityState){this.generationId=generationId;this.sourceKind=sourceKind;this.userId=userId;this.nativeRoute=nativeRoute;this.nativeLocalDomainId=nativeLocalDomainId;this.nativeConfigId=nativeConfigId;this.ownerAccountId=ownerAccountId;this.providerResourceId=providerResourceId;this.birthOperationId=birthOperationId;this.observedFrom=observedFrom;this.identityState=UsageJson.required(identityState);}
 public boolean proven(){return generationId!=null&&"active".equals(identityState);}
 public JSONObject json(){return (JSONObject)JSON.toJSON(this);}
 public static NativeResourceIdentity from(JSONObject j){return new NativeResourceIdentity(j.getString("generationId"),j.getString("sourceKind")==null?null:SourceKind.valueOf(j.getString("sourceKind")),j.getLong("userId"),j.getString("nativeRoute"),j.getLong("nativeLocalDomainId"),j.getLong("nativeConfigId"),j.getLong("ownerAccountId"),j.getString("providerResourceId"),j.getString("birthOperationId"),j.getLongValue("observedFrom"),j.getString("identityState"));}
}
