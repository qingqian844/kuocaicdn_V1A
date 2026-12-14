package com.kuocai.cdn.service;
import com.kuocai.cdn.component.SshTrustSchemaGate;
import com.kuocai.cdn.exception.BusinessException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** H2 transaction/legacy admission fixture, not a MySQL or live deployment test. */
public class SshTrustLegacyAdmissionTest {
 private JdbcTemplate db; private DataSourceTransactionManager manager; private SshHostKeyTrustService service;
 @BeforeEach void setup() throws Exception {
  JdbcDataSource source=new JdbcDataSource();source.setURL("jdbc:h2:mem:"+UUID.randomUUID().toString().replace("-","")+";MODE=MySQL;DB_CLOSE_DELAY=-1");
  db=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
  db.execute("CREATE TABLE self_hosted_node(id BIGINT PRIMARY KEY,host VARCHAR(255),ssh_port INT,ssh_username VARCHAR(128),ssh_password_cipher LONGTEXT)");
  InputStream in=getClass().getResourceAsStream("/db/ssh-trust/V001__ssh_trust.sql");assertNotNull(in);
  StringBuilder sql=new StringBuilder();try(BufferedReader r=new BufferedReader(new InputStreamReader(in,StandardCharsets.UTF_8))){String line;while((line=r.readLine())!=null)sql.append(line).append('\n');}
  for(String statement:sql.toString().split(";"))if(!statement.trim().isEmpty())db.execute(statement);
  SshTrustSchemaGate ready=()->{};service=new SshHostKeyTrustService(db,manager,ready);
 }
 @Test void legacyNodeCannotAutoAcquireTrustOrMutateOriginal(){
  db.update("INSERT INTO self_hosted_node VALUES(1,'legacy.example',22,'root','synthetic-cipher')");
  assertThrows(BusinessException.class,()->service.beginOperation(1));
  assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM self_hosted_ssh_trust",Integer.class));
  assertEquals("legacy.example",db.queryForObject("SELECT host FROM self_hosted_node WHERE id=1",String.class));
  assertEquals("synthetic-cipher",db.queryForObject("SELECT ssh_password_cipher FROM self_hosted_node WHERE id=1",String.class));
 }
 @Test void newlyCreatedNodeAndTrustCommitTogether() throws Exception {
  new TransactionTemplate(manager).execute(s->{db.update("INSERT INTO self_hosted_node VALUES(2,'new.example',22,'root',NULL)");try{service.registerNewNode(2);}catch(Exception e){throw new RuntimeException(e);}return null;});
  assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM self_hosted_ssh_trust WHERE node_id=2",Integer.class));
  String token=service.beginOperation(2);assertNotNull(token);service.finishOperation(2,token,true);
 }
 @Test void failedCreationRollsBackNodeAndTrust(){
  assertThrows(IllegalStateException.class,()->new TransactionTemplate(manager).execute(s->{db.update("INSERT INTO self_hosted_node VALUES(3,'new.example',22,'root',NULL)");try{service.registerNewNode(3);}catch(Exception e){throw new RuntimeException(e);}throw new IllegalStateException("synthetic rollback");}));
  assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM self_hosted_node WHERE id=3",Integer.class));
  assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM self_hosted_ssh_trust WHERE node_id=3",Integer.class));
 }
 @Test void unavailableSchemaGateRejectsBeforeCreatingTrust(){
  db.update("INSERT INTO self_hosted_node VALUES(4,'legacy.example',22,'root',NULL)");
  SshTrustSchemaGate blocked=()->{throw new BusinessException("synthetic not ready");};
  SshHostKeyTrustService refused=new SshHostKeyTrustService(db,manager,blocked);
  assertThrows(BusinessException.class,()->refused.beginOperation(4));
  assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM self_hosted_ssh_trust",Integer.class));
 }
}
