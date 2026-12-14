package com.kuocai.cdn.component;

import java.lang.reflect.Method;
import java.sql.*;
import java.util.*;

/**
 * A deployment must provide an independent, exact target. There is no discovery or first-use
 * acceptance. Only direct database privileges count. A partial information schema is never used
 * as evidence that a table is absent. This does not authorize SSH or adoption of existing nodes.
 */
final class SshTrustMetadataTarget {
    private static final int TIMEOUT=5;
    final String schema, uuid, address, principal, user;
    private final String grantee;
    private final int port;

    private SshTrustMetadataTarget(String schema,String uuid,String address,String principal,int port) {
        this.schema=schema;
        this.uuid=uuid;
        this.address=address;
        this.principal=principal;
        this.port=port;
        this.user=principal.substring(0,principal.indexOf('@'));
        this.grantee="'"+user+"'@'"+principal.substring(user.length()+1)+"'";
    }

    static SshTrustMetadataTarget parse(String schema,String uuid,String address,String principal) {
        if(schema==null || !schema.matches("[a-zA-Z0-9_]{1,64}") ||
                uuid==null || !uuid.matches("(?i)[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}") ||
                address==null || !address.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}:[1-9][0-9]{0,4}") ||
                principal==null || !principal.matches("[a-zA-Z0-9_]{1,32}@[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}"))return null;
        int port=Integer.parseInt(address.substring(address.indexOf(':')+1));
        if(port>65535 || address.contains("..") || address.contains(".:") || principal.contains("..") ||
                principal.endsWith(".") || principal.toLowerCase(Locale.ROOT).startsWith("root@"))return null;
        return new SshTrustMetadataTarget(schema,uuid,address,principal,port);
    }
    String jdbcUrl() {
        // One host, one schema, explicit TLS identity verification. No inherited JDBC options.
        return "jdbc:mysql://"+address+"/"+schema+"?sslMode=VERIFY_IDENTITY";
    }
    private static void check(boolean ok) throws SQLException {
        if(!ok)throw new SQLException("SSH trust metadata unavailable");
    }
    private static void timeout(Statement statement) throws SQLException {statement.setQueryTimeout(TIMEOUT);}
    private static void driver(Connection c,String expected) throws Exception {
        // The JDBC driver is a runtime-scope dependency. Refuse unknown wrappers and reconnecting drivers.
        Class<?> type=Class.forName("com.mysql.cj.jdbc.JdbcConnection");
        Object raw=c.unwrap(type);
        check(raw!=null && "com.mysql.cj.jdbc.ConnectionImpl".equals(raw.getClass().getName()));
        check(expected.equals(type.getMethod("getHostPortPair").invoke(raw)));
        Object props=type.getMethod("getPropertySet").invoke(raw);
        Method getter=Class.forName("com.mysql.cj.conf.PropertySet").getMethod("getProperty",String.class);
        Method value=Class.forName("com.mysql.cj.conf.RuntimeProperty").getMethod("getValue");
        check("VERIFY_IDENTITY".equals(String.valueOf(value.invoke(getter.invoke(props,"sslMode")))));
        for(String key:Arrays.asList("autoReconnect","autoReconnectForPools","allowMultiQueries","allowLoadLocalInfile"))
            check(Boolean.FALSE.equals(value.invoke(getter.invoke(props,key))));
    }
    long verify(Connection c,boolean migration) throws Exception {
        check(c!=null && !c.isClosed() && !c.isReadOnly());
        DatabaseMetaData m=c.getMetaData();
        check("MySQL".equals(m.getDatabaseProductName()) && m.getDatabaseMajorVersion()==8 &&
              m.getDatabaseMinorVersion()==0 && m.getDriverMajorVersion()==9 && m.getDriverMinorVersion()==0);
        driver(c,address);
        long connection;
        try(Statement s=c.createStatement()) {
            timeout(s);
            try(ResultSet r=s.executeQuery("SELECT DATABASE(),@@server_uuid,CONNECTION_ID(),CURRENT_USER(),CURRENT_ROLE(),"
                    +"@@port,@@global.partial_revokes,@@global.read_only,@@global.super_read_only")) {
                check(r.next() && schema.equals(r.getString(1)) && uuid.equalsIgnoreCase(r.getString(2)));
                connection=r.getLong(3);
                check(!r.wasNull() && connection>0 && principal.equals(r.getString(4)) && "NONE".equals(r.getString(5)) &&
                      r.getInt(6)==port && !r.wasNull());
                for(int i=7;i<=9;i++)check(!r.getBoolean(i) && !r.wasNull());
                check(!r.next());
            }
            try(ResultSet r=s.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")){
                check(r.next() && "Ssl_cipher".equalsIgnoreCase(r.getString(1)) && r.getString(2)!=null &&
                      !r.getString(2).isEmpty() && !r.next());
            }
        }
        // Do not infer visibility from an empty result or a column-level SELECT grant.
        Set<String> grants=new HashSet<>();
        try(PreparedStatement s=c.prepareStatement(
                "SELECT GRANTEE,TABLE_SCHEMA,PRIVILEGE_TYPE,IS_GRANTABLE FROM INFORMATION_SCHEMA.SCHEMA_PRIVILEGES WHERE GRANTEE=?")) {
            timeout(s);s.setString(1,grantee);
            try(ResultSet r=s.executeQuery()){
                while(r.next()){
                    String db=r.getString(2);
                    String right=r.getString(3);
                    check(grantee.equals(r.getString(1)) && db!=null && right!=null && !"CREATE TEMPORARY TABLES".equals(right));
                    // With partial_revokes disabled, unescaped underscores are wildcard grants.
                    if(!schema.replace("_","\\_").equals(db)) {
                        check(!migration);
                        continue;
                    }
                    check("NO".equals(r.getString(4)) && grants.add(right));
                }
            }
        }
        try(PreparedStatement s=c.prepareStatement("SELECT PRIVILEGE_TYPE FROM INFORMATION_SCHEMA.USER_PRIVILEGES WHERE GRANTEE=?")) {
            timeout(s);s.setString(1,grantee);
            try(ResultSet r=s.executeQuery()){while(r.next())check("USAGE".equals(r.getString(1)));}
        }
        check(grants.contains("SELECT"));
        if(migration) {
            check(grants.size()==2 && grants.contains("CREATE"));
            // A one-shot migration principal must not also have table or column overrides.
            for(String view:Arrays.asList("TABLE_PRIVILEGES","COLUMN_PRIVILEGES")) {
                try(PreparedStatement p=c.prepareStatement(
                        "SELECT 1 FROM INFORMATION_SCHEMA."+view+" WHERE GRANTEE=? LIMIT 1")) {
                    timeout(p);p.setString(1,grantee);
                    try(ResultSet rows=p.executeQuery()) {check(!rows.next());}
                }
            }
        } else check(grants.containsAll(Arrays.asList("INSERT","UPDATE","DELETE")));
        return connection;
    }
    private static void field(Map<String,SshTrustSchemaPolicy.Column> columns,String name,String type,
                              boolean optional) throws SQLException {
        SshTrustSchemaPolicy.Column field=columns.get(name);
        check(field!=null && field.columnType!=null && (optional?"YES":"NO").equals(field.nullable));
        String actual=field.columnType.toLowerCase(Locale.ROOT);
        check(type.equals(actual) || ("tinyint".equals(type) && actual.matches("tinyint\\([0-9]+\\)")));
        int width=type.indexOf('(');
        check((width<0?type:type.substring(0,width)).equalsIgnoreCase(field.type));
    }
    /** The R8 node table is compatible only when fenced writes and heartbeat reads fit as well. */
    private static void fields(String table,Map<String,SshTrustSchemaPolicy.Column> columns) throws SQLException {
        if(SshTrustSchemaPolicy.NODE.equals(table)) {
            field(columns,"enabled","tinyint",false);
            field(columns,"status","varchar(32)",false);
            field(columns,"last_error","varchar(1000)",true);
            field(columns,"last_heartbeat","datetime",true);
            field(columns,"agent_version","varchar(64)",true);
            field(columns,"cache_local_fallback","tinyint",false);
            field(columns,"update_time","datetime",true);
            return;
        }
        for(Map.Entry<String,SshTrustSchemaPolicy.Column> entry:columns.entrySet()) {
            String name=entry.getKey();
            SshTrustSchemaPolicy.Column field=entry.getValue();
            boolean version=SshTrustSchemaPolicy.TRUST.equals(table) && "endpoint_version".equals(name);
            boolean auditId=SshTrustSchemaPolicy.AUDIT.equals(table) && "id".equals(name);
            check(Objects.equals(version?"1":null,field.defaultValue));
            check((auditId?"auto_increment":"").equalsIgnoreCase(field.extra));
        }
    }
    static void projection(Connection c,String table,Map<String,SshTrustSchemaPolicy.Column> columns) throws SQLException {
        check(Arrays.asList(SshTrustSchemaPolicy.NODE,SshTrustSchemaPolicy.TRUST,SshTrustSchemaPolicy.AUDIT).contains(table));
        fields(table,columns);
        // A real SELECT binds this table in the current transaction without fetching any business row.
        try(Statement s=c.createStatement()){
            timeout(s);
            try(ResultSet rows=s.executeQuery("SELECT * FROM "+table+" WHERE 1=0")){
                ResultSetMetaData meta=rows.getMetaData();
                check(meta.getColumnCount()==columns.size() && !rows.next());
                int i=1;
                for(Map.Entry<String,SshTrustSchemaPolicy.Column> entry:columns.entrySet()){
                    String extra=entry.getValue().extra;
                    check(entry.getKey().equals(meta.getColumnName(i++)) && extra!=null);
                    String normalized=extra.toLowerCase(Locale.ROOT);
                    check(!normalized.contains("invisible") && !normalized.contains("virtual generated")
                            && !normalized.contains("stored generated"));
                }
            }
        }
    }
}
