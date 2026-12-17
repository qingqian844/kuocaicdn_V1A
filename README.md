# KuocaiCDN Open Source Edition / 括彩 CDN 开源版

KuocaiCDN Open Source Edition is a Spring Boot based CDN management platform for teams that need to manage CDN domains, vendor accounts, certificates, origin settings, cache rules, traffic statistics, and balance-based usage billing in one self-hosted system.

括彩 CDN 开源版是一套基于 Spring Boot 的 CDN 管理系统，适合需要自建 CDN 管理平台的企业、服务商和技术团队使用。系统可用于统一管理 CDN 域名、厂商账号、证书、源站配置、缓存规则、流量统计和余额计费。

**开源版 K3.0.1**　[下载 JAR](https://github.com/qingqian844/kuocaicdn_V1A/releases/download/K3.0.1/KuocaiCDN-K3.0.1.jar) · [SHA-256](https://github.com/qingqian844/kuocaicdn_V1A/releases/download/K3.0.1/SHA256SUMS) · [发布说明](https://github.com/qingqian844/kuocaicdn_V1A/releases/tag/K3.0.1) · [更新日志](CHANGELOG.md) · [部署指南](deploy/README.md)

## 界面截图 / Screenshots

以下截图来自实际页面，敏感信息已打码。

| 官网首页 | 服务概览 |
| --- | --- |
| ![官网首页](docs/images/screenshot-home.png) | ![服务概览](docs/images/screenshot-dashboard.png) |

| 数据统计 | 域名管理 |
| --- | --- |
| ![数据统计](docs/images/screenshot-statistics.png) | ![域名管理](docs/images/screenshot-domains.png) |

| 创建工单 | 订单列表 |
| --- | --- |
| ![创建工单](docs/images/screenshot-work-order.png) | ![订单列表](docs/images/screenshot-orders.png) |

---
官网：[https://www.kuocai.net/](https://www.kuocai.net/) 

## K3.0.1 更新重点

- **AI 中转站一键安装**。升级主程序后，先关联站点，再进入「系统设置 → 插件与主题市场 → AI 中转站」点击「一键安装」。安装前入口和接口默认关闭。
- **原后台的管理员与用户功能**。管理员登记上游、配置渠道、模型映射和定价。用户浏览模型广场、管理令牌与预算、查看任务和用量。
- **使用原账户余额模拟结算**。站点不真实扣款，真实上游可能收费。停用或卸载均保留数据。
- **沿用原市场网关**。原有主题和插件可继续使用。已手动部署 v0.3.0 的站点请在安装前阅读[升级和数据迁移说明](deploy/ai-relay.md)。

## 中文说明

### 项目定位

括彩 CDN 开源版面向希望自行部署、二次开发或私有化使用 CDN 管理系统的客户。开源版移除了商业授权校验，可直接部署运行，适合作为 CDN 管理后台、内部运维平台或客户自助管理平台的基础版本。

### 主要功能

- CDN 域名管理
- 多 CDN 厂商接入管理
- 域名源站配置
- HTTPS 证书管理
- 缓存规则配置
- 访问控制配置
- 流量与带宽统计
- 腾讯云 EdgeOne 高级配置
- 自建 CDN 节点、线路与端口转发
- 工单及附件管理
- 普通用户后台与单个管理员账号
- 余额账户管理
- 按量流量账单
- 系统基础配置

### 开源版说明

开源版与商业授权版的定位不同，默认保留 CDN 管理和基础计费能力，移除了部分商业运营功能。

开源版默认包含：

- 去除授权校验
- 保留全部现有 CDN 厂商对接能力
- 保留普通用户体系，并限制系统只能存在一个管理员账号
- 保留余额账户与按量流量账单
- 保留域名、证书、源站、缓存、统计等核心 CDN 管理能力
- 保留管理员人工增加或扣减用户余额的能力

开源版默认不包含：

- 在线支付宝/微信收款流程
- 代理商/分销功能
- 提现功能
- 流量包在线购买
- 流量赠送/捐赠功能
- 每月福利领取功能
- EdgeOne 根域名付费额度
- 厂商账号多账号绑定
- 商业版授权控制能力

如需商业运营、代理分销、在线支付、套餐售卖、授权控制等功能，请使用商业授权版。

### 运行环境

建议环境：

- JDK 8 或兼容版本
- Maven 3.6+
- MySQL 5.7/8.0
- Redis
- MongoDB
- RabbitMQ
- MinIO 或兼容 S3 的对象存储

### 构建方式

需要在 JAR 内附带 Linux x86_64 中转运行时，请先执行[运行时准备步骤](deploy/ai-relay.md#从开源代码构建)。直接使用发布版 JAR 已包含该运行时。

以下命令使用 JDK 8 和 Maven 3.9.9。首次执行 `initialize` 会将仓库内的华为云 SDK 安装到本地 Maven 仓库。

```bash
mvn initialize
mvn -DskipTests=false clean package
```

构建输出为 `target/KuocaiCDN-K3.0.1.jar`。直接部署时也可以下载本页顶部的 JAR 和 `SHA256SUMS`，放在同一目录后执行 `sha256sum -c SHA256SUMS`（macOS 使用 `shasum -a 256 -c SHA256SUMS`）。

已有站点升级前请先备份。安装空库只用于新站点。若需远程管理自建节点，请阅读 [SSH 信任表迁移说明](deploy/ssh-trust.md)。

### 一键部署（推荐）

一键部署会自动安装 Docker、启动应用和基础服务、初始化空数据库，并在首次登录后通过网页向导完成域名、HTTPS、网站和厂商配置。客户不需要提前安装 JDK、MySQL、Redis、MongoDB、RabbitMQ、MinIO 或 Nginx，也不需要手动创建 `env` 文件。

#### 1. 准备服务器

- 服务器架构：`x86_64`
- 支持系统：Ubuntu、Debian、CentOS、Rocky Linux、AlmaLinux
- 使用 `root` 用户安装
- 安全组开放 TCP `80/443` 和 UDP `443`
- 确认 Nginx、Apache、宝塔网站或其他程序没有占用 `80/443`
- 准备一个站点域名，并将其 A 记录解析到服务器公网 IPv4

#### 2. 准备交付目录

从项目中取得完整的 `deploy/` 目录，并将最新开源版 JAR 放入 `packages/`：

```text
deploy/
├── install.sh
├── upgrade.sh
├── backup.sh
├── status.sh
├── docker-compose.yml
├── caddy/
├── env/
├── packages/
│   └── KuocaiCDN-K3.0.1.jar
├── scripts/
└── sql/
```

JAR 文件名不限。不要把 `app.env` 或任何运行时私钥提交到 Git。

#### 3. 上传并执行安装

可使用宝塔文件管理、SFTP 或 `scp` 将整个 `deploy/` 目录上传到服务器，例如：

```bash
scp -r deploy root@服务器IP:/root/kuocai-deploy
ssh root@服务器IP
cd /root/kuocai-deploy
chmod +x install.sh upgrade.sh backup.sh status.sh
bash install.sh
```

安装器会依次询问 MySQL、Redis、MongoDB、RabbitMQ、MinIO 使用方式：

- 输入 `1` 或直接按回车：使用内置容器，推荐新客户使用。
- 输入 `2`：使用外部服务，随后按提示填写主机、端口、账号和密码。

全内置安装时，连续按回车选择五个内置服务，再确认自动识别出的公网 IPv4 即可。安装器会自动生成数据库密码、JWT 密钥、配置加密 RSA 密钥和临时管理员密码，运行配置保存在 `/opt/kuocai-cdn/env/app.env`。

#### 4. 获取临时管理员密码

安装结束后执行：

```bash
cat /opt/kuocai-cdn/env/first-login.txt
```

然后访问 `http://服务器IP/kuocaiadmin`，使用文件中的管理员账号和临时密码登录。初始化完成前，普通用户登录、注册和业务接口均不可使用。

#### 5. 完成首次初始化

登录后系统会自动进入 `/setup`，依次完成：

1. 检查 MySQL、Redis、MongoDB、RabbitMQ 和 MinIO。
2. 修改管理员账号、邮箱和永久密码。
3. 填写站点域名，验证 DNS 和服务器 `80` 端口。
4. 由 Caddy 自动配置反向代理并申请 HTTPS 证书。
5. 配置网站名称、Logo、图标、备案号和业务默认值。
6. 配置 CDN 厂商账号、DNS 和默认厂商；启用的配置必须测试通过。
7. 按需配置邮件、短信、微信登录和支付宝实名认证。
8. 通过最终检查后完成初始化。

HTTPS 生效后，需要点击向导中的链接，通过正式域名重新登录，再执行“完成初始化”。完成后建议删除临时密码文件：

```bash
rm -f /opt/kuocai-cdn/env/first-login.txt
```

#### 6. 常用运维命令

```bash
# 查看容器状态、健康状态和最近日志
bash /opt/kuocai-cdn/status.sh

# 备份数据库、JAR、环境配置和运行私钥
bash /opt/kuocai-cdn/backup.sh

# 更新 JAR
bash /opt/kuocai-cdn/upgrade.sh /root/KuocaiCDN-K3.0.1.jar

```

升级脚本会先备份。新版本健康检查失败时会自动恢复旧 JAR，默认仅保留最近三份备份。

#### 7. 常见问题

- 提示 `80/443` 被占用：停止现有 Nginx、Apache、宝塔网站或其他反向代理后重试。
- 域名验证失败：确认 A 记录已指向当前服务器公网 IPv4，并等待 DNS 生效。
- 外部服务验证失败：检查安全组、白名单、账号密码、数据库权限和服务监听地址。
- Docker 下载失败：确认服务器可以访问 `get.docker.com`、Docker Hub 和 GitHub。
- 安装中断：修复错误后重新执行 `bash install.sh`，脚本会从已有状态继续，不会重复初始化历史数据库。

交付包内还有更集中的安装说明：[deploy/README.md](deploy/README.md)。

### 启动方式

手工启动前，请在运行环境或外部配置文件中设置数据库、缓存等依赖的连接参数。密钥和密码请通过受控配置传入。

```bash
java -jar KuocaiCDN-K3.0.1.jar
```

### 常用配置项

以下配置需要根据实际部署环境填写：

```properties
DB_URL=
DB_USERNAME=
DB_PASSWORD=

REDIS_HOST=
REDIS_PORT=
REDIS_PASSWORD=

MONGO_HOST=
MONGO_PORT=
MONGO_USERNAME=
MONGO_PASSWORD=
MONGO_DATABASE=

RABBITMQ_HOST=
RABBITMQ_PORT=
RABBITMQ_USERNAME=
RABBITMQ_PASSWORD=
RABBITMQ_VHOST=

MINIO_ENDPOINT=
MINIO_ACCESS_KEY=
MINIO_SECRET_KEY=
MINIO_BUCKET=
MINIO_PUBLIC_URL=

JWT_PUBLIC_KEY=
JWT_PRIVATE_KEY=
CONFIG_RSA_PRIVATE_KEY=
CONFIG_RSA_PUBLIC_KEY=

TENCENT_DNS_SECRET_ID=
TENCENT_DNS_SECRET_KEY=
TENCENT_DNS_LOCAL_DOMAIN=

VOLCENGINE_CDN_AK=
VOLCENGINE_CDN_SK=
VOLCENGINE_CDN_PROJECT=

QINIU_CDN_AK=
QINIU_CDN_SK=
YIFAN_CDN_AK=
YIFAN_CDN_SK=

WX_APP_ID=
WX_APP_SECRET=
WX_TOKEN=

SMS_APP_ID=
SMS_APP_KEY=
SMS_SIGN=
```

不同版本的配置项可能会有差异，请以实际 `application.yml`、启动参数和后台系统设置为准。

### 初始化建议

1. 导入项目数据库结构和初始化数据。
2. 配置 MySQL、Redis、MongoDB、RabbitMQ、对象存储。
3. 启动 jar 服务。
4. 登录后台，完成网站基础信息、管理员账号、CDN 厂商密钥、短信和对象存储配置。
5. 配置需要使用的 CDN 厂商密钥后，再添加域名进行测试。
6. 使用测试域名验证 CNAME、源站、证书、缓存和统计是否正常。

### 适用场景

- 企业内部 CDN 管理平台
- CDN 服务商自建控制台
- 多云 CDN 统一管理
- 客户自助添加域名和查看流量
- 基于开源版进行二次开发

### 授权协议

本项目开源版使用 MIT License。你可以在遵守许可证的前提下使用、修改和分发本项目。

---

## English

### Overview

KuocaiCDN Open Source Edition is designed for customers and teams that want to deploy, customize, or extend a self-hosted CDN management platform. It removes the commercial license check and keeps the core CDN management workflow available for private deployment.

### Key Features

- CDN domain management
- Multi-vendor CDN integration
- Origin configuration
- HTTPS certificate management
- Cache rule configuration
- Access control settings
- Traffic and bandwidth statistics
- Tencent EdgeOne advanced settings
- Self-hosted CDN nodes, routes, and port forwarding
- Work orders with attachments
- User dashboard with a single administrator account
- Balance account management
- Metered traffic billing
- Basic system configuration

### Open Source Edition Scope

Included by default:

- No commercial license verification
- All existing CDN vendor integrations
- Regular user accounts with a single administrator account limit
- Balance accounts and metered traffic bills
- Core CDN management features for domains, certificates, origins, cache rules, and statistics
- Manual balance adjustments by the administrator

Not included by default:

- Online Alipay/WeChat collection flows
- Proxy/agent distribution features
- Withdrawal features
- Online traffic package purchase
- Traffic gift/donation features
- Monthly benefit package features
- Paid EdgeOne root-domain quota
- Multi-account vendor binding
- Commercial license control features

For commercial operation, agency distribution, online payment, package sales, or license management, please use the commercial licensed edition.

### Runtime Requirements

Recommended environment:

- JDK 8 or compatible version
- Maven 3.6+
- MySQL 5.7/8.0
- Redis
- MongoDB
- RabbitMQ
- MinIO or S3-compatible object storage

### Build

K3.0.1 includes an optional AI relay. Link your site first, then install it in the CDN administrator’s plugin marketplace. The relay reads the existing balance and simulates charges. Upstream providers can bill real requests. The release JAR includes the Linux x86_64 relay runtime. To include it in a source build, follow the [runtime preparation steps](deploy/ai-relay.md#从开源代码构建) before running Maven. The site gateway still runs independently.

Use JDK 8 and Maven 3.9.9. The first command installs the bundled Huawei SDK in the local Maven repository.

```bash
mvn initialize
mvn -DskipTests=false clean package
```

The build produces `target/KuocaiCDN-K3.0.1.jar`. You can also download the [release JAR and checksum](https://github.com/qingqian844/kuocaicdn_V1A/releases/tag/K3.0.1). Save both files in the same directory and run `sha256sum -c SHA256SUMS` on Linux or `shasum -a 256 -c SHA256SUMS` on macOS.

Back up existing sites before upgrading. Use the empty database script only for new installations. Remote SSH operations require a [separate trust schema migration](deploy/ssh-trust.md).

### One-Click Deployment (Recommended)

The one-click installer sets up Docker, application dependencies, the empty database, Caddy, and the first-run setup wizard. Customers do not need to install Java, MySQL, Redis, MongoDB, RabbitMQ, MinIO, or Nginx manually.

#### 1. Prepare the server

- Use an x86_64 Ubuntu, Debian, CentOS, Rocky Linux, or AlmaLinux server.
- Run installation as `root`.
- Open TCP `80/443` and UDP `443`.
- Make sure no existing web server occupies `80/443`.
- Point a site domain A record to the server public IPv4 address.

#### 2. Prepare and upload the delivery folder

Put the open-source JAR in `deploy/packages/`. The JAR filename can be arbitrary.

```bash
scp -r deploy root@SERVER_IP:/root/kuocai-deploy
ssh root@SERVER_IP
cd /root/kuocai-deploy
chmod +x install.sh upgrade.sh backup.sh status.sh
bash install.sh
```

For each dependency, press Enter or enter `1` for the bundled container. Enter `2` to provide an external service. New installations should normally use all bundled services.

#### 3. First sign-in and setup

```bash
cat /opt/kuocai-cdn/env/first-login.txt
```

Open `http://SERVER_IP/kuocaiadmin`, sign in with the temporary password, and complete the eight-step setup wizard. After HTTPS is active, sign in again through the configured domain before completing setup.

```bash
rm -f /opt/kuocai-cdn/env/first-login.txt
```

#### 4. Operations

```bash
bash /opt/kuocai-cdn/status.sh
bash /opt/kuocai-cdn/backup.sh
bash /opt/kuocai-cdn/upgrade.sh /root/KuocaiCDN-K3.0.1.jar
```

See [deploy/README.en.md](deploy/README.en.md) for the delivery-package instructions.

### Run

Configure service connections and credentials through your deployment environment or a protected external configuration file before starting the application.

```bash
java -jar KuocaiCDN-K3.0.1.jar
```

### Common Configuration

Fill these values according to your deployment environment:

```properties
DB_URL=
DB_USERNAME=
DB_PASSWORD=

REDIS_HOST=
REDIS_PORT=
REDIS_PASSWORD=

MONGO_HOST=
MONGO_PORT=
MONGO_USERNAME=
MONGO_PASSWORD=
MONGO_DATABASE=

RABBITMQ_HOST=
RABBITMQ_PORT=
RABBITMQ_USERNAME=
RABBITMQ_PASSWORD=
RABBITMQ_VHOST=

MINIO_ENDPOINT=
MINIO_ACCESS_KEY=
MINIO_SECRET_KEY=
MINIO_BUCKET=
MINIO_PUBLIC_URL=

JWT_PUBLIC_KEY=
JWT_PRIVATE_KEY=
CONFIG_RSA_PRIVATE_KEY=
CONFIG_RSA_PUBLIC_KEY=

TENCENT_DNS_SECRET_ID=
TENCENT_DNS_SECRET_KEY=
TENCENT_DNS_LOCAL_DOMAIN=

VOLCENGINE_CDN_AK=
VOLCENGINE_CDN_SK=
VOLCENGINE_CDN_PROJECT=

QINIU_CDN_AK=
QINIU_CDN_SK=
YIFAN_CDN_AK=
YIFAN_CDN_SK=

WX_APP_ID=
WX_APP_SECRET=
WX_TOKEN=

SMS_APP_ID=
SMS_APP_KEY=
SMS_SIGN=
```

Configuration keys may vary between versions. Please refer to the actual `application.yml`, runtime arguments, and system settings page.

### Recommended Setup Flow

1. Import the database schema and initial data.
2. Configure MySQL, Redis, MongoDB, RabbitMQ, and object storage.
3. Start the jar service.
4. Log in to the admin dashboard and configure website settings, administrator account, CDN vendor credentials, SMS, and object storage.
5. Configure the CDN vendor credentials you need before adding test domains.
6. Verify CNAME, origin, certificate, cache, and statistics with a test domain.

### Use Cases

- Internal CDN management platform
- Self-hosted CDN service provider console
- Multi-cloud CDN management
- Customer self-service domain and traffic management
- Secondary development based on the open source edition

### License

The open source edition is released under the MIT License. You may use, modify, and distribute it under the license terms.
