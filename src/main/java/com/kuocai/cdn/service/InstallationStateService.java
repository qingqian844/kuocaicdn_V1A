package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSON;
import com.kuocai.cdn.constant.ConfigBizTypeConstants;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.util.PasswordUtils;
import com.kuocai.cdn.vo.InstallationStateVo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;

/** All wizard changes serialize on the persisted installation row. No mutable in-progress snapshot is shared. */
@Service
public class InstallationStateService {
    private static final String KEY = ConfigBizTypeConstants.INSTALLATION_STATE;
    private final JdbcTemplate jdbc;
    // Cache a terminal value only after a committed read outside an application transaction.
    private volatile String committedCompletion;

    public InstallationStateService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static InstallationStateVo parse(String data) {
        InstallationStateVo state;
        try {
            state = JSON.parseObject(data, InstallationStateVo.class);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("初始化记录格式异常");
        }
        if (state == null) throw new IllegalStateException("初始化记录为空");
        state.normalize();
        if (state.getRevision() < 0) throw new IllegalStateException("初始化版本异常");
        if (!InstallationStateVo.PENDING.equals(state.getStatus()) &&
                !InstallationStateVo.COMPLETED.equals(state.getStatus())) {
            throw new IllegalStateException("初始化状态异常");
        }
        return state;
    }

    public InstallationStateVo getState() {
        String terminal = committedCompletion;
        if (terminal != null) return parse(terminal);
        List<String> rows = jdbc.queryForList("SELECT config_content FROM sys_config WHERE biz_type=?", String.class, KEY);
        if (rows.size() > 1) throw new IllegalStateException("初始化记录不唯一");
        // Only an absent row denotes the supported legacy installation without a wizard.
        InstallationStateVo state = rows.isEmpty() ? InstallationStateVo.completed() : parse(rows.get(0));
        if (InstallationStateVo.COMPLETED.equals(state.getStatus()) &&
                !TransactionSynchronizationManager.isActualTransactionActive()) {
            committedCompletion = JSON.toJSONString(state);
        }
        return state;
    }

    public boolean isPending() {
        return committedCompletion == null && InstallationStateVo.PENDING.equals(getState().getStatus());
    }

    private InstallationStateVo lockPending() {
        DataSource source = jdbc.getDataSource();
        if (source == null || !TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(source)) {
            throw new IllegalStateException("初始化写入缺少事务");
        }
        Connection c = DataSourceUtils.getConnection(source);
        try {
            if (c.getAutoCommit() || c.isReadOnly() || !DataSourceUtils.isConnectionTransactional(c, source))
                throw new IllegalStateException("初始化写入事务无效");
        } catch (SQLException ignored) {
            throw new IllegalStateException("初始化事务不可用");
        } finally {
            DataSourceUtils.releaseConnection(c, source);
        }
        List<String> rows = jdbc.queryForList("SELECT config_content FROM sys_config WHERE biz_type=? FOR UPDATE",
                String.class, KEY);
        if (rows.size() != 1) throw new IllegalStateException("缺少唯一的待初始化记录");
        InstallationStateVo state = parse(rows.get(0));
        if (!InstallationStateVo.PENDING.equals(state.getStatus()))
            throw new IllegalStateException("系统已经完成初始化");
        return state;
    }

    private InstallationStateVo write(InstallationStateVo state, Long userId) {
        state.normalize();
        state.setRevision(Math.addExact(state.getRevision(), 1L));
        String snapshot = JSON.toJSONString(state);
        int updated = jdbc.update("UPDATE sys_config SET config_content=?,update_by=? WHERE biz_type=?",
                snapshot, userId == null ? 1L : userId, KEY);
        if (updated != 1) throw new IllegalStateException("初始化记录保存失败");
        return parse(snapshot);
    }

    @Transactional(rollbackFor = Exception.class)
    public InstallationStateVo update(StateUpdater updater, Long userId) {
        InstallationStateVo state = lockPending();
        long initial = state.getRevision();
        updater.update(state);
        if (state.getRevision() != initial) throw new IllegalStateException("初始化版本不得手动修改");
        if (!InstallationStateVo.PENDING.equals(state.getStatus())) throw new IllegalStateException("请通过完成步骤结束初始化");
        return write(state, userId);
    }

    @FunctionalInterface
    public interface ConfigWrite {
        void save() throws BusinessException;
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveWebsite(Long userId, ConfigWrite change) throws BusinessException {
        InstallationStateVo state = lockPending();
        change.save();
        state.setWebsiteConfigured(true);
        state.setCurrentStep(Math.max(state.getCurrentStep(), 6));
        write(state, userId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveModule(Long userId, String module, boolean enabled, String expectedTest, ConfigWrite change)
            throws BusinessException {
        InstallationStateVo state = lockPending();
        String verified = state.getModuleTestHashes().get(module);
        if (enabled && (expectedTest == null || !expectedTest.matches("[a-f0-9]{64}") || !expectedTest.equals(verified))) {
            throw new BusinessException("配置已变化，请重新测试连接后再保存");
        }
        change.save();
        state.getModuleTestHashes().remove(module);
        state.getModules().put(module, enabled);
        state.setCurrentStep(Math.max(state.getCurrentStep(), 7));
        write(state, userId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void recordProxy(Long userId, String domain, long checkedRevision) {
        InstallationStateVo state = lockPending();
        if (state.getRevision() != checkedRevision || domain == null || domain.trim().isEmpty()
                || !domain.equals(state.getDomain()) || !Boolean.TRUE.equals(state.getDomainVerified())) {
            throw new IllegalStateException("网站配置已变化，请重新验证当前域名");
        }
        state.setProxyConfigured(true);
        state.setCurrentStep(Math.max(state.getCurrentStep(), 5));
        write(state, userId);
    }

    /** Bootstrap must be idempotent even when two application instances start together. */
    @Transactional(rollbackFor = Exception.class)
    public boolean applyBootstrap(Long adminId, String password) {
        InstallationStateVo state = lockPending();
        if (Boolean.TRUE.equals(state.getBootstrapPasswordApplied()) || Boolean.TRUE.equals(state.getAdminConfigured()))
            return false;
        if (adminId == null || password == null || password.trim().isEmpty()) throw new IllegalArgumentException("缺少初始化信息");
        if (jdbc.update("UPDATE sys_user SET user_pwd=?,pwd_salt=NULL WHERE id=? AND role_id=1",
                PasswordUtils.hash(password), adminId) != 1) throw new IllegalStateException("管理员初始化未完成");
        state.setBootstrapPasswordApplied(true);
        write(state, adminId);
        return true;
    }

    private static boolean loginEmail(String value) {
        return value != null && value.length() <= 254 && value.indexOf('@') <= 64
                && value.matches("[A-Za-z0-9_+%'-]+(?:\\.[A-Za-z0-9_+%'-]+)*@"
                + "(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}");
    }

    // Same identifiers, role and database collation as SysUserService.queryByAccount.
    private void requireUniqueAdminLogin(Long id, String login) throws BusinessException {
        List<Long> conflict = jdbc.queryForList("SELECT id FROM sys_user WHERE role_id=1 AND id<>? "
                + "AND (email=? OR phone=?) FOR UPDATE", Long.class, id, login, login);
        if (!conflict.isEmpty()) throw new BusinessException("该登录账号已被其他管理员使用");
    }

    /** The caller has already checked the submitted password. Compare the exact verifier again inside the lock. */
    @Transactional(rollbackFor = Exception.class)
    public void configureAdmin(Long adminId, String verifiedHash, String name, String email, String password)
            throws BusinessException {
        InstallationStateVo state = lockPending();
        List<String[]> account = jdbc.query("SELECT user_pwd,email,phone FROM sys_user WHERE id=? AND role_id=1 FOR UPDATE",
                (rs, row) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, adminId);
        if (account.size() != 1 || account.get(0)[0] == null || !PasswordUtils.isBcryptHash(verifiedHash) ||
                !MessageDigest.isEqual(account.get(0)[0].getBytes(StandardCharsets.UTF_8),
                        verifiedHash.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException("管理员信息已变化，请重新登录");
        }
        if (name == null || name.trim().length() < 2 || name.length() > 255 || name.matches("(?s).*\\p{Cntrl}.*")) {
            throw new BusinessException("管理员名称无效");
        }
        // Check the submitted bytes before hashing. Never silently shorten a password in either form.
        if (password == null || password.length() > 72 || password.codePointCount(0, password.length()) < 10
                || password.getBytes(StandardCharsets.UTF_8).length > 72
                || !StandardCharsets.UTF_8.newEncoder().canEncode(password) || password.matches("(?s).*\\p{Cntrl}.*")
                || !password.matches(".*[A-Za-z].*") || !password.matches(".*[0-9].*")) {
            throw new BusinessException("新密码至少 10 个字符，包含英文字母和数字，UTF-8 编码后最多 72 字节");
        }
        // A blank field on a fresh or reloaded wizard keeps the current mailbox.
        boolean supplied = email != null && !email.trim().isEmpty();
        email = supplied ? email.trim() : account.get(0)[1];
        if (supplied && !loginEmail(email)) throw new BusinessException("管理员邮箱格式不正确");
        String phone = account.get(0)[2];
        if (loginEmail(email)) {
            requireUniqueAdminLogin(adminId, email);
        } else if (phone != null && phone.matches("1[3-9][0-9]{9}")) {
            requireUniqueAdminLogin(adminId, phone);
        } else {
            throw new BusinessException("当前没有可用的登录邮箱或手机号，请填写管理员邮箱");
        }
        List<Long> linked = jdbc.queryForList("SELECT id FROM sys_user_account WHERE user_id=? FOR UPDATE", Long.class, adminId);
        if (linked.size() != 1 || linked.get(0) == null) throw new BusinessException("管理员关联账户异常");
        String hash = PasswordUtils.hash(password);
        if (jdbc.update("UPDATE sys_user SET user_name=?,email=?,user_pwd=?,pwd_salt=NULL WHERE id=? AND role_id=1",
                name, email, hash, adminId) != 1) throw new IllegalStateException("管理员资料未保存");
        jdbc.update("UPDATE sys_user_account SET user_name=? WHERE id=? AND user_id=?", name, linked.get(0), adminId);
        if (!Objects.equals(name, jdbc.queryForObject("SELECT user_name FROM sys_user_account WHERE id=? AND user_id=?",
                String.class, linked.get(0), adminId))) throw new IllegalStateException("管理员账户未同步");
        state.setBootstrapPasswordApplied(true);
        state.setAdminConfigured(true);
        state.setCurrentStep(Math.max(state.getCurrentStep(), 3));
        write(state, adminId);
    }

    @Transactional(rollbackFor = Exception.class)
    public InstallationStateVo complete(Long userId, String checkedDomain, long checkedRevision) {
        InstallationStateVo state = lockPending();
        if (state.getRevision() != checkedRevision || checkedDomain == null || checkedDomain.trim().isEmpty()
                || !checkedDomain.equals(state.getDomain())) {
            throw new IllegalStateException("初始化资料已变化，请重新核对当前站点");
        }
        if (!Boolean.TRUE.equals(state.getAdminConfigured())
                || !Boolean.TRUE.equals(state.getDomainVerified())
                || !Boolean.TRUE.equals(state.getProxyConfigured())
                || !Boolean.TRUE.equals(state.getWebsiteConfigured())) {
            throw new IllegalStateException("管理员、域名、HTTPS 和网站基础配置尚未全部完成");
        }
        state.getModuleTestHashes().clear();
        state.setStatus(InstallationStateVo.COMPLETED);
        state.setCurrentStep(8);
        state.setCompletedAt(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        return write(state, userId);
    }

    @FunctionalInterface
    public interface StateUpdater {
        void update(InstallationStateVo state);
    }
}
