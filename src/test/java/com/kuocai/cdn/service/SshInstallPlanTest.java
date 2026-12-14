package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.vo.InstallationStateVo;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SshInstallPlanTest {
    private static final String SITE="https://control.invalid";
    private static final String REF=String.join("",Collections.nCopies(64,"a"));
    private static byte[] bytes(String name) throws IOException {
        try(InputStream in=SshInstallPlan.class.getResourceAsStream("/self-hosted/"+name);
                ByteArrayOutputStream result=new ByteArrayOutputStream()){
            assertNotNull(in);byte[] buf=new byte[4096];int n;
            while((n=in.read(buf))!=-1)result.write(buf,0,n);
            return result.toByteArray();
        }
    }
    private static SshInstallPlan plan(String origin,int changed) throws Exception {
        byte[] edge=bytes("kuocai-edge-agent.py"), body=bytes("kuocai-body-io-agent.py"),
                lock=bytes("kuocai-install-lock.sh"),guard=bytes("kuocai-install-guard.py");
        if(changed==1)edge[1]^=1;
        if(changed==2)body[1]^=1;
        if(changed==3)lock[1]^=1;
        if(changed==6)guard[1]^=1;
        return new SshInstallPlan(origin,edge,body,lock,new byte[]{(byte)(changed==4?2:1)},
                (changed==5?"other synthetic command":"synthetic command").getBytes("UTF-8"),guard);
    }
    @Test void legacyWithoutVerifiedDomainRequiresExplicitSite() throws Exception {
        InstallationStateVo state=InstallationStateVo.completed();
        assertThrows(BusinessException.class,()->SshInstallPlan.resolve(state,""));
        assertEquals(SITE,SshInstallPlan.resolve(state,"https://CONTROL.invalid:443"));
        assertThrows(BusinessException.class,()->SshInstallPlan.resolve(InstallationStateVo.pending(),SITE));
    }
    @Test void verifiedSiteAndExplicitSiteMustAgree() throws Exception {
        InstallationStateVo state=InstallationStateVo.completed();
        state.setDomain("control.invalid");
        assertEquals(SITE,SshInstallPlan.resolve(state,""));
        assertThrows(BusinessException.class,()->SshInstallPlan.resolve(state,"https://different.invalid"));
        state.setDomainVerified(false);
        assertThrows(BusinessException.class,()->SshInstallPlan.resolve(state,SITE));
        state.setDomainVerified(true);state.setProxyConfigured(false);
        assertThrows(BusinessException.class,()->SshInstallPlan.resolve(state,SITE));
    }
    @Test void malformedAndNonHttpsOriginsHaveNoPlan() {
        for(String value:Arrays.asList("http://control.invalid","//control.invalid","https://user@control.invalid",
                SITE+"/other",SITE+"?id=10",SITE+"#frag",SITE+":65536",SITE+":0","https://a..invalid",SITE+" ",
                "https://control.invalid,other.invalid","https://control.invalid\n")) {
            BusinessException rejection=assertThrows(BusinessException.class,()->SshInstallPlan.resolve(InstallationStateVo.completed(),value));
            assertFalse(rejection.getMessage().contains(value));
        }
    }
    @Test void modificationToAnyPackagedAgentOrLockIsRejected() {
        for(int n:new int[]{1,2,3,6})assertThrows(BusinessException.class,()->plan(SITE,n));
    }
    @Test void operatorsApprovalBindsEveryInput() throws Exception {
        SshInstallPlan original=plan(SITE,0);
        JSONObject details=original.describe(7,REF,null);
        assertEquals(new HashSet<>(Arrays.asList("reinstall","agentVersion","controlPlane","revision","installRef")),details.keySet());
        assertEquals(SITE,details.getString("controlPlane"));
        assertEquals("1.7.0",details.getString("agentVersion"));
        assertTrue(details.getString("revision").matches("[a-f0-9]{64}"));
        String ref=details.getString("installRef");
        plan(SITE,0).confirm(7,REF,null,ref);
        assertThrows(BusinessException.class,()->original.confirm(8,REF,null,ref));
        assertThrows(BusinessException.class,()->original.confirm(7,REF.replace('a','b'),null,ref));
        assertThrows(BusinessException.class,()->original.confirm(7,REF,null,null));
        assertThrows(BusinessException.class,()->plan("https://other.invalid",0).confirm(7,REF,null,ref));
        assertThrows(BusinessException.class,()->plan(SITE,4).confirm(7,REF,null,ref));
        assertThrows(BusinessException.class,()->plan(SITE,5).confirm(7,REF,null,ref));
        assertThrows(BusinessException.class,()->original.describe(0,REF,null));
        assertThrows(BusinessException.class,()->original.describe(1,"",null));
    }
    @Test void approvalChangesAtEveryCredentialCutover() throws Exception {
        SshInstallPlan p=plan(SITE,0);
        String generation=REF.replace('a','b');
        JSONObject install=p.describe(7,REF,null), reinstall=p.describe(7,REF,generation);
        assertFalse(install.getBoolean("reinstall"));
        assertTrue(reinstall.getBoolean("reinstall"));
        assertFalse(reinstall.toJSONString().contains(generation));
        String next=reinstall.getString("installRef");
        assertNotEquals(install.getString("installRef"),next);
        p.confirm(7,REF,generation,next);
        assertThrows(BusinessException.class,()->p.confirm(7,REF,generation.replace('b','c'),next));
        assertThrows(BusinessException.class,()->p.confirm(7,REF,null,next));
        assertThrows(BusinessException.class,()->p.confirm(7,REF,"partial",next));
    }
    @Test void transferredResourcesAreDefensiveCopies() throws Exception {
        SshInstallPlan p=plan(SITE,0);
        p.edge()[0]^=1;p.body()[0]^=1;p.unit()[0]^=1;p.guard()[0]^=1;p.script()[0]^=1;
        assertArrayEquals(bytes("kuocai-edge-agent.py"),p.edge());
        assertArrayEquals(bytes("kuocai-body-io-agent.py"),p.body());
        assertEquals(1,p.unit()[0]);
        assertArrayEquals(bytes("kuocai-install-guard.py"),p.guard());
        assertEquals("synthetic command",new String(p.script(),"UTF-8"));
    }
}
