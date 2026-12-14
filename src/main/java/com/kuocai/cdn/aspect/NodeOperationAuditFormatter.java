package com.kuocai.cdn.aspect;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.controller.rest.SelfHostedNodeController;
import com.kuocai.cdn.dto.SelfHostedNodeSaveRequest;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.SelfHostedNode;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Restrictive audit format for the node mutation handlers only. */
public final class NodeOperationAuditFormatter {
 private static final Set<String> METHODS=new HashSet<>(Arrays.asList("save","status","delete"));
 private NodeOperationAuditFormatter(){}
 public static boolean applies(Object target,Method method) {
  return method!=null && METHODS.contains(method.getName()) &&
    (SelfHostedNodeController.class.isAssignableFrom(method.getDeclaringClass()) || target instanceof SelfHostedNodeController);
 }
 public static String format(Method method,Object[] args,Object result) {
  if(method==null || !METHODS.contains(method.getName()))throw new IllegalArgumentException("unsupported operation");
  JSONObject data=new JSONObject(true);data.put("operation",method.getName());Long id=null;Boolean enabled=null;
  if(args!=null)for(Object arg:args){
   if(arg instanceof SelfHostedNodeSaveRequest)id=((SelfHostedNodeSaveRequest)arg).getId();
   else if(arg instanceof Long && id==null)id=(Long)arg;
   else if(arg instanceof Boolean && "status".equals(method.getName()))enabled=(Boolean)arg;
  }
  boolean success=result instanceof RespResult && "SUCCESS".equals(((RespResult)result).getCode());
  if(id==null && success && "save".equals(method.getName()) && ((RespResult)result).getData() instanceof SelfHostedNode)
   id=((SelfHostedNode)((RespResult)result).getData()).getId();
  if(id!=null)data.put("nodeId",id);
  if(enabled!=null)data.put("enabled",enabled);
  data.put("outcome",result==null?"exception_unknown":(success?"success":"not_success"));
  return data.toJSONString();
 }
}
