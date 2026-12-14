package com.kuocai.cdn.service.usage;

import com.kuocai.cdn.service.NativeResourceGenerationService;

/** Internal original-create callback. Opaque attempts are minted only by the trusted recorder. */
public interface NativeBirthWitnessRecorder {
    Object begin(Long userId,String route,String domainName,String operationId);
    void reserved(NativeResourceGenerationService.Creation creation,Object opaqueAttempt);
}
