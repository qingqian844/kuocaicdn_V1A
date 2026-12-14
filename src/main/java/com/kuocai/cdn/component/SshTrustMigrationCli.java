package com.kuocai.cdn.component;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
/** One-shot migration process. Never print environment values or database exception text. */
public final class SshTrustMigrationCli {
    private SshTrustMigrationCli() {}
    public static void main(String[] args) {
        try {
            if(args.length!=0)throw new IllegalArgumentException();
            String url=System.getenv("DB_URL"),user=System.getenv("DB_USERNAME"),password=System.getenv("DB_PASSWORD"),database=System.getenv("MYSQL_DATABASE"),uuid=System.getenv("MYSQL_SERVER_UUID");
            if(url==null||url.trim().isEmpty()||user==null||user.trim().isEmpty()||password==null||password.isEmpty()||database==null||!database.matches("[A-Za-z0-9_]{1,64}")||uuid==null||!uuid.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw new IllegalArgumentException();
            DriverManagerDataSource ds=new DriverManagerDataSource();
            ds.setDriverClassName("com.mysql.cj.jdbc.Driver");ds.setUrl(url);ds.setUsername(user);ds.setPassword(password);
            SshTrustSchemaReadiness.migrateSynchronously(ds,database,uuid);
            System.out.println("SSH trust V001 migration ready");
        } catch(Throwable ignored) {
            System.err.println("SSH trust V001 migration failed");
            System.exit(1);
        }
    }
}
