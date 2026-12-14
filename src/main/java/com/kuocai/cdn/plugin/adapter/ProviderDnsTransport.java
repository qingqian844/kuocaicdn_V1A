package com.kuocai.cdn.plugin.adapter;

import com.kuocai.cdn.api.tencent.dns.*;
import com.kuocai.cdn.api.tencent.dns.dto.*;
import org.springframework.stereotype.Component;

/** Existing trusted Tencent DNS owner. All credentials stay in the original host configuration. */
@Component
public class ProviderDnsTransport {
    public long create(String zone,String subdomain,String cname)throws Exception{
        CreateRecordResponse response=TencentApi.createRecord(new CreateRecordDTO().setDomain(zone).setSubDomain(subdomain).setValue(cname));
        if(response==null||response.getRecordId()==null||response.getRecordId()<=0)throw new IllegalArgumentException("Native DNS create returned no record ID");return response.getRecordId();
    }
    public void modify(String zone,String subdomain,String cname,long recordId)throws Exception{
        ModifyRecordResponse response=TencentApi.modifyRecord(new ModifyRecordDTO().setDomain(zone).setSubDomain(subdomain).setValue(cname).setRecordId(recordId));
        if(response==null||response.getRecordId()==null||response.getRecordId()!=recordId)throw new IllegalArgumentException("Native DNS update returned wrong record ID");
    }
    public void delete(String zone,long recordId)throws Exception{deleteWithReceipt(zone,recordId);}
    /** Actual original DNS owner request ID; absence remains an unknown remote outcome. */
    public String deleteWithReceipt(String zone,long recordId)throws Exception{
        DeleteRecordResponse response=TencentApi.deleteRecord(new DeleteRecordDTO().setDomain(zone).setRecordId(recordId));
        if(response==null||response.getRequestId()==null||response.getRequestId().isEmpty())throw new IllegalArgumentException("Native DNS deletion completion unknown");
        return response.getRequestId();
    }
}
