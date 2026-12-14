package com.kuocai.cdn.service;

import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.util.JedisUtil;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import static org.junit.jupiter.api.Assertions.*;

/** Account editing on the edition's real MyBatis mappings. Only the cache is a private fixture. */
public class ProfileIdentityTest {
    static final class Fixture implements AutoCloseable {
        final AccountDatabase db = new AccountDatabase();
        final JedisPool previous = (JedisPool) ReflectionTestUtils.getField(JedisUtil.class, "jedisPool");
        final AtomicInteger invalidations = new AtomicInteger();
        final String code = UUID.randomUUID().toString();
        String key;
        final JedisPool cache = new JedisPool() {
            @Override public Jedis getResource() {
                return new Jedis() {
                    @Override public Long del(byte[] k) {
                        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                        assertTrue(new String(k, StandardCharsets.UTF_8).startsWith("user:"));
                        invalidations.incrementAndGet();
                        return 1L;
                    }
                    @Override public String get(String k) { return k.equals(key) ? code : null; }
                    @Override public void close() {}
                };
            }
        };
        Fixture() throws Exception { new JedisUtil().setJedisPool(cache); }
        long create(String name) throws Exception {
            String password = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            assertTrue(db.users.addUser(name, password, name + "@example.invalid", null, null, null,
                    null, 2L, null, null, null, null, 0));
            return db.sql.queryForObject("SELECT id FROM sys_user WHERE user_name=?", Long.class, name);
        }
        void verify(long id, String name) {
            assertEquals(name, db.users.queryById(id).getUserName());
            assertEquals(name, db.accounts.getSysUserAccountByUserId(id).getUserName());
        }
        void rename(long id, String name) throws Exception {
            db.users.updateBaseInfo(id, name, "https://account.example.invalid/", 1);
        }
        void admin(long id, String name, String email) throws Exception {
            assertTrue(db.users.updateUser(id,name,null,email,null,null,null,null,2L,null,
                    "1",null,null,0,null));
        }
        @Override public void close() throws Exception {
            new JedisUtil().setJedisPool(previous);
            cache.close();
            db.close();
        }
    }

    @Test public void renameChangesBothLabelsWithoutTouchingAmounts() throws Exception {
        try (Fixture f=new Fixture()) {
            long id=f.create("profile");
            f.db.sql.update("UPDATE sys_user_account SET account_balance=3.52,amass_recharge=9.13,bonus=1.35,status=7 WHERE user_id=?",id);
            f.rename(id,"资料一");
            f.verify(id,"资料一");
            assertEquals(1, f.db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account WHERE user_id=? AND "
                    +"account_balance=3.52 AND amass_recharge=9.13 AND bonus=1.35 AND status=7",Integer.class,id).intValue());
            assertEquals(1,f.invalidations.get());
        }
    }

    @Test public void rejectedRenameDoesNotChangeOtherFieldsOrCache() throws Exception {
        try (Fixture f=new Fixture()) {
            long a=f.create("one"), b=f.create("two");
            assertThrows(BusinessException.class,()->f.rename(a,"two"));
            f.verify(a,"one");f.verify(b,"two");
            assertNull(f.db.users.queryById(a).getMyWebsite());
            assertEquals(0,f.invalidations.get());
        }
    }

    @Test public void linkedWriteFailureRollsBackAndAllowsRetry() throws Exception {
        try (Fixture f=new Fixture()) {
            long id=f.create("before");
            f.db.rejectAccountWrites();
            assertThrows(DataAccessException.class,()->f.rename(id,"qa013retry"));
            f.verify(id,"before");
            assertNull(f.db.users.queryById(id).getMyWebsite());
            assertEquals(0,f.invalidations.get());
            f.db.allowAccountWrites();
            f.rename(id,"qa013retry");
            f.verify(id,"qa013retry");
        }
    }

    @Test public void ambiguousOrMissingAccountCannotReceiveRename() throws Exception {
        try (Fixture f=new Fixture()) {
            long id=f.create("before");
            f.db.sql.update("INSERT INTO sys_user_account (id,user_id,user_name) VALUES(1,?,'other')",id);
            assertThrows(DataAccessException.class,()->f.rename(id,"after"));
            assertEquals("before",f.db.users.queryById(id).getUserName());
            f.db.sql.update("DELETE FROM sys_user_account WHERE user_id=?",id);
            assertThrows(DataAccessException.class,()->f.rename(id,"after"));
            assertEquals("before",f.db.users.queryById(id).getUserName());
            assertEquals(0,f.invalidations.get());
        }
    }

    @Test public void unchangedIdentityIsAllowedButAnotherUsersEmailIsNot() throws Exception {
        try (Fixture f=new Fixture()) {
            long a=f.create("one"),b=f.create("two");
            f.rename(a,"one");
            assertThrows(BusinessException.class,()->f.admin(a,"third","two@example.invalid"));
            f.verify(a,"one");f.verify(b,"two");
            SysUser first=f.db.users.queryById(a);
            f.admin(a,"third","one@example.invalid");
            f.verify(a,"third");
            assertEquals(first.getUserPwd(),f.db.users.queryById(a).getUserPwd());
            assertEquals(first.getEmail(),f.db.users.queryById(a).getEmail());
        }
    }

    @Test public void contactVerificationStillRequiresItsOwnCodeAndRechecksUniqueness() throws Exception {
        try (Fixture f=new Fixture()) {
            long a=f.create("one"),b=f.create("two");
            String email="two@example.invalid", phone="13800000006";
            f.key=a+":"+email;
            assertThrows(BusinessException.class,()->f.db.users.updateEmailVerify(a,email,"wrong"));
            assertThrows(BusinessException.class,()->f.db.users.updateEmailVerify(a,email,f.code));
            assertEquals("one@example.invalid",f.db.users.queryById(a).getEmail());
            f.key=b+":"+phone;
            assertTrue(f.db.users.updatePhoneVerify(b,phone,f.code));
            f.key=a+":"+phone;
            assertThrows(BusinessException.class,()->f.db.users.updatePhoneVerify(a,phone,f.code));
            assertNull(f.db.users.queryById(a).getPhone());
            assertEquals(1,f.invalidations.get());
        }
    }

    @Test public void sameRoleNameAndLoginAliasFollowEditionRules() throws Exception {
        try (Fixture f=new Fixture()) {
            long a=f.create("one"),b=f.create("two");
            f.rename(a,"two@example.invalid");
            f.verify(a,"two@example.invalid");
            assertEquals(b,f.db.users.queryByAccount("two@example.invalid",2L).get(0).getId().longValue());
            f.verify(b,"two");
        }
    }

    @Test public void noImplicitCreateAndNoUnboundedProfileText() throws Exception {
        try (Fixture f=new Fixture()) {
            long id=f.create("before");
            String wide=String.join("",java.util.Collections.nCopies(256,"x"));
            assertThrows(BusinessException.class,()->f.rename(0,"other"));
            assertThrows(BusinessException.class,()->f.rename(7,"other"));
            assertThrows(BusinessException.class,()->f.rename(id,"  "));
            assertThrows(BusinessException.class,()->f.rename(id,wide));
            assertThrows(BusinessException.class,()->f.db.users.updateBaseInfo(id,"new",wide,0));
            f.verify(id,"before");
            assertEquals(1,f.db.sql.queryForObject("SELECT COUNT(*) FROM sys_user",Integer.class).intValue());
            assertEquals(0,f.invalidations.get());
        }
    }

    @Test public void simultaneousProfileChangesHaveOneWinner() throws Exception {
        try (Fixture f=new Fixture()) {
            long a=f.create("one"),b=f.create("two");
            ExecutorService workers=Executors.newFixedThreadPool(2);
            CyclicBarrier start=new CyclicBarrier(2);
            try {
                Future<Boolean> first=workers.submit(()->claim(f,a,start));
                Future<Boolean> second=workers.submit(()->claim(f,b,start));
                boolean left=first.get(12,TimeUnit.SECONDS),right=second.get(12,TimeUnit.SECONDS);
                assertTrue(left!=right);
                f.verify(a,left?"same":"one");f.verify(b,right?"same":"two");
                assertEquals(1,f.invalidations.get());
            } finally {workers.shutdownNow();assertTrue(workers.awaitTermination(5,TimeUnit.SECONDS));}
        }
    }

    private boolean claim(Fixture f,long id,CyclicBarrier start) throws Exception {
        start.await(6,TimeUnit.SECONDS);
        try {f.rename(id,"same");return true;}
        catch(BusinessException rejected){assertEquals("用户名已经注册",rejected.getMessage());return false;}
    }

    @Test public void failedAdminRenamePreservesExistingProfileAndLevel() throws Exception {
        try (Fixture f=new Fixture()) {
            long id=f.create("before");
            f.db.sql.update("UPDATE sys_user SET agent_level_id=11 WHERE id=?",id);
            f.db.rejectAccountWrites();
            assertThrows(DataAccessException.class,()->f.admin(id,"qa013retry","other@example.invalid"));
            f.verify(id,"before");
            assertEquals("before@example.invalid",f.db.users.queryById(id).getEmail());
            assertEquals(11,f.db.sql.queryForObject("SELECT agent_level_id FROM sys_user WHERE id=?",Integer.class,id).intValue());
            assertEquals(0,f.invalidations.get());
        }
    }
}
