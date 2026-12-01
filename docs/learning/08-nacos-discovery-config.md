# 切片 #8：Nacos 服务注册发现 + 配置中心

切片 #8 是项目从"单体"迈向"微服务"的关键一步，它引入了 **Nacos** 这一基础设施，一次性解决两个问题：**服务发现**（**服务发现**：让应用不用写死地址，能自动知道别的服务跑在哪台机器、哪个端口）和**配置中心**（**配置中心**：把散落在各应用里的配置集中管理，改配置不用重新打包发版）。它是后续切片 #9 Gateway 服务路由、切片 #10 服务拆分的地基——没有 Nacos，微服务的"谁在哪、用什么配置"就无从谈起。这篇的难点不在设计，而在**接入时踩的一连串环境坑**，逐个记录。

## 1. 架构迁移全景：这个切片改了什么

### 迁移前：配置写死、不注册、没法拆服务

纯单体：所有配置硬编码在 application.properties（改任何配置都要重新打包），
应用不向任何注册中心注册，Gateway / 服务拆分无从谈起。

单体阶段，所有东西在一个应用里，服务地址和配置都是写死的。问题是：改一个配置就要重新打包、重新部署；应用也不知道别的应用在哪，一旦要拆服务、要加网关，没有"登记地址"的地方，一切无从下手。

### 迁移后：自动注册 + 分层配置 + 动态刷新

- compose 新增 nacos 服务（v3.1.1 standalone），配置数据持久化到已有 MySQL
- 应用启动自动注册为临时实例（SPRING_CLOUD 来源，5s 心跳 / 15s 摘除）
- `spring.config.import=optional:nacos:kuros-backend.properties` 分层配置：
  本地保留完整 fallback，Nacos 按需覆盖
- Sentinel QPS 阈值支持不重启动态刷新（eager 路径）
- SpringDoc 开关通过 @RefreshScope 桥接 bean 可观察（lazy 路径）

几个关键概念先认个脸：

- **临时实例**：应用启动时注册、随应用存活的实例，应用挂了它自动消失，靠心跳维持（第 4 节详解）。
- **心跳**：应用周期性向 Nacos 报"我还活着"，Nacos 据此判断实例是否健康。
- **分层配置**：本地配置文件保留一份完整的兜底配置，Nacos 上只放需要覆盖的部分；同名配置以 Nacos 为准，Nacos 没有的就用本地的。
- **动态刷新**：在 Nacos 控制台改了配置，应用**不用重启**就能生效。
- **eager / lazy**：两种让配置生效的实现路径，第 2.8 节专门讲，本项目各用了一个。

### 变更清单

| 文件 | 变更 |
|---|---|
| `pom.xml` | Spring Cloud 2025.1.1 + SCA 2025.1.0.0 双 BOM + nacos discovery/config starters |
| `compose.yml` | nacos 服务 + MySQL init 目录挂载 + backend 硬依赖 nacos healthy |
| `application.properties` | config.import + server-addr + 兼容校验器关闭 |
| `SentinelRuleRefresher.java` | 新建：规则注册 + 刷新事件监听（eager） |
| `SpringDocStatusBridge.java` | 新建：@RefreshScope 桥接（lazy） |
| `SentinelConfig.java` | 瘦身：规则注册职责移交 refresher |
| `NacosDiscoveryIntegrationTest` | 注册链路集成测试（Testcontainers 真实 Nacos） |
| `NacosConfigRefreshIntegrationTest` | 覆盖 + 动态刷新集成测试 |

（**BOM**：依赖版本清单，用来统一管理一组依赖的版本号，避免版本冲突；**SCA** 是 Spring Cloud Alibaba，把 Nacos、Sentinel 等阿里系组件整合进 Spring Cloud 的一套依赖；**starter** 是"开箱即用"的依赖包，引入即自动完成大部分配置。）

## 2. 关键难点解析（本切片全是坑，逐个记录）

这个切片的技术设计并不复杂，难的是接入过程中的环境兼容问题。下面逐个记录，每个都对应一个真实踩过的坑。

### 2.1 版本校验器 ≠ 真实不兼容

Spring Cloud 2025.1.1 的 **CompatibilityVerifier**（**兼容性校验器**：Spring Cloud 启动时检查依赖版本组合是否在官方支持清单内）直接拒绝 Boot 4.1.1（"not compatible"）。
但它只做**版本号字符串比对**，不代表二进制不兼容。处置：关闭校验器
（`spring.cloud.compatibility-verifier.enabled=false`），用真实集成测试验证兼容性。
实测 Boot 4.1.1 + SCA 2025.1.0.0 全链路可用，省掉一次 Boot 降级。

意思是：校验器只是拿版本号对着一张"官方支持表"对，发现 4.1.1 不在表里就报错，但它并不真正验证"能不能跑"。实际跑下来是通的，所以关掉这个纸面校验，改用真实的集成测试（真把服务跑起来验证）来确认兼容性，避免为了一个假警报把 Boot 降级、浪费一次大改动。

### 2.2 客户端与服务端 minor 必须对齐

SCA 2025.1.0.0 官方文档写"内置 Nacos Client 3.0.0"，实际捆绑 **3.1.1**（BOM 内覆盖）。
服务端选 v3.0.3 时 gRPC 握手持续失败（`UNAVAILABLE: Network closed for unknown reason`），
对齐 v3.1.1 后一次通过。教训：**文档会撒谎，`mvn dependency:tree` 不会**。

**gRPC** 是 Nacos 客户端与服务端之间用的通信协议，**握手**是双方建立连接前的"确认身份、协商参数"环节。这里的坑是：文档说内置的是客户端 3.0.0，但依赖树（`mvn dependency:tree`，打印项目实际用到的所有依赖及其版本）显示实际捆绑的是 3.1.1，于是服务端按文档配了 3.0.3，版本对不上，gRPC 握手一直失败。改成和服务端对齐的 3.1.1 后一次通过。**教训：以实际依赖树为准，不要轻信文档。**

### 2.3 gRPC 端口偏移 +1000 与 Testcontainers 随机映射

Nacos 客户端约定 gRPC 端口 = API 端口 + 1000（同一地址推导）。
Testcontainers 默认随机端口映射打破偏移量 → 客户端连不上 gRPC。
解法：`withCreateContainerCmdModifier` 固定绑定 28848/29848，保持差值。

**Testcontainers** 是测试时用 Docker 临时起真实容器的框架。它默认把容器内部端口**随机映射**到宿主机的一个随机端口——比如容器内 API 是 8848、gRPC 是 9848，映射到宿主后变成两个毫无关系的随机端口，"gRPC = API + 1000"这个约定就被打破了，客户端按原地址推导出的 gRPC 端口指向空处，连不上。解法是用 `withCreateContainerCmdModifier` 把这两个端口**固定绑定**到宿主机的 28848（API）/ 29848（gRPC），让差值保持 1000。

### 2.4 Windows 上 localhost 解析为 IPv6

`localhost` 优先解析为 `[::1]`，Docker 端口映射对 IPv6 环回实测 `Permission denied: getsockopt`。
客户端地址一律写 `127.0.0.1`。

**IPv6** 是新一代网络协议，`::1` 是它的本机环回地址（相当于 IPv4 的 `127.0.0.1`）。在 Windows 上，`localhost` 优先被解析成 IPv6 的 `[::1]`，而 Docker 的端口映射在这个地址上会报 `Permission denied: getsockopt`（**getsockopt**：程序向操作系统申请读取套接字选项时的一个系统调用，报权限拒绝说明连不上）。规避办法很简单：客户端地址统一写 `127.0.0.1`，强制走 IPv4。

### 2.5 @DynamicPropertySource 晚于 config data 解析

`spring.config.import` 在环境准备阶段解析，此时 DynamicPropertySource 的属性源还没注册。
所以 Nacos 集成测试的 server-addr 必须用 `@SpringBootTest` 内联属性传递 ——
这就是容器必须固定端口（2.3）的连带原因：地址是编译期常量才能写进注解。

**@DynamicPropertySource** 是测试里动态注入属性的注解，**属性源**是"配置从哪来"的一个来源。问题是执行时机：`spring.config.import` 在 Spring 的**环境准备阶段**（启动早期）就解析了，而 `@DynamicPropertySource` 要等到更晚才注册，时机上赶不上。所以集成测试里 Nacos 的地址不能靠它动态传，只能用 `@SpringBootTest` 的**内联属性**写死传进去——内联属性是写在注解里的编译期常量，这就要求地址必须是固定值，这正是 2.3 必须固定端口的连带原因。

### 2.6 v3 镜像的鉴权语义

v3 镜像**强制要求** NACOS_AUTH_TOKEN / IDENTITY_KEY / IDENTITY_VALUE 三件套（否则拒绝启动），
但鉴权开关 `NACOS_AUTH_ENABLE` 默认关闭。全新实例没有任何用户（"User nacos not found"），
dev 环境保持关闭即可；生产硬化（admin 初始化 + 账号管理）留给后续切片。

意思是：Nacos v3 镜像启动时，会强制检查这三个环境变量（**鉴权三件套**：用于身份认证的令牌和标识），缺了就拒绝启动；但真正决定"要不要做鉴权"的开关 `NACOS_AUTH_ENABLE` 默认是关的。一个全新装的实例里还没有任何用户，所以报 "User nacos not found"。开发环境保持鉴权关闭就行，生产环境要做的账号初始化和权限管理留到后续切片，当前不展开。

### 2.7 MySQL 认证插件与公钥检索

`nacos` 用户用 MySQL 8 默认的 `caching_sha2_password`，非 SSL 首连要取服务器 RSA 公钥，
Nacos 镜像默认 JDBC 参数缺 `allowPublicKeyRetrieval=true` → 认证直接失败。
通过 `MYSQL_SERVICE_DB_PARAM` 环境变量补参数解决。

**caching_sha2_password** 是 MySQL 8 默认的密码认证插件，**SSL** 是加密传输连接，**RSA** 是加密算法，**JDBC** 是 Java 连数据库的标准接口。问题是：用这个插件、且**不用 SSL**首次连接时，客户端需要先从服务器取回 RSA 公钥来加密密码；Nacos 镜像自带的 JDBC 参数里没开 `allowPublicKeyRetrieval=true`（允许取公钥），于是认证直接失败。通过 `MYSQL_SERVICE_DB_PARAM` 环境变量把这个参数补进去就解决了。

### 2.8 @RefreshScope 是懒重建，不是"改了就生效"

refresh 事件只清缓存实例，等下次有人访问才重建。规则注册发生在 bean 创建期
（@PostConstruct），挂 @RefreshScope 会导致"改了配置但没人访问就永远不生效"。
两种正确姿势（本项目各用一个）：
- **eager**：监听 RefreshScopeRefreshedEvent 重读 Environment（SentinelRuleRefresher）
- **lazy**：@RefreshScope 代理，适合状态观察类（SpringDocStatusBridge）

**@RefreshScope** 是 Spring 让某个 bean 支持配置刷新的注解，**bean** 是 Spring 管理的一个对象实例，**@PostConstruct** 是 bean 创建完成后执行的初始化方法，**Environment** 是应用的整套配置。

这里的坑比较隐蔽：配置刷新时，`@RefreshScope` 做的只是**清掉缓存里旧的 bean 实例**，新的实例要等到**下次有人访问**时才重建。而 Sentinel 的规则注册发生在 bean 创建期（`@PostConstruct`），如果只挂 `@RefreshScope`，就会出现"配置改了，但没人访问这个 bean，新规则就永远不生效"。

所以本项目按场景分两种正确姿势：

- **eager（主动立即）**：不靠懒加载，直接监听 `RefreshScopeRefreshedEvent`（刷新完成时触发的事件），收到事件就立刻重读 `Environment`、重新注册规则（`SentinelRuleRefresher`）。适合"改完要立即执行副作用"的场景。
- **lazy（懒加载）**：用 `@RefreshScope` 代理，等下次访问取新值即可。适合"只用来观察状态"的 bean（`SpringDocStatusBridge`）。

### 2.9 CI 才暴露的两层叠加故障：init SQL 建错库 + Nacos 静默吞异常

本地全绿、CI 上 nacos 启动即崩（unhealthy）——排查最终定位到两层问题叠加：
1. **我们的 init SQL 建错了库**：mysql 官方镜像 entrypoint 执行 initdb 脚本时，
   默认上下文库是 MYSQL_DATABASE（=kuros）；`10-xxx.sql` 末尾的 `USE nacos_config;`
   只作用于自己文件的会话，`20-nacos-schema.sql` 没 USE → Nacos 表全部建进
   kuros 库，Nacos 连的 nacos_config 是空库。本地没暴露是因为老 volume 早于
   init 脚本挂载、当时手动执行时手动指定了库。**多文件 init 脚本每个文件都要
   自带 USE**，SQL 会话不跨文件。
2. **Nacos 的帮凶行为**：主 JdbcTemplate 的数据源绑定靠 SelectMasterTask 对
   config_info 执行 DELETE 成功；表不存在时 BadSqlGrammarException 被 catch
   吞掉只打 warn，不重试不报真错 → 崩溃表象是误导性的 `No DataSource set`
   （先看到 migrate pre check failed，底层都是同一个数据源问题）。
   全新安装同时应设 `NACOS_CONFIG_NAMESPACE_COMPATIBLE_MODE=false`
   （环境变量经 Spring 宽松绑定生效）关掉命名空间迁移——那是 2.x 升级用的，
   官方在 issue #13510 认可全新安装直接关；它还依赖同一条有问题的数据源路径。
**教训**：报错信息会说谎，真正的错误藏在 catch 吞掉的第一现场；CI 与本地的
差异（全新 volume vs 存量数据）本身就是最重要的排查线索。

这是本切片最值得记的一课，两层故障叠在一起，且报错信息在说谎。逐层拆开：

**第一层——我们的 init SQL 建错了库。** mysql 官方镜像在初始化时执行 initdb 脚本，默认的当前库是 `MYSQL_DATABASE`（即 `kuros`）。多文件脚本里，`10-xxx.sql` 结尾写了 `USE nacos_config;`（切换到 nacos_config 库），但这个 `USE` **只对当前这个文件的会话生效，不跨文件**，下一个文件 `20-nacos-schema.sql` 没有再写 `USE`，于是它建表时还停在 `kuros` 库里——Nacos 的表全被建进了 `kuros` 库，而 Nacos 连的 `nacos_config` 库是空的。**本地没暴露**是因为老的存储卷（**volume**：Docker 的持久化数据目录）比这个 init 脚本挂载得更早，当时是手动执行、手动指定了库。**结论：多文件 init 脚本，每个文件都要自带 `USE`，SQL 会话不跨文件。**

**第二层——Nacos 把真正的错吞了。** Nacos 启动时要靠 `SelectMasterTask` 对 `config_info` 表执行一次 `DELETE` 来确认主数据源绑定成功。表不存在时本该抛 `BadSqlGrammarException`（SQL 语法/表结构错误），但这个异常被 `catch` **吞掉**，只打了条 `warn`（警告日志），既不重试也不报真正的错误。结果崩溃时我们看到的是误导性的 `No DataSource set`（先是 `migrate pre check failed`），这些表象都指向"数据源没配"，但根因其实是同一个数据源问题。顺带：全新安装还应设 `NACOS_CONFIG_NAMESPACE_COMPATIBLE_MODE=false`（**命名空间兼容模式**，是 2.x 升级时用的开关）关掉命名空间迁移——官方在 issue #13510 认可全新安装可以直接关，而且它走的正是那条有问题的数据源路径。

**教训**：报错信息会说谎，真正的错误藏在被 `catch` 吞掉的第一现场；而 CI 与本地的差异（全新 volume vs 存量数据）本身就是最重要的排查线索。

## 3. 简历 STAR 写法

**Situation**：单体应用配置硬编码、无服务注册，微服务演进缺少基础设施。

**Task**：引入 Nacos 作为注册中心 + 配置中心，为 Gateway 与服务拆分打地基，
并保证 Nacos 不可用时应用仍能以本地配置降级启动。

**Action**：集成 Spring Cloud Alibaba Nacos discovery/config；设计分层配置策略
（本地 fallback + 远端覆盖）；实现 Sentinel 阈值不重启动态刷新；用 Testcontainers
真实 Nacos 写注册/覆盖/刷新三类集成测试；排掉版本校验器误报、gRPC 端口偏移、
IPv6 解析、MySQL 认证插件四个集成坑。

**Result**：compose 一键起 6 服务，应用注册为健康临时实例；控制台改配置秒级生效；
冒烟脚本纳入注册发现端到端检查；为切片 #9 Gateway 的服务名路由铺平道路。

（**降级启动**：Nacos 挂了，应用也不卡死在启动，而是用本地那份兜底配置照常起来，保证主链路不被配置中心故障拖垮。）

## 4. 原理详解

### 临时实例（ephemeral）心跳机制

注册发生在 `WebServerInitializedEvent`（真实 Tomcat 起来时；MockMvc 的 MOCK 环境
不启动服务器所以永远不会注册 —— 这就是集成测试用 RANDOM_PORT 的原因）。
- 客户端每 5s 发心跳（gRPC 长连接健康检查）
- 15s 无心跳标记不健康，30s 摘除
- 应用正常关闭主动注销；kill -9 靠超时摘除

**ephemeral** 即"临时的、短暂的"，这种实例的存活完全依赖应用主动维持。注册时机是 `WebServerInitializedEvent`（**真实 Web 服务器启动完成**时触发的事件）——所以用 MockMvc（只模拟请求、不真正起服务器，环境标记为 MOCK）时永远不会触发注册，这也是集成测试必须用 `RANDOM_PORT`（**随机端口**：让 Spring 真起一个 Web 服务器并随机分配端口，从而真正触发注册）的原因。

心跳节奏：客户端每 5 秒发一次心跳（走 gRPC **长连接**健康检查，长连接指一条持续保持的连接，不用每次重连）；Nacos 连续 15 秒没收到心跳就标记该实例不健康，30 秒没收到就把它**摘除**（从可用实例列表移除）。应用正常关闭时会**主动注销**；如果被 `kill -9` 强杀（来不及做任何清理），就靠超时机制自动摘除。

### 配置中心长轮询（Long Polling）

客户端 30s 一次长轮询（服务端 hold 住 29.5s，有变更立即返回），
变更到达后客户端拉取新配置 → 发布 RefreshEvent → ContextRefresher 刷新 Environment
→ RefreshScope 清缓存 + 触发事件监听。比短轮询省请求，比 WebSocket 简单可靠。

**长轮询**是配置中心"准实时"下发配置的机制，本质是**拉**（客户端主动来问），但做了优化：客户端发起一次请求，服务端不立刻返回，而是**hold 住**（一直等）最长 29.5 秒——如果这期间配置变了，立即返回；一直没变，到 29.5 秒返回"没变化"，客户端再发起下一轮。这样既避免了**短轮询**（比如每隔几秒问一次，没变化也频繁发请求）的请求浪费，又比 **WebSocket**（双向长连接，需要维护连接状态、更复杂）简单可靠。

配置变更的完整链路：服务端发现配置变了 → 立即响应挂着的客户端 → 客户端拉取新配置 → 发布 **RefreshEvent**（刷新事件）→ `ContextRefresher` 刷新 `Environment` → `RefreshScope` 清掉缓存的旧 bean，并触发事件监听（这就是 2.8 里 eager 路径监听的那个事件）。

### spring.config.import 的优先级

config data import 的属性源**高于** application.properties —— 这正是"本地 fallback、
远端覆盖"的实现机制：同名 key 远端命中，本地不再生效。`optional:` 前缀保证
Nacos 不可用时跳过导入而非启动失败。

**优先级**：配置项冲突时，谁的值生效。`spring.config.import` 导入的属性源优先级**高于**本地的 `application.properties`——这正是"本地兜底、远端覆盖"的实现基础：同名配置项，Nacos 上有就用远端的，Nacos 上没有的就用本地的。

**`optional:` 前缀**：表示"这个导入是可选的"，Nacos 连不上时跳过导入、继续用本地配置启动，而不是直接启动失败。这一条直接支撑了第 3 节 Task 里"Nacos 不可用时应用仍能降级启动"的要求。

## 5. 面试八股文整理

**Q: Nacos 如何感知服务下线？**

A: 分两种。临时实例靠心跳/gRPC 连接断开感知（秒级）；永久实例靠服务端主动健康检查，
不健康只标记不摘除。默认注册的都是临时实例。

（**永久实例**：与临时实例相对，注册后一直保留，不靠心跳维持，应用挂了也不会自动摘除，需要服务端主动健康检查，且不健康时只标记不摘除。默认注册的都是临时实例。）

**Q: Nacos 配置变更是推还是拉？**

A: 长轮询 —— 微妙上的"推拉结合"：客户端拉起长轮询，服务端 hold 到有变更或 29.5s 超时，
变更时立即响应（准实时），客户端再拉全量配置。单纯推需要维护长连接状态，单纯拉延迟高。

**Q: 为什么配置刷新有的用 @RefreshScope 有的用事件监听？**

A: @RefreshScope 是懒重建语义，适合"下次访问时取新值"的状态 bean；
需要"改完立即执行副作用"（如重新 loadRules）的场景必须监听刷新事件主动处理。

**Q: Nacos 与 Eureka 的区别？**

A: Eureka AP 系统、只支持临时实例靠心跳、已停止大版本演进；Nacos 同时支持 CP（Raft，
持久实例）和 AP（Distro，临时实例），自带配置中心，国内生态（SCA）一等公民。

（**AP**：可用性优先，牺牲一致性、保证能一直提供服务；**CP**：一致性优先，保证数据一致、可能短暂不可用。**Raft** 和 **Distro** 是两种分布式一致性算法，分别支撑 CP 和 AP。**Eureka** 是 Netflix 出品的老一代注册中心，已基本停止大版本演进；Nacos 是阿里出品，同时支持两种模式、还自带配置中心，在 Spring Cloud Alibaba 生态里是一等公民。）

## 6. 技术选型对比

| 方案 | 优点 | 缺点 | 结论 |
|---|---|---|---|
| SCA starter（选它） | 声明式集成、自动配置、社区文档全 | 版本矩阵强约束（校验器） | 采用 + 校验器关闭 |
| 原生 nacos-client SDK | 无版本约束 | 手写注册/刷新生命周期，侵入大 | 备选（SCA 真不兼容再换） |
| Nacos 部署 Derby 内嵌 | 零依赖 | 配置数据不可见、难备份 | 弃 |
| Nacos 部署复用 MySQL | 数据可见可备份、少一个容器 | 共享库故障域 | 采用（学习项目够用） |

四个方案对比的是"怎么接入 Nacos、Nacos 数据存哪"：

- **SCA starter**：用 Spring Cloud Alibaba 的依赖包，**声明式**（写配置、加依赖就能用，不用手写逻辑）集成、自动配置、文档全，缺点是版本组合被严格约束（就是 2.1 那个校验器）。采用它，并关掉校验器。
- **原生 nacos-client SDK**：直接用 Nacos 官方客户端，没有版本矩阵约束，但要**手写**注册、刷新的整套生命周期，代码侵入大。作为备选，只有 SCA 真不兼容时才换。
- **Nacos 部署用 Derby 内嵌**：Derby 是内嵌数据库，Nacos 直接用它存配置，零额外依赖，但数据不直观、难备份。弃用。
- **Nacos 部署复用已有 MySQL**：配置数据存进 MySQL，看得见、可备份，还少起一个容器；代价是和业务共用一个数据库的**故障域**（数据库出问题两边一起受影响）。本项目采用，学习项目规模下够用。

## 7. 面试叙事模板

> 30 秒版：
> 我给单体 Spring Boot 项目引入了 Nacos 作为注册中心和配置中心，Boot 4.1 比官方
> 适配的 4.0 高一个 minor，我用"关掉版本校验器 + 真实集成测试验证"的方式赌赢了这个
> 兼容性，避免了整体降级。配置做成分层覆盖：本地全量兜底，Nacos 按需覆盖，
> Sentinel 阈值做到改配置不重启生效。中间踩了 gRPC 端口偏移、客户端服务端版本
> 对齐这些坑，都沉淀成了集成测试。

> 2 分钟版：在 30 秒版基础上展开 2.2 / 2.3 / 2.8 三个坑的细节，
> 以及长轮询和心跳机制的原理（第 4 节）。
