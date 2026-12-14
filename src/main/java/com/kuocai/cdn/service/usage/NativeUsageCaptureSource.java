package com.kuocai.cdn.service.usage;
import com.kuocai.cdn.exception.BusinessException;
public interface NativeUsageCaptureSource {
 boolean supports(NativeUsageCaptureRequest.Target target);
 CapturedUsageMember capture(NativeUsageCaptureRequest request,NativeUsageCaptureRequest.Target target) throws BusinessException;
 void requireCurrent(NativeUsageCaptureRequest.Target target) throws BusinessException;
}
