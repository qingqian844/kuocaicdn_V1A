package com.kuocai.cdn.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.kuocai.cdn.component.OssClient;
import com.kuocai.cdn.config.SystemConfig;
import com.kuocai.cdn.dao.OperationLogDao;
import com.kuocai.cdn.dao.SysUserAccountDao;
import com.kuocai.cdn.dao.SysUserDao;
import com.kuocai.cdn.dao.SysRoleDao;
import com.kuocai.cdn.service.base.BaseService;
import com.kuocai.cdn.vo.WebsiteBaseConfigVo;
import org.h2.jdbcx.JdbcDataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.UUID;

/**
 * Disposable SQL slice. H2 by default. A pre-provisioned private MySQL schema is supported by the lab runner.
 * The product owns the transaction. Test queries use separate connections and observe committed state.
 */
public final class AccountDatabase implements AutoCloseable {
    private final WebsiteBaseConfigVo previous = SystemConfig.websiteBaseConfig;
    private final Connection keeper;
    private final Path work;
    public final JdbcTemplate sql;
    public final SysUserService users;
    public final SysUserAccountService accounts;
    public final OperationLogDao audit;
    public final SqlSessionTemplate session;

    final boolean memory;
    redis.clients.jedis.JedisPool privatePool;
    boolean validTtl(String token, Long userId, int expected) {
        try (redis.clients.jedis.Jedis cache = privatePool.getResource()) {
            String key = "token:" + token;
            long seconds = cache.ttl(key);
            return userId.toString().equals(cache.get(key)) && seconds <= expected && seconds > expected - 120;
        }
    }
    boolean loggedOut(String token) {
        try (redis.clients.jedis.Jedis cache = privatePool.getResource()) {
            return cache.ttl("token:"+token) == -2L;
        }
    }

    private static JdbcDataSource isolatedMemory() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:qa013_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL");
        return ds;
    }

    public AccountDatabase() throws Exception {
        this(isolatedMemory());
    }

    AccountDatabase(javax.sql.DataSource ds) throws Exception {
        memory = ds instanceof JdbcDataSource;
        keeper = ds.getConnection();
        work = Files.createTempDirectory("qa013-db");
        sql = new JdbcTemplate(ds);
        if (memory) {
            // Column subset compatible with the R8 empty install and MyBatis-Plus entity projections.
            sql.execute("CREATE TABLE sys_role (id BIGINT PRIMARY KEY,role_code VARCHAR(32),role_name VARCHAR(100),"
                    + "remark VARCHAR(128),create_time TIMESTAMP,update_time TIMESTAMP)");
            sql.execute("INSERT INTO sys_role(id,role_code,role_name) VALUES (1,'admin','管理员'),(2,'user','普通用户')");
            sql.execute("CREATE TABLE sys_user (id BIGINT PRIMARY KEY, role_id BIGINT, flow_price DECIMAL(20,6),"
                    + "virtual_rate DECIMAL(20,6), max_domain_count INT, user_name VARCHAR(255), user_pwd VARCHAR(255),"
                    + "pwd_salt VARCHAR(255), real_name VARCHAR(255), id_card_num VARCHAR(255), my_website VARCHAR(255),"
                    + "phone VARCHAR(255), email VARCHAR(255), img TEXT, status VARCHAR(255), create_time TIMESTAMP DEFAULT NOW(),"
                    + "update_time TIMESTAMP DEFAULT NOW(), last_login_time TIMESTAMP, last_login_ip VARCHAR(255),"
                    + "wechat_open_id VARCHAR(255), qq_open_id VARCHAR(255), weibo_open_id VARCHAR(255), auto_balance INT,"
                    + "route VARCHAR(255), enable_overseas INT, enable_global INT, referrer_id BIGINT, agent_user_id BIGINT,"
                    + "agent_level_id BIGINT)");
            sql.execute("CREATE TABLE sys_user_account (id BIGINT PRIMARY KEY, user_id BIGINT, user_name VARCHAR(255),"
                    + "account_balance DECIMAL(20,6), amass_recharge DECIMAL(20,6), bonus DECIMAL(20,6), status INT,"
                    + "create_time TIMESTAMP DEFAULT NOW(), update_time TIMESTAMP DEFAULT NOW())");
            sql.execute("CREATE TABLE operation_log (id BIGINT PRIMARY KEY, user_id BIGINT, user_name VARCHAR(255),"
                    + "module VARCHAR(255), service VARCHAR(255), op_describe TEXT, request VARCHAR(255), response VARCHAR(255),"
                    + "method VARCHAR(255), url TEXT, ip VARCHAR(255), create_time TIMESTAMP DEFAULT NOW(), deleted VARCHAR(255))");
        }
        MybatisConfiguration config = new MybatisConfiguration();
        config.addMapper(SysUserDao.class);
        config.addMapper(SysUserAccountDao.class);
        config.addMapper(OperationLogDao.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setGlobalConfig(new GlobalConfig().setBanner(false).setDbConfig(new GlobalConfig.DbConfig()));
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        session = new SqlSessionTemplate(factory.getObject());
        audit = session.getMapper(OperationLogDao.class);
        accounts = new SysUserAccountService();
        attach(accounts, SysUserAccountDao.class);
        users = new SysUserService();
        attach(users, SysUserDao.class);
        SysRoleService roles = new SysRoleService();
        attach(roles, SysRoleDao.class);
        ReflectionTestUtils.setField(users, "roleService", roles);
        ReflectionTestUtils.setField(users, "ossClient", new OssClient());
        ReflectionTestUtils.setField(users, "accountService", accounts);
        ReflectionTestUtils.setField(users, "transactionManager", new DataSourceTransactionManager(ds));
        ReflectionTestUtils.setField(users, "operationLogDao", audit);
        SystemConfig.websiteBaseConfig = WebsiteBaseConfigVo.builder().websiteName("QA013")
                .defaultFlowPrice(BigDecimal.ONE).maxDomainCount(10).defaultAvatarImg("/qa013/default.png").build();
    }

    public void attach(BaseService<?> service, Class<?> type) {
        if (!session.getConfiguration().hasMapper(type)) session.getConfiguration().addMapper(type);
        Object mapper = session.getMapper(type);
        // Both BaseService and its subclasses declare a field named dao.
        ReflectionTestUtils.setField(service, BaseService.class, "dao", mapper, null);
        ReflectionTestUtils.setField(service, "dao", mapper);
    }

    public void rejectAccountWrites() {
        sql.execute("ALTER TABLE sys_user_account ADD CONSTRAINT qa013_fail_account CHECK (user_name <> 'qa013retry')");
    }

    public void allowAccountWrites() {
        sql.execute("ALTER TABLE sys_user_account DROP CONSTRAINT qa013_fail_account");
    }

    @Override public void close() throws Exception {
        SystemConfig.websiteBaseConfig = previous;
        keeper.close();
        Files.delete(work);
    }
}
