package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSON;
import com.kuocai.cdn.constant.ConfigBizTypeConstants;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.util.PasswordUtils;
import com.kuocai.cdn.vo.InstallationStateVo;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class InstallationStateServiceTest {
    private static final class Db {
        final JdbcDataSource source = new JdbcDataSource();
        final JdbcTemplate sql;
        final InstallationStateService state;
        final TransactionTemplate tx;
        Db(boolean pending) {
            source.setURL("jdbc:h2:mem:wiz" + UUID.randomUUID().toString().replace("-", "")
                    + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
            sql = new JdbcTemplate(source);
            sql.execute("CREATE TABLE sys_config (biz_type varchar(128) primary key, config_content text, update_by bigint)");
            sql.execute("CREATE TABLE sys_user (id bigint primary key,role_id bigint,user_name varchar(255),email varchar(255),"
                    + "user_pwd varchar(255),pwd_salt varchar(255),phone varchar(255))");
            sql.execute("CREATE TABLE sys_user_account (id bigint primary key,user_id bigint,user_name varchar(255))");
            sql.update("INSERT INTO sys_user VALUES(1,1,'first','first@example.invalid','old','obsolete',NULL)");
            sql.update("INSERT INTO sys_user_account VALUES(1,1,'first')");
            if (pending) sql.update("INSERT INTO sys_config VALUES(?,?,NULL)", ConfigBizTypeConstants.INSTALLATION_STATE,
                    JSON.toJSONString(InstallationStateVo.pending()));
            state = new InstallationStateService(sql);
            tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        }
        void update(InstallationStateService.StateUpdater op) {
            tx.execute(s -> state.update(op,1L));
        }
        String password() { return sql.queryForObject("SELECT user_pwd FROM sys_user WHERE id=1",String.class); }
        void admin(String expected) { admin(expected, "second@example.invalid", "Qa1" + UUID.randomUUID()); }
        void admin(String expected, String mailbox, String fresh) {
            tx.execute(s -> {
                try {state.configureAdmin(1L, expected, "second",mailbox,fresh);}
                catch (BusinessException rejected) {throw new IllegalArgumentException(rejected);}
                return null;
            });
        }
        void ready() {
            update(s -> { s.setAdminConfigured(true);s.setDomain(SITE);s.setDomainVerified(true);
                s.setProxyConfigured(true);s.setWebsiteConfigured(true); });
        }
    }

    @Test void completionIsWrittenInsideTransaction() throws Exception {
        for (String method : new String[]{"applyBootstrap","configureAdmin","update","complete","saveWebsite","saveModule","recordProxy"}) {
            assertTrue(java.util.Arrays.stream(InstallationStateService.class.getMethods()).anyMatch(
                    m -> method.equals(m.getName()) && m.isAnnotationPresent(Transactional.class)));
        }
    }
    @Test void missingStateKeepsExistingInstallationsCompleted() {
        Db d=new Db(false);
        assertFalse(d.state.isPending());
        assertEquals(InstallationStateVo.COMPLETED,d.state.getState().getStatus());
        assertThrows(IllegalStateException.class,() -> d.update(s -> s.setAdminConfigured(false)));
        assertEquals(Integer.valueOf(0),d.sql.queryForObject("SELECT COUNT(*) FROM sys_config",Integer.class));
    }
    @Test void pendingStatePersistsProgressUpdates() {
        Db d=new Db(true);
        d.update(s -> {s.setAdminConfigured(true); s.setCurrentStep(3);});
        assertTrue(d.state.isPending());
        InstallationStateVo persisted=new InstallationStateService(d.sql).getState();
        assertTrue(persisted.getAdminConfigured());
        assertEquals(Integer.valueOf(3),persisted.getCurrentStep());
        assertEquals(Long.valueOf(1L),d.sql.queryForObject("SELECT update_by FROM sys_config",Long.class));
    }
    @Test void changingReturnedObjectsNeverChangesSharedState() {
        Db d=new Db(true);
        InstallationStateVo value=d.state.getState();
        value.setStatus(InstallationStateVo.COMPLETED);
        value.getModules().put("one",true);
        value.getModuleTestHashes().put("other","changed");
        assertTrue(d.state.isPending());
        assertTrue(d.state.getState().getModules().isEmpty());
        assertTrue(d.state.getState().getModuleTestHashes().isEmpty());
    }
    @Test void rejectionAndRollbackCannotPublishPartialProgress() {
        Db d=new Db(true);
        assertThrows(IllegalArgumentException.class,() -> d.update(s -> {
            s.setAdminConfigured(true); s.getModules().put("one",true); throw new IllegalArgumentException();
        }));
        assertFalse(d.state.getState().getAdminConfigured());
        assertTrue(d.state.getState().getModules().isEmpty());
        d.tx.execute(s -> {d.state.update(v -> v.setAdminConfigured(true),1L);s.setRollbackOnly();return null;});
        assertFalse(d.state.getState().getAdminConfigured());
    }
    @Test void rolledBackCompletionDoesNotUnlockWizard() {
        Db d=new Db(true);
        d.ready();
        d.tx.execute(s -> {
            d.state.complete(1L,SITE,d.state.getState().getRevision());
            assertFalse(d.state.isPending());
            s.setRollbackOnly(); return null;
        });
        assertTrue(d.state.isPending());
        assertNull(d.state.getState().getCompletedAt());
        d.tx.execute(s -> d.state.complete(1L,SITE,d.state.getState().getRevision()));
        assertFalse(d.state.isPending());
        InstallationStateVo value=d.state.getState();
        assertEquals(Integer.valueOf(8),value.getCurrentStep());
        value.setStatus("PENDING");
        assertFalse(d.state.isPending());
        assertThrows(IllegalStateException.class,() -> d.update(s -> s.setDomain("changed.invalid")));
    }
    @Test void cannotCompleteWithoutRequiredFactsOrByOrdinaryProgressUpdate() {
        Db d=new Db(true);
        assertThrows(IllegalStateException.class,() -> d.tx.execute(s -> d.state.complete(1L,SITE,d.state.getState().getRevision())));
        assertThrows(IllegalStateException.class,() -> d.update(s -> s.setStatus(InstallationStateVo.COMPLETED)));
        assertTrue(d.state.isPending());
    }
    @Test void malformedStateIsNeverALegacyInstallation() {
        Db d=new Db(true);
        for (String broken:new String[]{"null","{","{\"status\":\"UNSET\"}",""}) {
            d.sql.update("UPDATE sys_config SET config_content=?",broken);
            assertThrows(IllegalStateException.class,d.state::getState);
            assertThrows(IllegalStateException.class,() -> d.update(s -> s.setDomain("changed.invalid")));
        }
    }
    @Test void transactionMustBelongToWizardDataSource() {
        Db d=new Db(true),other=new Db(true);
        assertThrows(IllegalStateException.class,() -> d.state.applyBootstrap(1L,"example-only"));
        assertThrows(IllegalStateException.class,() -> other.tx.execute(s -> d.state.applyBootstrap(1L,"example-only")));
        assertEquals("old",d.password());
    }
    private static Db withAdministrator() {
        Db d = new Db(true);
        d.tx.execute(s -> d.state.applyBootstrap(1L, UUID.randomUUID().toString()));
        return d;
    }

    @Test void emptyMailboxPreservesTheOriginalLogin() {
        Db d=withAdministrator();
        String fresh="Q1" + UUID.randomUUID();
        d.admin(d.password(), "  ", fresh);
        assertEquals("first@example.invalid",d.sql.queryForObject("SELECT email FROM sys_user WHERE id=1",String.class));
        assertTrue(PasswordUtils.matches(fresh,d.password()));
        assertTrue(d.state.getState().getAdminConfigured());
    }

    @Test void setupPasswordMustBeRepresentableWithoutTruncation() {
        Db d=withAdministrator();
        String expected=d.password();
        long revision=d.state.getState().getRevision();
        String boundary="A1" + String.join("",java.util.Collections.nCopies(10,"密码@"));
        assertEquals(72,boundary.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        for (String invalid:new String[]{null,"short1","123456789012","onlyletters","A1\n23456789",boundary+"a",
                "A1\u0000password",new String(new char[100]).replace('\0','1')+"a"}) {
            assertThrows(IllegalArgumentException.class,() -> d.admin(expected,null,invalid));
            assertEquals(expected,d.password());
            assertEquals(revision,d.state.getState().getRevision());
            assertFalse(d.state.getState().getAdminConfigured());
        }
        d.admin(expected,"qa013owner+administrator@example.invalid",boundary);
        assertTrue(PasswordUtils.matches(boundary,d.password()));
        assertEquals("qa013owner+administrator@example.invalid",d.sql.queryForObject("SELECT email FROM sys_user WHERE id=1",String.class));
    }

    @Test void rejectInvalidOrAmbiguousAdministratorContactsBeforeWriting() {
        Db d=withAdministrator();
        String expected=d.password();
        String fresh="Q1" + UUID.randomUUID();
        d.sql.update("INSERT INTO sys_user(id,role_id,user_name,email) VALUES(2,1,'other','taken@example.invalid')");
        for (String invalid:new String[]{"invalid","with space@example.invalid","a@@bad.invalid",
                "a@-bad.invalid","a..b@example.invalid","taken@example.invalid"}) {
            assertThrows(IllegalArgumentException.class,() -> d.admin(expected,invalid,fresh));
            assertEquals(expected,d.password());
            assertEquals("first",d.sql.queryForObject("SELECT user_name FROM sys_user_account WHERE id=1",String.class));
            assertFalse(d.state.getState().getAdminConfigured());
        }
    }

    @Test void openRequiresAUsableMailboxOrBoundPhone() {
        Db d=withAdministrator();
        String expected=d.password();
        String fresh="Q1" + UUID.randomUUID();
        d.sql.update("UPDATE sys_user SET email=NULL,phone=NULL");
        assertThrows(IllegalArgumentException.class,() -> d.admin(expected,null,fresh));
        assertEquals(expected,d.password());
        assertFalse(d.state.getState().getAdminConfigured());
        d.sql.update("UPDATE sys_user SET phone='13900000000'");
        d.admin(expected,null,fresh);
        assertTrue(d.state.getState().getAdminConfigured());
        assertTrue(PasswordUtils.matches(fresh,d.password()));
    }

    @Test void rollbackCannotChangeBootstrapOrAccountAndRetryIsIdempotent() {
        Db d=new Db(true);
        String password=UUID.randomUUID().toString();
        d.tx.execute(s->{assertTrue(d.state.applyBootstrap(1L,password));s.setRollbackOnly();return null;});
        assertEquals("old",d.password());
        assertFalse(d.state.getState().getBootstrapPasswordApplied());
        d.tx.execute(s -> d.state.applyBootstrap(1L,password));
        String first=d.password();
        assertTrue(PasswordUtils.matches(password,first));
        assertFalse(Boolean.TRUE.equals(d.tx.execute(s -> d.state.applyBootstrap(1L,UUID.randomUUID().toString()))));
        assertEquals(first,d.password());
        d.admin(first);
        assertThrows(IllegalArgumentException.class,() -> d.admin(first));
        assertEquals("second",d.sql.queryForObject("SELECT user_name FROM sys_user_account WHERE id=1",String.class));
        assertNull(d.sql.queryForObject("SELECT pwd_salt FROM sys_user WHERE id=1",String.class));
        assertTrue(d.state.getState().getAdminConfigured());
    }
    @Test void ambiguousLinkedAccountIsNeverSelectedArbitrarily() {
        Db d=new Db(true);
        d.tx.execute(s -> d.state.applyBootstrap(1L,UUID.randomUUID().toString()));
        String first=d.password();
        d.sql.update("INSERT INTO sys_user_account VALUES(2,1,'unexpected')");
        assertThrows(IllegalArgumentException.class,() -> d.admin(first));
        assertEquals(first,d.password());
        assertFalse(d.state.getState().getAdminConfigured());
    }
    @Test void independentInstancesCannotLoseEachOthersChanges() throws Exception {
        Db d=new Db(true);
        InstallationStateService other=new InstallationStateService(d.sql);
        assertTrue(other.isPending());
        CountDownLatch start=new CountDownLatch(1);
        ExecutorService workers=Executors.newFixedThreadPool(2);
        try {
            Future<?> first=workers.submit(()->{start.await();d.update(v->v.getModules().put("sms",true));return null;});
            Future<?> second=workers.submit(()->{start.await();d.tx.execute(s->other.update(v->v.getModules().put("mail",true),1L));return null;});
            start.countDown();first.get(12,TimeUnit.SECONDS);second.get(12,TimeUnit.SECONDS);
            assertEquals(2,other.getState().getModules().size());
            assertEquals(d.state.getState().getModules(),other.getState().getModules());
        } finally {start.countDown();workers.shutdownNow();workers.awaitTermination(10,TimeUnit.SECONDS);}
    }

    private static final String PROOF=String.join("",java.util.Collections.nCopies(64,"b"));
    private static final String SITE="wizard.example.invalid";

    private static void atomic(Db d, InstallationStateService.ConfigWrite action) {
        d.tx.execute(tx -> {
            try {action.save();} catch(BusinessException e){throw new IllegalArgumentException(e);}
            return null;
        });
    }

    private static void module(Db d,String proof,InstallationStateService.ConfigWrite action) {
        atomic(d,() -> d.state.saveModule(1L,"email",true,proof,action));
    }

    @Test void encryptedConfigWritesJoinTheOuterTransaction() throws Exception {
        for (String method : new String[]{"saveConfig","savePlainConfig"}) {
            Transactional tx=SysConfigService.class.getMethod(method,Object.class,String.class,Long.class)
                    .getAnnotation(Transactional.class);
            assertNotNull(tx);
            assertEquals(org.springframework.transaction.annotation.Propagation.REQUIRED,tx.propagation());
            assertTrue(java.util.Arrays.asList(tx.rollbackFor()).contains(Exception.class));
        }
    }

    @Test void websiteSaveAndProgressBothRollBackThenRetryExactlyOnce() {
        Db d=new Db(true);
        long revision=d.state.getState().getRevision();
        InstallationStateService.ConfigWrite write=() -> d.sql.update(
                "INSERT INTO sys_config(biz_type,config_content,update_by) VALUES('site','changes',1)");
        d.sql.execute("ALTER TABLE sys_config ADD CONSTRAINT deny_site CHECK (config_content NOT LIKE '%\"websiteConfigured\":true%')");
        assertThrows(org.springframework.dao.DataAccessException.class,() -> atomic(d,() -> d.state.saveWebsite(1L,write)));
        assertEquals(Integer.valueOf(0),d.sql.queryForObject("SELECT COUNT(*) FROM sys_config WHERE biz_type='site'",Integer.class));
        assertFalse(d.state.getState().getWebsiteConfigured());
        assertEquals(revision,d.state.getState().getRevision());
        d.sql.execute("ALTER TABLE sys_config DROP CONSTRAINT deny_site");
        atomic(d,() -> d.state.saveWebsite(1L,write));
        assertEquals("changes",d.sql.queryForObject("SELECT config_content FROM sys_config WHERE biz_type='site'",String.class));
        assertTrue(d.state.getState().getWebsiteConfigured());
        assertEquals(revision+1,d.state.getState().getRevision());
    }

    @Test void rejectedWriteDoesNotAdvanceModuleOrConsumeProof() {
        Db d=new Db(true);
        d.update(s -> s.getModuleTestHashes().put("email",PROOF));
        assertThrows(IllegalArgumentException.class,() -> module(d,PROOF,() -> {
            d.sql.update("INSERT INTO sys_config VALUES('email','test',1)");
            throw new BusinessException("Rejected by configuration service");
        }));
        assertEquals(Integer.valueOf(0),d.sql.queryForObject("SELECT COUNT(*) FROM sys_config WHERE biz_type='email'",Integer.class));
        assertEquals(PROOF,d.state.getState().getModuleTestHashes().get("email"));
        assertTrue(d.state.getState().getModules().isEmpty());
        module(d,PROOF,() -> d.sql.update("INSERT INTO sys_config VALUES('email','retry',1)"));
        assertTrue(d.state.getState().getModules().get("email"));
        assertTrue(d.state.getState().getModuleTestHashes().isEmpty());
    }

    @Test void failedValidationNeverExecutesModuleWrite() {
        Db d=new Db(true);
        assertThrows(IllegalArgumentException.class,() -> module(d,PROOF,() -> fail("unknown test")));
        d.update(s -> s.getModuleTestHashes().put("dns",PROOF));
        assertThrows(IllegalArgumentException.class,() -> module(d,PROOF,() -> fail("other service")));
        d.update(s -> s.getModuleTestHashes().put("email",""));
        assertThrows(IllegalArgumentException.class,() -> module(d,"",() -> fail("missing digest")));
        d.update(s -> s.getModuleTestHashes().put("email",PROOF));
        assertThrows(IllegalArgumentException.class,() -> module(d,PROOF.replace('b','c'),() -> fail("changed config")));
        assertTrue(d.state.getState().getModules().isEmpty());
    }

    @Test void skippingClearsOnlyTheMatchingProof() {
        Db d=new Db(true);
        d.update(s -> {s.getModuleTestHashes().put("email",PROOF);s.getModuleTestHashes().put("dns",PROOF);});
        atomic(d,() -> d.state.saveModule(1L,"email",false,null,() -> {}));
        assertFalse(d.state.getState().getModules().get("email"));
        assertEquals(PROOF,d.state.getState().getModuleTestHashes().get("dns"));
        assertThrows(IllegalArgumentException.class,() -> module(d,PROOF,() -> fail("after skip")));
    }

    @Test void aProofCanBeConsumedOnlyOnceAcrossTwoServices() throws Exception {
        Db d=new Db(true);
        d.update(s -> s.getModuleTestHashes().put("email",PROOF));
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier go=new CyclicBarrier(2);
            Callable<Boolean> task=() -> {
                InstallationStateService app=new InstallationStateService(d.sql);
                go.await(5,TimeUnit.SECONDS);
                try {
                    atomic(d,() -> app.saveModule(1L,"email",true,PROOF,
                        () -> d.sql.update("INSERT INTO sys_config VALUES('email','same proof',1)")));
                    return true;
                } catch(IllegalArgumentException denied) {
                    if (!(denied.getCause() instanceof BusinessException)) throw denied;
                    return false;
                }
            };
            Future<Boolean> a=pool.submit(task),b=pool.submit(task);
            assertNotEquals(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(1),d.sql.queryForObject("SELECT COUNT(*) FROM sys_config WHERE biz_type='email'",Integer.class));
            assertTrue(d.state.getState().getModuleTestHashes().isEmpty());
        } finally {pool.shutdownNow();}
    }

    @Test void staleHttpsCheckCannotValidateAChangedOrReusedName() {
        Db d=new Db(true);
        d.update(s -> {s.setDomain(SITE);s.setDomainVerified(true);s.setProxyConfigured(false);});
        InstallationStateService other=new InstallationStateService(d.sql);
        long checked=other.getState().getRevision();
        d.update(s -> s.setDomain("different.example.invalid"));
        assertThrows(IllegalStateException.class,() -> atomic(d,() -> other.recordProxy(1L,SITE,checked)));
        assertFalse(d.state.getState().getProxyConfigured());
        d.update(s -> s.setDomain(SITE));
        assertThrows(IllegalStateException.class,() -> atomic(d,() -> other.recordProxy(1L,SITE,checked)));
        assertFalse(d.state.getState().getProxyConfigured());
        long latest=d.state.getState().getRevision();
        atomic(d,() -> other.recordProxy(1L,SITE,latest));
        assertTrue(d.state.getState().getProxyConfigured());
    }

    @Test void exactRevisionStillRequiresVerifiedMatchingDomain() {
        Db d=new Db(true);
        d.update(s -> s.setDomain(SITE));
        long first=d.state.getState().getRevision();
        assertThrows(IllegalStateException.class,() -> atomic(d,() -> d.state.recordProxy(1L,SITE,first)));
        d.update(s -> s.setDomainVerified(true));
        long second=d.state.getState().getRevision();
        assertThrows(IllegalStateException.class,() -> atomic(d,() -> d.state.recordProxy(1L,"else.example.invalid",second)));
        assertFalse(d.state.getState().getProxyConfigured());
    }

    @Test void completionRejectsStaleWebsiteChecksAndDropsUnusedTestInfo() {
        Db d=new Db(true);
        d.ready();
        InstallationStateService other=new InstallationStateService(d.sql);
        long before=other.getState().getRevision();
        atomic(d,() -> d.state.saveWebsite(1L,() -> {}));
        assertThrows(IllegalStateException.class,() -> d.tx.execute(s -> other.complete(1L,SITE,before)));
        d.update(s -> s.getModuleTestHashes().put("sms",PROOF));
        long latest=d.state.getState().getRevision();
        assertThrows(IllegalStateException.class,() -> d.tx.execute(s -> other.complete(1L,"else.example.invalid",latest)));
        assertTrue(d.state.isPending());
        d.tx.execute(s -> other.complete(1L,SITE,latest));
        assertFalse(d.state.isPending());
        assertTrue(d.state.getState().getModuleTestHashes().isEmpty());
        assertThrows(IllegalStateException.class,() -> atomic(d,() -> d.state.saveWebsite(1L,() -> fail("closed"))));
        assertThrows(IllegalStateException.class,() -> module(d,PROOF,() -> fail("closed")));
    }

    @Test void invalidManualRevisionChangesNeverTakeEffect() {
        Db d=new Db(true);
        assertEquals(0L,d.state.getState().getRevision());
        assertThrows(IllegalStateException.class,() -> d.update(s -> s.setRevision(100)));
        assertEquals(0L,d.state.getState().getRevision());
        d.sql.update("UPDATE sys_config SET config_content='{\"revision\":-1}'");
        assertThrows(IllegalStateException.class,d.state::getState);
    }

    @Test void websiteAndModuleCallbacksCannotRunInTheWrongTransaction() {
        Db d=new Db(true),other=new Db(true);
        assertThrows(IllegalStateException.class,() -> d.state.saveWebsite(1L,() -> fail("missing transaction")));
        assertThrows(IllegalStateException.class,() -> atomic(other,() -> d.state.saveWebsite(1L,() -> fail("wrong database"))));
        assertThrows(IllegalStateException.class,() -> atomic(other,() -> d.state.saveModule(1L,"email",false,null,() -> fail("wrong database"))));
    }

}
