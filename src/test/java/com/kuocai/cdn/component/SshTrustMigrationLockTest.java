package com.kuocai.cdn.component;

import java.lang.reflect.*;
import java.sql.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Fake JDBC protocol tests; not a real MySQL lock test. */
public final class SshTrustMigrationLockTest {
    static final String UUID="12345678-1234-1234-1234-123456789abc";
    static final AtomicLong OWNER=new AtomicLong(0);
    static int passed;
    interface Checked {void run() throws Exception;}
    static void test(String name,Checked t)throws Exception{OWNER.set(0);t.run();passed++;System.out.println("PASS "+name);}
    static void check(boolean v){if(!v)throw new AssertionError();}
    static void reject(Checked t)throws Exception{try{t.run();throw new AssertionError("expected denial");}catch(IllegalStateException e){check("SSH trust V001 migration unavailable".equals(e.getMessage()));check(e.getCause()==null);}}
    static final class Fake {
        final long id;String db="test_db",uuid=UUID;int acquired, released,workCalls,createCount,timeoutSet,closed,opened;
        Long forcedGet=null,forcedRelease=null;boolean returnNullGet,returnNullRelease,failGet,failRelease,changeId,wrongOwner;
        Fake(long id){this.id=id;}
        Object proxy(Class<?> c,InvocationHandler h){return Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{c},h);}
        ResultSet result(Object... values){return (ResultSet)proxy(ResultSet.class,new InvocationHandler(){int step;boolean wasNull;public Object invoke(Object o,Method m,Object[] args){switch(m.getName()){
            case "next":return step++==0; case "getString":Object x=values[(Integer)args[0]-1];wasNull=x==null;return x==null?null:x.toString();
            case "getLong":Object y=values[(Integer)args[0]-1];wasNull=y==null;return y==null?0L:((Number)y).longValue();
            case "wasNull":return wasNull;case "close":return null;default:return null;}}});}
        Connection connection(){return (Connection)proxy(Connection.class,(o,m,args)->{
            if(m.getName().equals("createStatement")){createCount++;return proxy(Statement.class,(x,sm,sa)->{
                switch(sm.getName()){case "setQueryTimeout":check(((Integer)sa[0])==5);timeoutSet++;return null;
                case "executeQuery":check("SELECT DATABASE(), @@server_uuid, CONNECTION_ID()".equals(sa[0]));return result(db,uuid,changeId?id+1:id);
                case "close":return null;default:return null;}});}
            if(m.getName().equals("prepareStatement")){String sql=(String)args[0];return proxy(PreparedStatement.class,(x,sm,sa)->{
                switch(sm.getName()){
                case "setQueryTimeout":check(((Integer)sa[0])==5);timeoutSet++;return null;case "setString":check(((String)sa[1]).length()<=64);return null;
                case "executeQuery":
                  if(sql.equals("SELECT GET_LOCK(?,2)")){acquired++;if(failGet)throw new SQLException("synthetic secret");if(returnNullGet)return result((Object)null);long v=forcedGet!=null?forcedGet:(OWNER.compareAndSet(0,id)?1:0);return result(v);}
                  if(sql.equals("SELECT IS_USED_LOCK(?)"))return result(wrongOwner?id+1:OWNER.get()==0?null:OWNER.get());
                  if(sql.equals("SELECT RELEASE_LOCK(?)")){released++;if(failRelease)throw new SQLException("synthetic secret");if(returnNullRelease)return result((Object)null);long v=forcedRelease!=null?forcedRelease:(OWNER.compareAndSet(id,0)?1:0);return result(v);}
                  throw new SQLException("unexpected SQL");
                case "close":return null;default:return null;}});}
            if(m.getName().equals("getMetaData"))return proxy(DatabaseMetaData.class,(x,mm,aa)->mm.getName().equals("getDatabaseProductName")?"MySQL":null);
            if(m.getName().equals("close")){closed++;return null;}
            if(m.getName().equals("isClosed"))return false;
            return null;});}
        void run(SshTrustMigrationLock.CheckedWork work){SshTrustMigrationLock.run(connection(),"test_db",UUID,work);}
        Driver driver(){return new Driver(){
            public boolean acceptsURL(String url){return url.startsWith("jdbc:mysql://synthetic.invalid/");}
            public Connection connect(String url,java.util.Properties props){if(!acceptsURL(url))return null;opened++;check("false".equals(props.getProperty("autoReconnect")));check("false".equals(props.getProperty("autoReconnectForPools")));return connection();}
            public DriverPropertyInfo[] getPropertyInfo(String u,java.util.Properties p){return new DriverPropertyInfo[0];}
            public int getMajorVersion(){return 1;} public int getMinorVersion(){return 0;} public boolean jdbcCompliant(){return false;}
            public java.util.logging.Logger getParentLogger(){return java.util.logging.Logger.getGlobal();}
        };}
        org.springframework.jdbc.datasource.DriverManagerDataSource dataSource(){org.springframework.jdbc.datasource.DriverManagerDataSource ds=new org.springframework.jdbc.datasource.DriverManagerDataSource();ds.setUrl("jdbc:mysql://synthetic.invalid/test_db");return ds;}

    }
    public static void main(String[] args)throws Exception{
        test("missing uuid rejected before SQL",()->{Fake f=new Fake(1);reject(()->SshTrustMigrationLock.run(f.connection(),"test_db",null,g->{throw new AssertionError();}));check(f.acquired==0);});
        test("wrong database blocks before lock",()->{Fake f=new Fake(1);f.db="wrong";reject(()->f.run(g->{throw new AssertionError();}));check(f.acquired==0);});
        test("wrong server uuid blocks before lock",()->{Fake f=new Fake(1);f.uuid="aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";reject(()->f.run(g->{throw new AssertionError();}));check(f.acquired==0);});
        test("GET_LOCK timeout zero blocks work",()->{Fake f=new Fake(1);f.forcedGet=0L;reject(()->f.run(g->{throw new AssertionError();}));check(f.acquired==1&&f.released==0);});
        test("GET_LOCK null blocks work",()->{Fake f=new Fake(1);f.returnNullGet=true;reject(()->f.run(g->{throw new AssertionError();}));check(f.released==0);});
        test("GET_LOCK exception is sanitized",()->{Fake f=new Fake(1);f.failGet=true;reject(()->f.run(g->{throw new AssertionError();}));});
        test("lock ownership verified and released",()->{Fake f=new Fake(7);f.run(g->{f.workCalls++;g.check();});check(f.workCalls==1&&f.acquired==1&&f.released==1&&OWNER.get()==0&&f.timeoutSet>0);});
        test("unexpected owner blocks work and releases",()->{Fake f=new Fake(1);f.wrongOwner=true;reject(()->f.run(g->{throw new AssertionError();}));check(f.released==1);});
        test("DDL error releases and remains sanitized",()->{Fake f=new Fake(1);reject(()->f.run(g->{throw new SQLException("synthetic secret");}));check(f.released==1&&OWNER.get()==0);});
        test("release 0 fails closed",()->{Fake f=new Fake(1);f.forcedRelease=0L;reject(()->f.run(g->{}));check(f.released==1);});
        test("release null fails closed",()->{Fake f=new Fake(1);f.returnNullRelease=true;reject(()->f.run(g->{}));check(f.released==1);});
        test("release exception is sanitized",()->{Fake f=new Fake(1);f.failRelease=true;reject(()->f.run(g->{}));check(f.released==1);});
        test("connection identity changes mid-operation fail",()->{Fake f=new Fake(1);reject(()->f.run(g->{f.changeId=true;g.check();}));check(f.released==1);});
        test("server UUID changes mid-operation fail",()->{Fake f=new Fake(1);reject(()->f.run(g->{f.uuid="aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";g.check();}));check(f.released==1);});
        test("visibility hold rejects credential-bearing URL before connection",()->{Fake f=new Fake(1);Driver d=f.driver();DriverManager.registerDriver(d);try{org.springframework.jdbc.datasource.DriverManagerDataSource ds=f.dataSource();ds.setUrl("jdbc:mysql://synthetic.invalid/test_db?password=syntheticsecret");reject(()->SshTrustSchemaReadiness.migrateSynchronously(ds,"test_db",UUID));check(f.opened==0);}finally{DriverManager.deregisterDriver(d);}});
        test("visibility hold rejects auto reconnect URL before connection",()->{Fake f=new Fake(1);Driver d=f.driver();DriverManager.registerDriver(d);try{org.springframework.jdbc.datasource.DriverManagerDataSource ds=f.dataSource();ds.setUrl("jdbc:mysql://synthetic.invalid/test_db?autoReconnect=true");reject(()->SshTrustSchemaReadiness.migrateSynchronously(ds,"test_db",UUID));check(f.opened==0);}finally{DriverManager.deregisterDriver(d);}});
        test("visibility hold rejects multi-host URL before connection",()->{Fake f=new Fake(1);Driver d=f.driver();DriverManager.registerDriver(d);try{org.springframework.jdbc.datasource.DriverManagerDataSource ds=f.dataSource();ds.setUrl("jdbc:mysql://synthetic.invalid,other.invalid/test_db");reject(()->SshTrustSchemaReadiness.migrateSynchronously(ds,"test_db",UUID));check(f.opened==0);}finally{DriverManager.deregisterDriver(d);}});
        test("visibility hold refuses public path before connection",()->{Fake f=new Fake(1);f.db="wrong";Driver d=f.driver();DriverManager.registerDriver(d);try{reject(()->SshTrustSchemaReadiness.migrateSynchronously(f.dataSource(),"test_db",UUID));check(f.opened==0&&f.closed==0&&f.acquired==0);}finally{DriverManager.deregisterDriver(d);}});
        test("visibility hold rejects unavailable lock fixture before connection",()->{Fake f=new Fake(1);f.forcedGet=0L;Driver d=f.driver();DriverManager.registerDriver(d);try{reject(()->SshTrustSchemaReadiness.migrateSynchronously(f.dataSource(),"test_db",UUID));check(f.opened==0&&f.closed==0&&f.acquired==0&&f.released==0);}finally{DriverManager.deregisterDriver(d);}});
        test("visibility hold rejects GET_LOCK exception fixture before connection",()->{Fake f=new Fake(1);f.failGet=true;Driver d=f.driver();DriverManager.registerDriver(d);try{reject(()->SshTrustSchemaReadiness.migrateSynchronously(f.dataSource(),"test_db",UUID));check(f.opened==0&&f.closed==0&&f.acquired==0);}finally{DriverManager.deregisterDriver(d);}});
        test("visibility hold preserves caller datasource across repeated attempts",()->{Fake f=new Fake(1);Driver d=f.driver();DriverManager.registerDriver(d);try{org.springframework.jdbc.datasource.DriverManagerDataSource ds=f.dataSource();java.util.Properties props=new java.util.Properties();props.setProperty("fixture","unchanged");ds.setConnectionProperties(props);reject(()->SshTrustSchemaReadiness.migrateSynchronously(ds,"test_db",UUID));reject(()->SshTrustSchemaReadiness.migrateSynchronously(ds,"test_db",UUID));check(f.opened==0&&f.closed==0&&f.released==0&&ds.getConnectionProperties().getProperty("autoReconnect")==null&&"unchanged".equals(ds.getConnectionProperties().getProperty("fixture")));}finally{DriverManager.deregisterDriver(d);}});
        test("visibility hold rejects metadata failure fixture before connection",()->{Fake f=new Fake(1);Driver d=f.driver();DriverManager.registerDriver(d);try{reject(()->SshTrustSchemaReadiness.migrateSynchronously(f.dataSource(),"test_db",UUID));check(f.opened==0&&f.closed==0&&f.acquired==0&&f.released==0&&OWNER.get()==0);}finally{DriverManager.deregisterDriver(d);}});
        test("concurrent migrator denied while lock held",()->{Fake a=new Fake(1),b=new Fake(2);CountDownLatch entered=new CountDownLatch(1),done=new CountDownLatch(1);AtomicReference<Throwable> error=new AtomicReference<>();
            Thread first=new Thread(()->{try{a.run(g->{entered.countDown();if(!done.await(3,TimeUnit.SECONDS))throw new AssertionError();});}catch(Throwable e){error.set(e);}});first.start();check(entered.await(3,TimeUnit.SECONDS));reject(()->b.run(g->{throw new AssertionError();}));done.countDown();first.join(4000);check(!first.isAlive()&&error.get()==null&&a.released==1);});
        test("runtime visibility hold refuses before connection and DDL",()->{Fake f=new Fake(1);javax.sql.DataSource ds=(javax.sql.DataSource)f.proxy(javax.sql.DataSource.class,(o,m,a)->{if(m.getName().equals("getConnection")){f.opened++;return f.connection();}return null;});SshTrustSchemaReadiness gate=new SshTrustSchemaReadiness(new JdbcTemplate(ds));gate.start();check(f.opened==0);check(!gate.isReady());check(f.opened==0&&f.closed==0&&f.createCount==0&&f.acquired==0);});
        test("runtime H2 unavailable; startup and request do not create tables",()->{JdbcDataSource ds=new JdbcDataSource();ds.setURL("jdbc:h2:mem:runtimecheck;MODE=MySQL;DB_CLOSE_DELAY=-1");JdbcTemplate jdbc=new JdbcTemplate(ds);SshTrustSchemaReadiness gate=new SshTrustSchemaReadiness(jdbc);gate.start();check(!gate.isReady());try{gate.requireReady();throw new AssertionError();}catch(com.kuocai.cdn.exception.BusinessException expected){}check(jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME IN ('SELF_HOSTED_SSH_TRUST','SELF_HOSTED_SSH_RECOVERY_AUDIT')",Integer.class)==0);});
        test("public migration denies pooled or unknown datasource",()->{JdbcDataSource ds=new JdbcDataSource();ds.setURL("jdbc:h2:mem:migration");reject(()->SshTrustSchemaReadiness.migrateSynchronously(ds,"test_db",UUID));});
        System.out.println("PASS total="+passed+"; fake JDBC/H2 only, not real MySQL");
    }
}
