package com.kuocai.cdn.component;

import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.DependsOn;
import com.kuocai.cdn.exception.BusinessException;
import org.springframework.stereotype.Component;
import javax.annotation.PostConstruct;
import javax.sql.DataSource;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Independent V001 initializer. Failure disables SSH features, not application startup. */
@Component
@DependsOn("selfHostedCdnSchemaInitializer")
public final class SshTrustSchemaReadiness implements SshTrustSchemaGate {
    private static final String RESOURCE="/db/ssh-trust/V001__ssh_trust.sql";
    private static final int QUERY_TIMEOUT_SECONDS=5;
    private final DataSource dataSource;
    private final SshTrustMetadataTarget runtimeTarget;

    /** No target is trusted by default, including when a JdbcTemplate is supplied manually. */
    public SshTrustSchemaReadiness(JdbcTemplate jdbcTemplate){this(jdbcTemplate,"","","","");}

    @org.springframework.beans.factory.annotation.Autowired
    public SshTrustSchemaReadiness(JdbcTemplate jdbcTemplate,
            @org.springframework.beans.factory.annotation.Value("${KUOCAI_SSH_TRUST_DATABASE:}") String database,
            @org.springframework.beans.factory.annotation.Value("${KUOCAI_SSH_TRUST_SERVER_UUID:}") String serverUuid,
            @org.springframework.beans.factory.annotation.Value("${KUOCAI_SSH_TRUST_ADDRESS:}") String address,
            @org.springframework.beans.factory.annotation.Value("${KUOCAI_SSH_TRUST_PRINCIPAL:}") String principal) {
        this.dataSource=jdbcTemplate.getDataSource();
        this.runtimeTarget=SshTrustMetadataTarget.parse(database,serverUuid,address,principal);
    }

    /** Startup must never create or change database objects. */
    @PostConstruct public void start() { }

    public static void migrateSynchronously(DataSource source,String database,String serverUuid) {
        migrateConfigured(source,database,serverUuid,System.getenv("KUOCAI_SSH_TRUST_ADDRESS"),
                System.getenv("KUOCAI_SSH_TRUST_MIGRATION_PRINCIPAL"));
    }

    /** Explicit one-shot operation. Do not reuse caller options, defaults or a pooled session. */
    static void migrateConfigured(DataSource source,String database,String serverUuid,String address,String principal) {
        try {
            SshTrustMetadataTarget target=SshTrustMetadataTarget.parse(database,serverUuid,address,principal);
            if(target==null || source==null || source.getClass()!=DriverManagerDataSource.class)
                throw new IllegalArgumentException();
            DriverManagerDataSource direct=(DriverManagerDataSource)source;
            String password=direct.getPassword();
            if(!target.jdbcUrl().equals(direct.getUrl()) || !target.user.equals(direct.getUsername()) ||
               password==null || password.isEmpty() || direct.getConnectionProperties()!=null ||
               direct.getCatalog()!=null || direct.getSchema()!=null)throw new IllegalArgumentException();
            List<String> statements=readStatements();
            Properties props=new Properties();
            props.setProperty("user",target.user);props.setProperty("password",password);
            props.setProperty("autoReconnect","false");props.setProperty("autoReconnectForPools","false");
            props.setProperty("allowMultiQueries","false");props.setProperty("allowLoadLocalInfile","false");
            props.setProperty("connectTimeout","5000");props.setProperty("socketTimeout","10000");
            Driver driver=(Driver)Class.forName("com.mysql.cj.jdbc.Driver").getDeclaredConstructor().newInstance();
            try(Connection c=driver.connect(target.jdbcUrl(),props)) {
                if(c==null || !c.getAutoCommit())throw new IllegalStateException();
                long id=target.verify(c,true);
                SshTrustMigrationLock.run(c,database,serverUuid,guard->{
                    JdbcAccess raw=new JdbcAccess(c);
                    SshTrustSchemaPolicy.Access locked=new SshTrustSchemaPolicy.Access(){
                        private void fence() throws Exception {
                            guard.check();
                            if(target.verify(c,true)!=id)throw new IllegalStateException();
                        }
                        public SshTrustSchemaPolicy.Table read(String name)throws Exception {
                            fence();
                            SshTrustSchemaPolicy.Table table=raw.read(name);
                            fence();
                            return table;
                        }
                        public void create(String sql)throws Exception {
                            fence();
                            if(!statements.contains(sql))throw new IllegalStateException();
                            // MySQL DDL commits independently. Recheck all objects before every addition.
                            SshTrustSchemaPolicy.validateNode(raw.read(SshTrustSchemaPolicy.NODE));
                            for(String name:Arrays.asList(SshTrustSchemaPolicy.TRUST,SshTrustSchemaPolicy.AUDIT)) {
                                SshTrustSchemaPolicy.Table present=raw.read(name);
                                if(present!=null)SshTrustSchemaPolicy.validate(name,present);
                            }
                            fence();raw.create(sql);fence();
                        }
                    };
                    SshTrustSchemaPolicy.initialize(locked,statements);
                });
                if(target.verify(c,true)!=id)throw new IllegalStateException();
            }
        } catch(Exception | LinkageError ignored) {throw new IllegalStateException("SSH trust V001 migration unavailable");}
    }

    /** Use the transaction's own connection. Never cache readiness or perform runtime DDL. */
    public boolean isReady(){
        if(runtimeTarget==null || dataSource==null)return false;
        Connection c=null;
        boolean ok=false;
        try {
            c=DataSourceUtils.getConnection(dataSource);
            long id=runtimeTarget.verify(c,false);
            SshTrustSchemaPolicy.verify(new JdbcAccess(c));
            ok=runtimeTarget.verify(c,false)==id;
        } catch(Exception | LinkageError ignored) {ok=false;}
        finally {try {if(c!=null)DataSourceUtils.releaseConnection(c,dataSource);} catch(Exception ignored){ok=false;}}
        return ok;
    }
    @Override public void requireReady() throws BusinessException {
        if(!isReady())throw new BusinessException("SSH 信任功能暂不可用，请核对数据库目标、连接身份、权限及迁移结果");
    }

    private static List<String> readStatements() throws Exception {
        java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(InputStream in=SshTrustSchemaReadiness.class.getResourceAsStream(RESOURCE)){
            if(in==null)throw new IOException("resource missing");
            byte[] b=new byte[2048];
            int n;
            while((n=in.read(b))!=-1) {
                if(bytes.size()+n>16384)throw new IOException("invalid resource");
                bytes.write(b,0,n);
            }
        }
        byte[] content=bytes.toByteArray();
        StringBuilder sha=new StringBuilder();
        for(byte b:digest.digest(content))sha.append(String.format(Locale.ROOT,"%02x",b&255));
        if(!"b8a5b4f5ffe98b7d00c7710a4d08c81924138fd6bafbb9c1ffa094fe99811ffd".equals(sha.toString()))
            throw new IOException("invalid resource");
        List<String> result=new ArrayList<>();
        for(String s:new String(content,StandardCharsets.UTF_8).split(";"))if(!s.trim().isEmpty())result.add(s.trim());
        if(result.size()!=2)throw new IOException("invalid statement count");
        return Collections.unmodifiableList(result);
    }


    static List<SshTrustEndpointUniqueIndex.Part> readEndpointIndexes(Connection c,String name) throws SQLException {
        List<SshTrustEndpointUniqueIndex.Part> indexes=new ArrayList<>();
        try(PreparedStatement p=c.prepareStatement("SELECT INDEX_NAME,SEQ_IN_INDEX,NON_UNIQUE,COLUMN_NAME,SUB_PART,INDEX_TYPE FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY INDEX_NAME,SEQ_IN_INDEX")) {
            p.setQueryTimeout(QUERY_TIMEOUT_SECONDS);p.setString(1,name);
            try(ResultSet r=p.executeQuery()) {
                while(r.next()) {
                    String index=r.getString(1);int seq=r.getInt(2);if(r.wasNull())throw new SQLException("invalid index metadata");
                    int nonUnique=r.getInt(3);if(r.wasNull())throw new SQLException("invalid index metadata");
                    String column=r.getString(4);Object prefix=r.getObject(5);String indexType=r.getString(6);
                    indexes.add(new SshTrustEndpointUniqueIndex.Part(index,seq,nonUnique,column,prefix==null?null:1L,indexType));
                }
            }
        }
        return indexes;
    }
    private static final class JdbcAccess implements SshTrustSchemaPolicy.Access {
        private final Connection c;
        JdbcAccess(Connection c){this.c=c;}
        private PreparedStatement query(String sql,String name) throws SQLException {
            PreparedStatement p=c.prepareStatement(sql);p.setQueryTimeout(QUERY_TIMEOUT_SECONDS);p.setString(1,name);return p;
        }
        public SshTrustSchemaPolicy.Table read(String name) throws Exception {
            String type,engine;
            try(PreparedStatement p=query("SELECT TABLE_NAME,TABLE_TYPE,ENGINE FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?",name);
                ResultSet r=p.executeQuery()) {
                if(!r.next())return null;
                if(!name.equals(r.getString(1)))throw new SQLException("ambiguous schema");
                type=r.getString(2);engine=r.getString(3);if(r.next())throw new SQLException("ambiguous schema");
            }
            Map<String,SshTrustSchemaPolicy.Column> cols=new LinkedHashMap<>();
            try(PreparedStatement p=query("SELECT COLUMN_NAME,DATA_TYPE,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION",name);
                ResultSet r=p.executeQuery()) {
                while(r.next()){
                    String column=r.getString(1); if(column==null || cols.containsKey(column))throw new SQLException("ambiguous schema");
                    cols.put(column,new SshTrustSchemaPolicy.Column(r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6)));
                }
            }
            SshTrustMetadataTarget.projection(c,name,cols);
            List<String> keys=new ArrayList<>();
            try(PreparedStatement p=query("SELECT COLUMN_NAME,SEQ_IN_INDEX,NON_UNIQUE FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND INDEX_NAME='PRIMARY' ORDER BY SEQ_IN_INDEX",name);
                ResultSet r=p.executeQuery()) {while(r.next()){if(r.getInt(2)!=keys.size()+1||r.getInt(3)!=0)throw new SQLException("invalid primary");keys.add(r.getString(1));}}
            List<SshTrustEndpointUniqueIndex.Part> indexes=SshTrustSchemaPolicy.NODE.equals(name)
                ?readEndpointIndexes(c,name):Collections.emptyList();
            return new SshTrustSchemaPolicy.Table(type,engine,cols,keys,indexes);
        }
        public void create(String sql) throws Exception {try(Statement s=c.createStatement()){s.setQueryTimeout(QUERY_TIMEOUT_SECONDS);s.execute(sql);}}
    }
}
