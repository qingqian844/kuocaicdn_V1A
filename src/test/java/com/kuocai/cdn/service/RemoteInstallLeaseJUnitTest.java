package com.kuocai.cdn.service;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import org.junit.jupiter.api.Test;
/** Real target shell/SFTP execution is tested separately; this is Mockito and source order only. */
public class RemoteInstallLeaseJUnitTest {
 @Test void stagedLockProtocolFixture() throws Exception {
  Path base=Paths.get(System.getProperty("user.dir"));
  Path fixture=base.resolve("target/remote-install-fixture");
  Path javaDir=fixture.resolve("src/main/java/com/kuocai/cdn/service");
  Path resourceDir=fixture.resolve("src/main/resources/self-hosted");
  Files.createDirectories(javaDir);Files.createDirectories(resourceDir);
  Files.copy(base.resolve("src/main/java/com/kuocai/cdn/service/SelfHostedNodeInstallService.java"),javaDir.resolve("SelfHostedNodeInstallService.java"),StandardCopyOption.REPLACE_EXISTING);
  Files.copy(base.resolve("src/main/resources/self-hosted/kuocai-install-lock.sh"),resourceDir.resolve("kuocai-install-lock.sh"),StandardCopyOption.REPLACE_EXISTING);
  RemoteInstallLeaseTest.main(new String[]{fixture.toString()});
 }
}