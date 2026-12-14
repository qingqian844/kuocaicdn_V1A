package com.kuocai.cdn.service.usage;
import com.kuocai.cdn.exception.BusinessException;
/** Implemented by the original central statistics owner, using current native licensing/account rules. */
public interface NativeLegacyUsageCaptureOwner {
 void requireLegacyCurrent(NativeUsageCaptureRequest.Target target) throws BusinessException;
}
