package com.kuocai.cdn.service;
import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.exception.BusinessException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
/** Reinstall must not adopt an unverified or unhealthy earlier installation. */
public class ReinstallTokenHoldTest {
 @Test public void existingCredentialRefusedBeforeRemoteOrTokenMutation() throws Exception {
  SelfHostedCdnService cdn=mock(SelfHostedCdnService.class);
  SshHostKeyConnectionService ssh=mock(SshHostKeyConnectionService.class);
  SshHostKeyTrustService trust=mock(SshHostKeyTrustService.class);
  SelfHostedNode node=mock(SelfHostedNode.class);
  when(trust.beginInstallOperation(42L,"fixture-ref")).thenReturn("synthetic-operation");
  when(cdn.getNode(42L)).thenReturn(node);
  when(node.getEnabled()).thenReturn(1);
  when(node.getSshUsername()).thenReturn("root");
  when(node.getAgentTokenHash()).thenReturn("synthetic-existing-hash");
  SelfHostedNodeInstallService installer=new SelfHostedNodeInstallService(cdn,ssh,trust);
  BusinessException e=assertThrows(BusinessException.class,()->installer.install(42L,"https://example.invalid",null,"fixture-ref",11L,"qa-session"));
  assertTrue(e.getMessage().contains("近期在线"));
  verifyNoInteractions(ssh);verify(cdn,never()).issueAgentToken(anyLong(),anyString());
  verify(trust).finishOperation(42L,"synthetic-operation",true);
 }
 public static void main(String[] args)throws Exception{new ReinstallTokenHoldTest().existingCredentialRefusedBeforeRemoteOrTokenMutation();System.out.println("PASS unhealthy existing credential rejected before SSH and token mutation; synthetic Mockito only");}
}