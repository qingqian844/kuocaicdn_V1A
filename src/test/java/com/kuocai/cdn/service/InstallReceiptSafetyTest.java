package com.kuocai.cdn.service;

import com.kuocai.cdn.entity.SelfHostedNode;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class InstallReceiptSafetyTest {
    private final Date start=new Date(1000L);
    private SelfHostedNode node() {
        return SelfHostedNode.builder().status("online").lastHeartbeat(new Date(2000L))
            .agentVersion(SelfHostedNodeInstallService.CURRENT_AGENT_VERSION).desiredConfigVersion(1L).appliedConfigVersion(1L).build();
    }
    private String reason(SelfHostedNode node) {
        return SelfHostedNodeInstallService.installationPendingReason(node,start);
    }
    @Test void olderNewerMalformedAndMissingVersionsRemainUnverified() {
        SelfHostedNode n=node();
        for(String v:Arrays.asList(null,"","1.6.9","1.7","1.7.0-dev","1.7.0.0","1.7.1","2.0.0","1.7.000","10000000.7.0")) {
            n.setAgentVersion(v);
            assertNotNull(reason(n));
        }
        assertNull(reason(node()));
    }
    @Test void staleOrFutureHeartbeatsCannotCompleteCheck() {
        SelfHostedNode n=node();
        for(Date t:Arrays.asList(null,new Date(999L),new Date(System.currentTimeMillis()+60000L))) {
            n.setLastHeartbeat(t);
            assertNotNull(reason(n));
        }
    }
    @Test void negativeAndMissingConfigurationRevisionsRemainUnverified() {
        SelfHostedNode n=node();
        n.setAppliedConfigVersion(-1L);n.setDesiredConfigVersion(-1L);
        assertNotNull(reason(n));
        n.setAppliedConfigVersion(null);assertNotNull(reason(n));
        n.setDesiredConfigVersion(null);assertNotNull(reason(n));
    }
    @Test void reportDoesNotEchoOperatorDataFromAgent() {
        SelfHostedNode n=node();
        n.setLastError("private-synthetic-diagnostic");
        assertNotNull(reason(n));assertFalse(reason(n).contains("private-synthetic-diagnostic"));
        n.setLastError(null);n.setStatus("unknown-synthetic-status");
        assertNotNull(reason(n));assertFalse(reason(n).contains("unknown-synthetic-status"));
    }
}
