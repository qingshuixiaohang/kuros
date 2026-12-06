# 鸣潮玩家攻略与内容社区

这是项目工作区：Next.js 前端（react-query 接真实 API，含按页面定义的降级）+ Spring
Boot 后端微服务群。

查看[文档导航](docs/README.md)可找到架构决策、开发复盘和使用说明。当前进度请核对
[GitHub Issue](https://github.com/qingshuixiaohang/kuros/issues) 和
[合并记录](https://github.com/qingshuixiaohang/kuros/pulls?q=is%3Apr+is%3Amerged)；
历史文档中的测试数字是当时的快照。

## 目录

- `front/`：Next.js + TypeScript 前端
- `docs/`：架构决策、技术规格、工单和学习复盘
- `kuros-backend/`：内容服务（帖子/评论/互动/举报/媒体），Spring Boot + Maven
- `kuros-user/`：用户域微服务（认证/会话/RBAC/资料/关注），切片 #10 拆出，独立库 `kuros_user`
- `kuros-gateway/`：Spring Cloud Gateway 统一入口（占 8080 正门，`lb://` 路由）
- `scripts/`：compose 冒烟与会话持久化校验脚本

## 启动前端

```powershell
cd .\front
npm install
npm run dev
```

访问 http://localhost:3000。

## 本地启动：两种模式（2026-10-03 起）

### 开发模式（日常推荐）：Docker 只跑中间件，应用从 IDEA / npm 裸跑

```powershell
# 1) 只启动中间件（mysql/redis/minio/nacos/rocketmq/elasticsearch/canal）
docker compose up -d
docker compose ps        # 等它们全部 healthy

# 2) 后端三个服务：用 IDEA 打开仓库，运行配置已随仓库提供（.run/）：
#    backend :8090 → user :8091 → gateway :8080（按此顺序启动，gateway 靠 Nacos 发现前两者）
#    等价命令行（不想用 IDEA 时）：
cd .\kuros-backend;  $env:SERVER_PORT=8090; .\mvnw.cmd spring-boot:run
cd .\kuros-user;     $env:SERVER_PORT=8091; .\mvnw.cmd spring-boot:run
cd .\kuros-gateway;  .\mvnw.cmd spring-boot:run

# 3) 前端（不打包，dev server）
cd .\front
npm run dev
```

服务配置的默认值全部指向 `localhost` + 宿主映射端口（MySQL 3307、Redis 6379、Nacos 8848、
RocketMQ 9876、ES 9200、MinIO 9000），裸跑**不需要任何环境变量**；Docker 容器模式才用
环境变量把它们覆盖成容器网络地址。默认不启用固定验证码；需要本地演示登录时，在 `.env`
显式设置 `APP_AUTH_DEV_CODE`。

Compose 会在 Broker 注册后初始化 `post-interaction-topic`（4 个读队列、4 个写队列）；
已有路由不兼容时初始化失败，不会修改现有 Topic。使用外部 RocketMQ 时，部署流程须在后端
启动前预建同名 Topic，配置 4 个读队列和 4 个写队列。

互动窗口聚合默认关闭（`legacy` 逐消息路径）。需要启用时设置以下环境变量并重启后端：

| 环境变量 | 默认值 | 说明 |
|---|---:|---|
| `APP_INTERACTION_WINDOW_MODE` | `legacy` | `legacy`、`window` 或 `drain`；`drain` 仍保留 inbox 持久化并立即刷新 |
| `APP_INTERACTION_WINDOW_FLUSH_INTERVAL_MS` | `200` | 墙钟聚合调度间隔（毫秒） |
| `APP_INTERACTION_WINDOW_BATCH_SIZE` | `500` | 聚合器单次读取的 due 行上限 |
| `APP_INTERACTION_WINDOW_LOCK_TTL_SECONDS` | `30` | Redis 单飞锁 TTL（秒） |
| `APP_INTERACTION_WINDOW_MAX_ATTEMPTS` | `3` | 单事件失败进入 `PAUSED` 前的最大尝试次数 |
| `APP_INTERACTION_WINDOW_RETENTION_DAYS` | `7` | `APPLIED` inbox 行保留天数；`PENDING`/`PAUSED` 永不自动删除 |

窗口模式要求 `APP_INTERACTION_ASYNC_ENABLED=true`；异步关闭时配置非 `legacy` 模式会启动失败。
迁移 `V21__interaction_event_inbox.sql` 必须先于新版后端部署；首次开启前建议先在单个实例观察 PENDING 数量、
最老 PENDING 年龄、PAUSED 数量和 flush 耗时，再逐步扩大实例范围。

**回退 runbook（禁止 `window` 与 `legacy` 混跑）**

1. 所有实例切到 `mode=drain` 并滚动重启；新事件仍先写 inbox，再尽力即时应用。
2. 等待 `PENDING` 归零，并确认没有 `PAUSED` 未处理：

   ```sql
   select count(*) from interaction_event_inbox where status = 'PENDING';
   select count(*) from interaction_event_inbox where status = 'PAUSED';
   ```

   `PENDING` 必须为 `0`；`PAUSED` 先通过管理端恢复或人工处置。
3. 只有上述检查通过后，才把所有实例切到 `mode=legacy` 并重启。inbox 行在切回后不再参与应用，但 `PENDING`/`PAUSED` 不得直接删除。
4. `APPLIED` 行按 `APP_INTERACTION_WINDOW_RETENTION_DAYS` 每日清理；删除 `interaction_event_inbox` 表前至少保留一个发布周期并再次确认无未终端状态行。

### 全栈打包模式（演示/冒烟/出门前体检）：连应用容器一起起

```powershell
docker compose --profile full up -d --build
```

即原 14 服务全家桶行为（CI 冒烟即此模式）。两种模式共用同一组数据卷与端口，**不要同时启动**——
先用 `docker compose --profile full down`（保留卷）再切换。

本地演示登录如果需要固定验证码，请在 `.env` 中显式填写 `APP_AUTH_DEV_CODE=123456`
并设置 `APP_AUTH_DEV_CODE_EXPOSED=true`。Compose 不再提供固定码默认值；生产模板使用
`production` profile、真实短信 provider 配置和必填内部密钥，并只公开 gateway/frontend
端口。

启动后访问：

- 前端：http://localhost:3000
- 网关健康检查（正门）：http://localhost:8080/actuator/health
- Nacos 控制台：http://localhost:8081（注册/配置中心）

停止服务但保留数据库和图片数据：

```powershell
docker compose down
```

查看日志：

```powershell
docker compose logs -f backend
```

重启服务：

```powershell
docker compose restart
```

MySQL 数据保存在 `kuros_mysql_data` 卷，上传图片保存在 `kuros_storage` 卷。首次启动时后端会自动执行 Flyway 迁移。当前 Compose 配置用于本地开发和演示，不包含公网 HTTPS、真实短信和生产凭据管理。

常见故障：

- 数据库连接失败：执行 `docker compose logs -f mysql backend`，确认 MySQL 已通过健康检查；首次启动需要等待迁移完成。
- Flyway 迁移失败：先查看后端日志和数据库卷状态，不要手工修改迁移文件；开发环境可在确认数据可丢失后执行 `docker compose down -v` 再重建。
- 前端请求地址错误：检查 `NEXT_PUBLIC_API_BASE_URL`，它会在前端镜像构建时写入客户端代码；修改后需要重新执行 `docker compose up -d --build frontend`。
- 浏览器跨域失败：确认 `APP_CORS_ALLOWED_ORIGIN` 与浏览器访问前端的地址完全一致。

### 服务拓扑与端口（切片 #10 微服务拆分后）

| 服务 | 宿主端口 | 职责 |
|---|---|---|
| gateway | 8080 | 统一正门，前端/冒烟的唯一入口；`lb://` 经 Nacos 路由 |
| backend | 8090 | 内容服务调试直连通道（容器内 8080） |
| user | 8091 | 用户域服务调试直连通道（容器内 8080） |
| frontend | 3000 | Next.js |
| nacos | 8848 / 9848 / 8081 | 注册 + 配置中心（OpenAPI / gRPC / 控制台） |
| mysql / redis / minio | 3307 / 6379 / 9000·9001 | 存储 |

**本地调试统一走网关 8080**：路由把 `/api/v1/auth/**` 与 `/api/v1/users/*/follow` 等用户域端点转到 `lb://kuros-user`，其余转到 `lb://kuros-backend`。**直连 8090（backend）时用户域端点返回 404 属预期**——这些端点已随切片 #10 迁出 backend、只在 kuros-user 上，必须经网关路由才能命中。帖子作者昵称等跨服务数据由 backend 经 OpenFeign 回访 kuros-user 回填（kuros-user 不可用时列表降级占位“用户”不 500、资料页 503）。

## 检查前端

```powershell
cd .\front
npm run lint
npm run build
```

后端原生启动：

```powershell
cd .\kuros-backend
.\mvnw.cmd spring-boot:run
```
