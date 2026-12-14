package com.kuocai.cdn.component;
import java.util.*;
import java.sql.*;
import java.lang.reflect.*;

/** Synthetic index metadata and JDBC-result adapter tests; no network or MySQL. */
public class SshTrustEndpointUniqueIndexTest {
 static int tests=0;
 static SshTrustEndpointUniqueIndex.Part p(String n,int s,int u,String c,Long prefix,String type){return new SshTrustEndpointUniqueIndex.Part(n,s,u,c,prefix,type);}
 static List<SshTrustEndpointUniqueIndex.Part> ok(){return Arrays.asList(p("any_name",1,0,"host",null,"BTREE"),p("any_name",2,0,"ssh_port",null,"BTREE"));}
 static void accept(String name,List<SshTrustEndpointUniqueIndex.Part> rows){SshTrustEndpointUniqueIndex.require(rows);tests++;System.out.println("PASS "+name);}
 static void reject(String name,List<SshTrustEndpointUniqueIndex.Part> rows){boolean rejected=false;try{SshTrustEndpointUniqueIndex.require(rows);}catch(IllegalStateException e){rejected=true;}if(!rejected)throw new AssertionError(name);tests++;System.out.println("PASS "+name);}
 static Object proxy(Class<?> c,InvocationHandler h){return Proxy.newProxyInstance(c.getClassLoader(),new Class[]{c},h);}
 static List<SshTrustEndpointUniqueIndex.Part> read(Object[][] rows,boolean throwQuery) throws Exception {
  final boolean[] lastNull={false},closed={false},timed={false},bound={false};final int[] pos={-1};
  ResultSet rs=(ResultSet)proxy(ResultSet.class,(o,m,a)->{switch(m.getName()){
   case "next":return ++pos[0]<rows.length;case "getString":{Object v=rows[pos[0]][(int)a[0]-1];lastNull[0]=v==null;return v==null?null:v.toString();}
   case "getInt":{Object v=rows[pos[0]][(int)a[0]-1];lastNull[0]=v==null;return v==null?0:((Number)v).intValue();}
   case "getObject":return rows[pos[0]][(int)a[0]-1];case "wasNull":return lastNull[0];case "close":closed[0]=true;return null;default:throw new UnsupportedOperationException(m.getName());}});
  PreparedStatement ps=(PreparedStatement)proxy(PreparedStatement.class,(o,m,a)->{switch(m.getName()){
   case "setQueryTimeout":timed[0]=((Integer)a[0])==5;return null;case "setString":bound[0]=((Integer)a[0])==1&&"self_hosted_node".equals(a[1]);return null;
   case "executeQuery":if(throwQuery)throw new SQLException("synthetic metadata failure");return rs;case "close":return null;default:throw new UnsupportedOperationException(m.getName());}});
  Connection c=(Connection)proxy(Connection.class,(o,m,a)->{if(m.getName().equals("prepareStatement")){String s=(String)a[0];if(!s.contains("TABLE_SCHEMA=DATABASE()")||!s.contains("TABLE_NAME=?")||s.toLowerCase(Locale.ROOT).contains("alter"))throw new AssertionError("query");return ps;}throw new UnsupportedOperationException(m.getName());});
  List<SshTrustEndpointUniqueIndex.Part> result=SshTrustSchemaReadiness.readEndpointIndexes(c,"self_hosted_node");if(!closed[0]||!timed[0]||!bound[0])throw new AssertionError("jdbc adapter");return result;
 }
 public static void main(String[] args)throws Exception {
  accept("full unique pair with arbitrary index name",ok());
  accept("reversed full unique pair",Arrays.asList(p("x",1,0,"ssh_port",null,"BTREE"),p("x",2,0,"host",null,"BTREE")));
  reject("missing index",Collections.emptyList());reject("null metadata list",null);
  reject("nonunique pair",Arrays.asList(p("x",1,1,"host",null,"BTREE"),p("x",2,1,"ssh_port",null,"BTREE")));
  reject("host prefix index",Arrays.asList(p("x",1,0,"host",12L,"BTREE"),p("x",2,0,"ssh_port",null,"BTREE")));
  reject("extra third column",Arrays.asList(p("x",1,0,"host",null,"BTREE"),p("x",2,0,"ssh_port",null,"BTREE"),p("x",3,0,"id",null,"BTREE")));
  reject("different second column",Arrays.asList(p("x",1,0,"host",null,"BTREE"),p("x",2,0,"id",null,"BTREE")));
  reject("expression column unknown",Arrays.asList(p("x",1,0,null,null,"BTREE"),p("x",2,0,"ssh_port",null,"BTREE")));
  reject("missing index type",Arrays.asList(p("x",1,0,"host",null,null),p("x",2,0,"ssh_port",null,"BTREE")));
  reject("index name collision cannot combine rows",Arrays.asList(p("same",1,0,"host",null,"BTREE"),p("same",1,0,"ssh_port",null,"BTREE")));
  reject("fields from separate indexes cannot combine",Arrays.asList(p("a",1,0,"host",null,"BTREE"),p("b",2,0,"ssh_port",null,"BTREE")));
  reject("inconsistent unique metadata",Arrays.asList(p("x",1,0,"host",null,"BTREE"),p("x",2,1,"ssh_port",null,"BTREE")));
  reject("null index name",Arrays.asList(p(null,1,0,"host",null,"BTREE"),p(null,2,0,"ssh_port",null,"BTREE")));
  accept("unrelated expression index does not hide valid pair",Arrays.asList(p("other",1,1,null,null,"BTREE"),p("x",1,0,"host",null,"BTREE"),p("x",2,0,"ssh_port",null,"BTREE")));
  accept("JDBC index rows parsed and exact query bound",read(new Object[][]{{"x",1,0,"host",null,"BTREE"},{"x",2,0,"ssh_port",null,"BTREE"}},false));
  reject("JDBC prefix parsed",read(new Object[][]{{"x",1,0,"host",8,"BTREE"},{"x",2,0,"ssh_port",null,"BTREE"}},false));
  boolean nullSeq=false;try{read(new Object[][]{{"x",null,0,"host",null,"BTREE"}},false);}catch(SQLException e){nullSeq=true;}if(!nullSeq)throw new AssertionError("null sequence");tests++;System.out.println("PASS null sequence fails read");
  boolean nullUnique=false;try{read(new Object[][]{{"x",1,null,"host",null,"BTREE"}},false);}catch(SQLException e){nullUnique=true;}if(!nullUnique)throw new AssertionError("null unique");tests++;System.out.println("PASS null nonunique fails read");
  boolean sql=false;try{read(new Object[][]{},true);}catch(SQLException e){sql=true;}if(!sql)throw new AssertionError("metadata query failure");tests++;System.out.println("PASS metadata query failure propagates");
  System.out.println("PASS total="+tests+"; synthetic metadata, not real MySQL");
 }
}
