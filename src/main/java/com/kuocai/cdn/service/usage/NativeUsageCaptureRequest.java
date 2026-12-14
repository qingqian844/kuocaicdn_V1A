package com.kuocai.cdn.service.usage;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.CdnDomain;
import java.util.*;
/** Host constructed immutable selection. Domain lists are not accepted again by captureForBilling. */
public final class NativeUsageCaptureRequest {
 public enum Projection { RESOURCE, VISITS }
 public enum MeasurementMode { EXACT_GENERATION, LEGACY_UNPROVEN }
 public final String requestId,parentSnapshotDigest;
 public final Long userId;
 public final long periodStart,periodEnd;
 public final List<Target> targets;
 public final List<Selection> selections;
 public NativeUsageCaptureRequest(String requestId,Long userId,long periodStart,long periodEnd,String parentSnapshotDigest,List<Target> targets,List<Selection> selections){this.requestId=UsageJson.required(requestId);this.userId=Objects.requireNonNull(userId);if(periodStart<0||periodEnd<=periodStart||periodEnd-periodStart>3600000L)throw new IllegalArgumentException("NATIVE_CAPTURE_WINDOW_INVALID");this.periodStart=periodStart;this.periodEnd=periodEnd;this.parentSnapshotDigest=UsageJson.required(parentSnapshotDigest);this.targets=Collections.unmodifiableList(new ArrayList<>(targets));this.selections=Collections.unmodifiableList(new ArrayList<>(selections));}
 public JSONObject json(){JSONObject j=new JSONObject(true);j.put("requestId",requestId);j.put("userId",userId);j.put("periodStart",periodStart);j.put("periodEnd",periodEnd);j.put("parentSnapshotDigest",parentSnapshotDigest);List<JSONObject> ts=new ArrayList<>();for(Target t:targets)ts.add(t.json());j.put("targets",ts);j.put("selections",selections);return j;}
 public static NativeUsageCaptureRequest from(JSONObject j){List<Target> ts=new ArrayList<>();for(Object o:j.getJSONArray("targets"))ts.add(Target.from((JSONObject)o));List<Selection> ss=new ArrayList<>();for(Object o:j.getJSONArray("selections")){JSONObject x=(JSONObject)o;ss.add(new Selection(x.getString("selectionId"),Projection.valueOf(x.getString("projection")),x.getJSONArray("memberKeys").toJavaList(String.class)));}return new NativeUsageCaptureRequest(j.getString("requestId"),j.getLong("userId"),j.getLongValue("periodStart"),j.getLongValue("periodEnd"),j.getString("parentSnapshotDigest"),ts,ss);}
 public static final class Target {
  public final String memberKey,aliasRoute,domainName,bindingFingerprint;
  public final Long parentDomainId,childBindingId,aliasAccountId;
  public final NativeResourceIdentity identity;
  public final MeasurementMode measurementMode;
  private final String domainJson;
  public Target(String memberKey,Long parentDomainId,Long childBindingId,String aliasRoute,Long aliasAccountId,String domainName,NativeResourceIdentity identity,String bindingFingerprint,CdnDomain domain){this(memberKey,parentDomainId,childBindingId,aliasRoute,aliasAccountId,domainName,identity,bindingFingerprint,domain,identity.proven()?MeasurementMode.EXACT_GENERATION:MeasurementMode.LEGACY_UNPROVEN);}
  public Target(String memberKey,Long parentDomainId,Long childBindingId,String aliasRoute,Long aliasAccountId,String domainName,NativeResourceIdentity identity,String bindingFingerprint,CdnDomain domain,MeasurementMode measurementMode){this.measurementMode=Objects.requireNonNull(measurementMode);this.memberKey=UsageJson.required(memberKey);this.parentDomainId=parentDomainId;this.childBindingId=childBindingId;this.aliasRoute=aliasRoute;this.aliasAccountId=aliasAccountId;this.domainName=domainName;this.identity=Objects.requireNonNull(identity);this.bindingFingerprint=UsageJson.required(bindingFingerprint);this.domainJson=UsageJson.canonical(JSON.toJSON(domain));}
  public CdnDomain domain(){return JSON.parseObject(domainJson,CdnDomain.class);}
  public JSONObject json(){JSONObject j=new JSONObject(true);j.put("memberKey",memberKey);j.put("parentDomainId",parentDomainId);j.put("childBindingId",childBindingId);j.put("aliasRoute",aliasRoute);j.put("aliasAccountId",aliasAccountId);j.put("domainName",domainName);j.put("identity",identity.json());j.put("bindingFingerprint",bindingFingerprint);j.put("domain",JSON.parse(domainJson));j.put("measurementMode",measurementMode.name());return j;}
  public static Target from(JSONObject j){return new Target(j.getString("memberKey"),j.getLong("parentDomainId"),j.getLong("childBindingId"),j.getString("aliasRoute"),j.getLong("aliasAccountId"),j.getString("domainName"),NativeResourceIdentity.from(j.getJSONObject("identity")),j.getString("bindingFingerprint"),j.getObject("domain",CdnDomain.class),j.getString("measurementMode")==null?(NativeResourceIdentity.from(j.getJSONObject("identity")).proven()?MeasurementMode.EXACT_GENERATION:MeasurementMode.LEGACY_UNPROVEN):MeasurementMode.valueOf(j.getString("measurementMode")));}
 }
 public static final class Selection {
  public final String selectionId;public final Projection projection;public final List<String> memberKeys;
  public Selection(String id,Projection projection,List<String> memberKeys){this.selectionId=UsageJson.required(id);this.projection=Objects.requireNonNull(projection);this.memberKeys=Collections.unmodifiableList(new ArrayList<>(memberKeys));}
 }
 public static final class SelectionSpec {
  public final String selectionId;public final Projection projection;private final List<String> selectedJson;
  public SelectionSpec(String id,Projection projection,List<CdnDomain> selected){this.selectionId=UsageJson.required(id);this.projection=projection;List<String> copy=new ArrayList<>();for(CdnDomain d:selected)copy.add(UsageJson.canonical(JSON.toJSON(d)));this.selectedJson=Collections.unmodifiableList(copy);}
  public List<CdnDomain> domains(){List<CdnDomain> r=new ArrayList<>();for(String j:selectedJson)r.add(JSON.parseObject(j,CdnDomain.class));return r;}
 }
}
