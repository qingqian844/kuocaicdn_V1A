# 自建节点的 SSH 信任表

K3.0.1 的节点安装、重装和 SSH 管理依赖独立的信任表。应用启动时不会自动创建这两张表。没有使用远程节点管理的站点可以跳过本节。未完成迁移或目标验证失败时，相关操作保持关闭。

## 迁移前

1. 备份数据库，先在隔离副本上演练。确认应用连接的目标是可写的 MySQL 8.0 实例。本版内置 Connector/J 9.0。
2. 从受信的数据库管理渠道核对库名、服务器 UUID、固定主机名、端口和账户来源。数据库连接需使用受信 CA 并验证服务器身份。核对 `DATABASE()`、`@@server_uuid`、`@@port`、`CURRENT_USER()` 与上述信息一致。
3. 迁移账户、应用运行账户和节点 SSH 账户分别管理。仅为一次性迁移账户直接授予目标库的 `SELECT` 和 `CREATE`。账户使用明确的来源主机，不使用 root、通配来源、活动角色、转授权、表级或列级额外授权。库名含下划线时要按字面转义。迁移器要求 `partial_revokes` 关闭。请勿为通过检查随意修改共享实例。

## 一次性迁移

从受控环境向单次进程提供下列参数。请勿将迁移凭据写入仓库、应用的长期配置或命令行。

| 环境变量 | 取值 |
| --- | --- |
| `MYSQL_DATABASE`、`MYSQL_SERVER_UUID` | 已核对的库名和服务器 UUID |
| `KUOCAI_SSH_TRUST_ADDRESS` | 与 TLS 证书匹配的固定主机名和端口，例如 `db.example.com:3306` |
| `KUOCAI_SSH_TRUST_MIGRATION_PRINCIPAL` | 迁移账户实际的 `CURRENT_USER()`，格式为 `用户@来源主机` |
| `DB_URL` | `jdbc:mysql://主机:端口/库名?sslMode=VERIFY_IDENTITY`，保留此格式且不加其他参数 |
| `DB_USERNAME`、`DB_PASSWORD` | 一次性迁移账户名及密码 |

使用能够验证数据库证书的 Java 信任库，在 JAR 所在目录执行以下命令。

```sh
java -Dloader.main=com.kuocai.cdn.component.SshTrustMigrationCli \
  -cp KuocaiCDN-K3.0.1.jar org.springframework.boot.loader.PropertiesLauncher
```

退出码为 0 且显示 `SSH trust V001 migration ready` 后，核对 `self_hosted_ssh_trust` 和 `self_hosted_ssh_recovery_audit` 的[表结构](../src/main/resources/db/ssh-trust/V001__ssh_trust.sql)。结构不一致时请停止操作并检查目标库。保留原表和审计记录。完成核对后移除一次性账户及临时凭据。

## 应用运行与节点确认

应用使用独立的运行账户。配置 `KUOCAI_SSH_TRUST_DATABASE`、`KUOCAI_SSH_TRUST_SERVER_UUID`、`KUOCAI_SSH_TRUST_ADDRESS`、`KUOCAI_SSH_TRUST_PRINCIPAL`。前两项分别使用上述库名与 UUID，最后一项填写运行账户的 `CURRENT_USER()`。核对应用的 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD` 指向同一目标，使用同样的 TLS 身份验证。

信任表检查要求运行账户拥有目标库的 `SELECT`、`INSERT`、`UPDATE`、`DELETE` 直接授权。应用其他模块的初始化及索引维护还可能需要建表和修改表的权限。请按实际环境核验。

重启应用后，逐台通过服务器控制台或其他独立可信渠道核对节点地址、端口和 SSH 主机指纹，再确认安装计划。升级不会自动信任已有节点。遇到连接中断时先核对远端安装进程、服务与心跳，再决定是否重试。

[迁移入口](../src/main/java/com/kuocai/cdn/component/SshTrustMigrationCli.java) · [目标校验条件](../src/main/java/com/kuocai/cdn/component/SshTrustMetadataTarget.java) · [返回部署指南](README.md)
