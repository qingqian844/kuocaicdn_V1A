package com.kuocai.cdn.component;

import java.util.*;

/** V001 schema contract. Deliberately independent of the DDL resource. */
final class SshTrustSchemaPolicy {
    static final String NODE = "self_hosted_node";
    static final String TRUST = "self_hosted_ssh_trust";
    static final String AUDIT = "self_hosted_ssh_recovery_audit";
    static final class Column {
        final String type, columnType, nullable, defaultValue, extra;
        Column(String type, String columnType, String nullable, String defaultValue, String extra) {
            this.type=type; this.columnType=columnType; this.nullable=nullable;
            this.defaultValue=defaultValue; this.extra=extra;
        }
    }
    static final class Table {
        final String tableType, engine;
        final Map<String,Column> columns;
        final List<String> primaryKey;
        final List<SshTrustEndpointUniqueIndex.Part> indexes;
        Table(String tableType,String engine,Map<String,Column> columns,List<String> primaryKey) {
            this(tableType,engine,columns,primaryKey,Collections.emptyList());
        }
        Table(String tableType,String engine,Map<String,Column> columns,List<String> primaryKey,List<SshTrustEndpointUniqueIndex.Part> indexes) {
            this.tableType=tableType; this.engine=engine; this.columns=columns; this.primaryKey=primaryKey;this.indexes=indexes;
        }
    }
    interface Access {
        Table read(String table) throws Exception;
        void create(String statement) throws Exception;
    }
    private static final String NODE_COLUMNS = "id:bigint:N,host:varchar(255):N,ssh_port:int:N,ssh_username:varchar(128):N,ssh_password_cipher:longtext:Y,ssh_host_key:varchar(512):Y,agent_token_hash:varchar(128):Y";
    private static final String TRUST_COLUMNS =
      "node_id:bigint:N,endpoint_version:bigint:N,confirmed_host:varchar(255):Y,confirmed_port:int:Y,confirmed_key:text:Y,"+
      "pending_host:varchar(255):Y,pending_port:int:Y,pending_version:bigint:Y,pending_key:text:Y,pending_fingerprint:varchar(96):Y,"+
      "pending_challenge_hash:char(64):Y,pending_actor:bigint:Y,pending_session_hash:char(64):Y,pending_expiry_ms:bigint:Y,"+
      "operation_state:varchar(16):Y,operation_token_hash:char(64):Y,operation_started_ms:bigint:Y,operation_owner_instance:varchar(64):Y,"+
      "operation_owner_runtime:varchar(255):Y,operation_owner_started_ms:bigint:Y,operation_endpoint_version:bigint:Y,"+
      "operation_host:varchar(255):Y,operation_port:int:Y,operation_key_fingerprint:varchar(96):Y";
    private static final String AUDIT_COLUMNS =
      "id:bigint:N,node_id:bigint:N,actor_id:bigint:N,session_hash:char(64):N,prior_token_hash:char(64):N,prior_state:varchar(16):N,"+
      "owner_instance:varchar(64):Y,owner_runtime:varchar(255):Y,owner_started_ms:bigint:Y,endpoint_version:bigint:Y,"+
      "endpoint_host:varchar(255):Y,endpoint_port:int:Y,endpoint_fingerprint:varchar(96):Y,evidence:varchar(1000):N,created_ms:bigint:N";
    private static Map<String,String[]> spec(String s) {
        Map<String,String[]> result=new LinkedHashMap<>();
        for (String term:s.split(",")) { String[] p=term.split(":"); result.put(p[0],p); }
        return result;
    }
    /** Tab-separated contract exported for deployment verification from these same rules. */
    static List<String> contractLines() {
        List<String> lines=new ArrayList<>();
        lines.add("TABLE\t"+NODE+"\tSUBSET\tid");
        lines.add("INDEX\t"+NODE+"\tUNIQUE_FULL\thost,ssh_port\tANY_ORDER");
        for(String[] p:spec(NODE_COLUMNS).values()) lines.add("COLUMN\t"+NODE+"\t"+p[0]+"\t"+p[1]+"\t"+p[2]+"\t-\t"+(p[0].equals("id")?"auto_increment":"-"));
        for(String table:Arrays.asList(TRUST,AUDIT)) {
            lines.add("TABLE\t"+table+"\tEXACT\t"+(TRUST.equals(table)?"node_id":"id"));
            for(String[] p:spec(TRUST.equals(table)?TRUST_COLUMNS:AUDIT_COLUMNS).values()) {
                String def=TRUST.equals(table)&&p[0].equals("endpoint_version")?"1":"-";
                String extra=AUDIT.equals(table)&&p[0].equals("id")?"auto_increment":"-";
                lines.add("COLUMN\t"+table+"\t"+p[0]+"\t"+p[1]+"\t"+p[2]+"\t"+def+"\t"+extra);
            }
        }
        return lines;
    }
    private static boolean nullableMatches(String expected,String actual) {
        return ("Y".equals(expected) && "YES".equalsIgnoreCase(actual)) || ("N".equals(expected) && "NO".equalsIgnoreCase(actual));
    }
    static void validate(String name,Table t) {
        if (t==null || !"BASE TABLE".equalsIgnoreCase(t.tableType) || !"InnoDB".equalsIgnoreCase(t.engine))
            throw new IllegalStateException("schema unavailable");
        Map<String,String[]> expected=spec(TRUST.equals(name)?TRUST_COLUMNS:AUDIT_COLUMNS);
        if (t.columns.size()!=expected.size()) throw new IllegalStateException("schema unavailable");
        for (Map.Entry<String,String[]> entry:expected.entrySet()) {
            Column c=t.columns.get(entry.getKey()); String[] p=entry.getValue();
            if (c==null || !nullableMatches(p[2],c.nullable)) throw new IllegalStateException("schema unavailable");
            String actual=c.columnType==null?"":c.columnType.toLowerCase(Locale.ROOT).replaceAll("\\s+","");
            String type=p[1];
            boolean same=type.equals(actual) || (("int".equals(type)||"bigint".equals(type)) && actual.matches(type+"\\([0-9]+\\)"));
            String base=type.contains("(")?type.substring(0,type.indexOf('(')):type;
            if (!same || !base.equalsIgnoreCase(c.type)) throw new IllegalStateException("schema unavailable");
        }
        if (!t.primaryKey.equals(Collections.singletonList(TRUST.equals(name)?"node_id":"id"))) throw new IllegalStateException("schema unavailable");
        if (TRUST.equals(name) && !"1".equals(t.columns.get("endpoint_version").defaultValue)) throw new IllegalStateException("schema unavailable");
        if (AUDIT.equals(name) && (t.columns.get("id").extra==null || !t.columns.get("id").extra.toLowerCase(Locale.ROOT).contains("auto_increment"))) throw new IllegalStateException("schema unavailable");
    }
    static void validateNode(Table t) {
        if (t==null || !"BASE TABLE".equalsIgnoreCase(t.tableType) || !"InnoDB".equalsIgnoreCase(t.engine) ||
            !t.primaryKey.equals(Collections.singletonList("id"))) throw new IllegalStateException("schema unavailable");
        Column id=t.columns.get("id"); if(id==null || id.extra==null || !id.extra.toLowerCase(Locale.ROOT).contains("auto_increment")) throw new IllegalStateException("schema unavailable");
        SshTrustEndpointUniqueIndex.require(t.indexes);
        Collection<String[]> expected=spec(NODE_COLUMNS).values();
        for (String[] p:expected) {
            Column c=t.columns.get(p[0]); if(c==null || !nullableMatches(p[2],c.nullable)) throw new IllegalStateException("schema unavailable");
            String actual=c.columnType==null?"":c.columnType.toLowerCase(Locale.ROOT).replaceAll("\\s+","");
            String base=p[1].contains("(")?p[1].substring(0,p[1].indexOf('(')):p[1];
            boolean same=p[1].equals(actual)||(("int".equals(p[1])||"bigint".equals(p[1]))&&actual.matches(p[1]+"\\([0-9]+\\)"));
            if(!same||!base.equalsIgnoreCase(c.type))throw new IllegalStateException("schema unavailable");
        }
    }
    static void initialize(Access access,List<String> statements) throws Exception {
        if (statements.size()!=2) throw new IllegalStateException("schema unavailable");
        validateNode(access.read(NODE));
        Table a=access.read(TRUST),b=access.read(AUDIT);
        // Do not touch anything if any existing table is incompatible.
        if(a!=null)validate(TRUST,a); if(b!=null)validate(AUDIT,b);
        if(a==null)access.create(statements.get(0)); if(b==null)access.create(statements.get(1));
        validate(TRUST,access.read(TRUST)); validate(AUDIT,access.read(AUDIT));
    }
    static void verify(Access access) throws Exception {validateNode(access.read(NODE));validate(TRUST,access.read(TRUST));validate(AUDIT,access.read(AUDIT));}
}
