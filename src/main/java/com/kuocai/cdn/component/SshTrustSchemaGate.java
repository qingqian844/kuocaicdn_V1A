package com.kuocai.cdn.component;
import com.kuocai.cdn.exception.BusinessException;
/** Structure-only fail-closed gate. Does not authorize historical node migration. */
@FunctionalInterface
public interface SshTrustSchemaGate {
    void requireReady() throws BusinessException;
}
