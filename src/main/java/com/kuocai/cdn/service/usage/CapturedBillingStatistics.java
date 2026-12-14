package com.kuocai.cdn.service.usage;
import com.alibaba.fastjson.*;
import java.util.*;
/** Repository-reloaded immutable owner input. Source finality is deliberately not represented by a success boolean. */
public final class CapturedBillingStatistics {
 public final String batchCaptureId,requestId,captureDigest,finalProjectionDigest;
 public final List<String> memberCaptureIds;
 public final NativeUsageCaptureRequest request;
 private final String projectionsJson;
 public CapturedBillingStatistics(String id,NativeUsageCaptureRequest request,String captureDigest,String projectionDigest,List<String> ids,JSONObject projections){this.batchCaptureId=UsageJson.required(id);this.request=request;this.requestId=request.requestId;this.captureDigest=captureDigest;this.finalProjectionDigest=projectionDigest;this.memberCaptureIds=Collections.unmodifiableList(new ArrayList<>(ids));this.projectionsJson=UsageJson.canonical(projections);}
 public JSONObject projection(String selectionId){JSONObject p=JSON.parseObject(projectionsJson).getJSONObject(selectionId);if(p==null)throw new IllegalStateException("NATIVE_CAPTURE_SELECTION_MISSING:"+selectionId);return p;}
 public JSONObject projections(){return JSON.parseObject(projectionsJson);}
}
