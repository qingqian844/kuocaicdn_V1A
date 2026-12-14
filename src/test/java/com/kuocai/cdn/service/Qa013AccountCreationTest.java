package com.kuocai.cdn.service;

import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.util.JedisUtil;
import org.springframework.test.util.ReflectionTestUtils;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import com.kuocai.cdn.util.PasswordUtils;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** Local persistence regression, independent of browser login or production infrastructure. */
public class Qa013AccountCreationTest {
    private static void add(AccountDatabase db, String name, String secret) throws Exception {
        assertTrue(db.users.addUser(name, secret, name + "@example.invalid", null, null, null, null, 2L,
                null, null, null, null, 0));
    }

    private static void assertComplete(AccountDatabase db, String name, String secret) throws Exception {
        List<SysUser> matches = db.users.queryByAccount(name + "@example.invalid", 2L);
        assertEquals(1, matches.size());
        SysUser user = matches.get(0);
        assertNotNull(user.getId());
        assertEquals(Long.valueOf(2), user.getRoleId());
        assertEquals("/qa013/default.png", user.getImg());
        assertTrue(PasswordUtils.isBcryptHash(user.getUserPwd()));
        assertNull(user.getPwdSalt());
        assertTrue(db.users.checkUserAccountLogin(user, secret));
        assertEquals(1, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account WHERE user_id = ?"
                + " AND user_name = ? AND account_balance = 0 AND amass_recharge = 0",
                Integer.class, user.getId(), name).intValue());
    }

    @Test public void rollsBackOnlyTheFailedCreationAndAllowsCleanRetry() throws Exception {
        String secret = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        try (AccountDatabase db = new AccountDatabase()) {
            add(db, "qa013existing", secret);
            assertComplete(db, "qa013existing", secret);
            db.rejectAccountWrites();
            DataIntegrityViolationException failure = assertThrows(DataIntegrityViolationException.class,
                    () -> add(db, "qa013retry", secret));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("QA013_FAIL_ACCOUNT"));
            assertEquals(0, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account WHERE user_name='qa013retry'",
                    Integer.class).intValue());
            assertComplete(db, "qa013existing", secret);
            assertEquals(0, db.users.queryUserByUserName("qa013retry").size(),
                    "A failed account insert must not leave a login identity behind");
            db.allowAccountWrites();
            add(db, "qa013retry", secret);
            assertComplete(db, "qa013retry", secret);
            assertEquals(2, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class).intValue());
            assertEquals(2, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account", Integer.class).intValue());
        }
    }

    private static void provision(AccountDatabase db, String name, String email, String phone, String id) throws Exception {
        String secret = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        assertTrue(db.users.addUser(name, secret, email, phone, id, null, null, 2L, null, null, null, null, 0));
    }

    private static void rows(AccountDatabase db, int expected) {
        for (String table : new String[]{"sys_user", "sys_user_account"}) {
            assertEquals(expected, db.sql.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class).intValue());
        }
        assertEquals(expected, db.sql.queryForObject("SELECT COUNT(*) FROM sys_user_account a JOIN sys_user u"
                + " ON a.user_id=u.id AND a.user_name=u.user_name", Integer.class).intValue());
    }

    @Test public void eachIdentityFieldIsRecheckedEvenWithoutAnHttpPreflight() throws Exception {
        try (AccountDatabase db = new AccountDatabase()) {
            String email = "first+long.contact@example.invalid";
            provision(db, "first", email, "13800000000", "fixture-id");
            assertThrows(BusinessException.class, () -> provision(db, "first", "free@example.invalid", null, null));
            assertThrows(BusinessException.class, () -> provision(db, "free", email, null, null));
            assertThrows(BusinessException.class, () -> provision(db, "free", null, "13800000000", null));
            assertThrows(BusinessException.class, () -> provision(db, "free", null, "13800000001", "fixture-id"));
            rows(db, 1);
            provision(db, "phoneOnly", "", "13800000001", "");
            provision(db, "another", "", "13800000002", "");
            rows(db, 3);
        }
    }

    private static boolean concurrent(AccountDatabase db, String name, String email, CyclicBarrier start)
            throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            provision(db, name, email, null, null);
            return true;
        } catch (BusinessException expected) {
            assertEquals("邮箱已经注册", expected.getMessage());
            return false;
        }
    }

    @Test public void onlyOneCreationForSharedEmailAndBothForDistinctInputs() throws Exception {
        try (AccountDatabase db = new AccountDatabase()) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CyclicBarrier start = new CyclicBarrier(2);
            try {
                Future<Boolean> a = pool.submit(() -> concurrent(db, "one", "same@example.invalid", start));
                Future<Boolean> b = pool.submit(() -> concurrent(db, "two", "same@example.invalid", start));
                assertNotEquals(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
                rows(db, 1);
                Future<Boolean> c = pool.submit(() -> concurrent(db, "three", "three@example.invalid", start));
                Future<Boolean> d = pool.submit(() -> concurrent(db, "four", "four@example.invalid", start));
                assertTrue(c.get(30, TimeUnit.SECONDS));
                assertTrue(d.get(30, TimeUnit.SECONDS));
                rows(db, 3);
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void registrationSharesTheTransactionAndStillChecksItsOwnCode() throws Exception {
        String email = "self+testing@example.invalid";
        String phone = "13800000003";
        String value = UUID.randomUUID().toString();
        String secret = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        JedisPool previous = (JedisPool) ReflectionTestUtils.getField(JedisUtil.class, "jedisPool");
        // Isolated unit fixture. Nothing is sent to a phone, mailbox or Redis instance.
        try (AccountDatabase db = new AccountDatabase(); JedisPool pool = new JedisPool() {
            @Override public Jedis getResource() {
                return new Jedis() {
                    @Override public String get(String key) {
                        return (key.equals("register:" + email) || key.equals("register:" + phone)) ? value : null;
                    }
                    @Override public void close() {}
                };
            }
        }) {
            new JedisUtil().setJedisPool(pool);
            assertThrows(BusinessException.class,
                    () -> db.users.registerUserByEmail("self", secret, "invalid", email, null));
            rows(db, 0);
            db.rejectAccountWrites();
            assertThrows(DataIntegrityViolationException.class,
                    () -> db.users.registerUserByEmail("qa013retry", secret, value, email, null));
            assertThrows(DataIntegrityViolationException.class,
                    () -> db.users.registerUser("qa013retry", secret, value, phone, null));
            rows(db, 0);
            db.allowAccountWrites();
            assertNotNull(db.users.registerUserByEmail("self", secret, value, email, null).getId());
            provision(db, "adminCreated", null, phone, null);
            assertThrows(BusinessException.class, () -> provision(db, "duplicate", email, null, null));
            assertThrows(BusinessException.class, () -> db.users.registerUser("other", secret, value, phone, null));
            rows(db, 2);
        } finally {
            new JedisUtil().setJedisPool(previous);
        }
    }

    @Test public void usernameOnlyDoesNotTakeAnOpenEditionLoginAlias() throws Exception {
        try (AccountDatabase db = new AccountDatabase()) {
            provision(db, "13800000001", "first@example.invalid", null, null);
            provision(db, "second", null, "13800000001", null);
            rows(db, 2);
            assertEquals(1, db.users.queryByAccount("13800000001", 2L).size());
            assertEquals("second", db.users.queryByAccount("13800000001", 2L).get(0).getUserName());
        }
    }
}
