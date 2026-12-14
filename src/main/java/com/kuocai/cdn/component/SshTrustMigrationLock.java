package com.kuocai.cdn.component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.util.Locale;

/** Connection-scoped MySQL lock. Caller must own and close the physical connection. */
final class SshTrustMigrationLock {
    private static final int QUERY_TIMEOUT_SECONDS=5;
    interface CheckedWork {void run(Guard guard) throws Exception;}
    interface Guard {void check() throws Exception;}
    private static final class Identity {
        final String db,uuid; final long connectionId;
        Identity(String db,String uuid,long connectionId){this.db=db;this.uuid=uuid;this.connectionId=connectionId;}
    }
    private static Identity identity(Connection c) throws SQLException {
        try(Statement s=c.createStatement()){
            s.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try(ResultSet r=s.executeQuery("SELECT DATABASE(), @@server_uuid, CONNECTION_ID()")){
                if(!r.next())throw new SQLException("identity unavailable");
                String db=r.getString(1),uuid=r.getString(2);long id=r.getLong(3);
                if(db==null || uuid==null || r.wasNull() || id<=0 || r.next())throw new SQLException("identity unavailable");
                return new Identity(db,uuid,id);
            }
        }
    }
    private static String lockName(String db) throws Exception {
        byte[] h=MessageDigest.getInstance("SHA-256").digest(db.getBytes(StandardCharsets.UTF_8));
        StringBuilder s=new StringBuilder("kc_ssh_v001_");
        for(int i=0;i<24;i++)s.append(String.format(Locale.ROOT,"%02x",h[i]&255));
        return s.toString();
    }
    private static Long oneNumber(Connection c,String sql,String name) throws SQLException {
        try(PreparedStatement p=c.prepareStatement(sql)){
            p.setQueryTimeout(QUERY_TIMEOUT_SECONDS);p.setString(1,name);
            try(ResultSet r=p.executeQuery()){
                if(!r.next())throw new SQLException("lock response missing");
                long value=r.getLong(1);if(r.wasNull() || r.next())return null;return value;
            }
        }
    }
    private static void verifyOwned(Connection c,Identity expected,String name) throws Exception {
        Identity current=identity(c);
        if(!expected.db.equals(current.db)||!expected.uuid.equalsIgnoreCase(current.uuid)||expected.connectionId!=current.connectionId)
            throw new IllegalStateException("identity changed");
        Long owner=oneNumber(c,"SELECT IS_USED_LOCK(?)",name);
        if(owner==null||owner.longValue()!=expected.connectionId)throw new IllegalStateException("lock unavailable");
    }
    static void run(Connection c,String expectedDb,String expectedUuid,CheckedWork work) {
        boolean ok=false;
        try {
            if(c==null||expectedDb==null||!expectedDb.matches("[A-Za-z0-9_]{1,64}")||expectedUuid==null||
               !expectedUuid.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw new IllegalArgumentException();
            Identity id=identity(c);
            if(!expectedDb.equals(id.db)||!expectedUuid.equalsIgnoreCase(id.uuid))throw new IllegalStateException("identity mismatch");
            String name=lockName(expectedDb);
            Long outcome=oneNumber(c,"SELECT GET_LOCK(?,2)",name);
            if(outcome==null||outcome.longValue()!=1L)throw new IllegalStateException("lock unavailable");
            try {
                Guard guard=()->verifyOwned(c,id,name);
                guard.check();work.run(guard);guard.check();ok=true;
            } finally {
                Long released=oneNumber(c,"SELECT RELEASE_LOCK(?)",name);
                if(released==null||released.longValue()!=1L)ok=false;
            }
        } catch(Exception ignored) {ok=false;}
        if(!ok)throw new IllegalStateException("SSH trust V001 migration unavailable");
    }
}
