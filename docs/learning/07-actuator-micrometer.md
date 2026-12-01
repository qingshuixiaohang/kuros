# 切片 #7：Actuator + Micrometer 应用监控

切片 #7 解决的是"应用跑起来之后，怎么知道它健不健康、跑得快不快"的问题。前面切片 #1 到 #5 解决了业务和并发，这个切片转向**可观测性**——给应用装上仪表盘。它做两件事：一是把应用自带的健康检查端点开放出来，让运维和自动化系统能探活；二是把关键业务行为（发帖）打点计数、计时，让性能趋势可以被监控。它和切片 #8 的 Nacos 配合使用：Nacos 负责"服务在哪"，这里负责"服务活着没、好不好"。

## 1. 架构迁移全景：这个切片改了什么

### 迁移前：只有一个不露细节的健康检查

Actuator 只暴露 `/actuator/health` 且 `show-details=never`，没有自定义业务指标。

**Actuator** 是 Spring Boot 自带的一套"应用自检接口"，暴露一些只读的端点（健康、信息、指标等），相当于应用自带的体检报告。**Micrometer** 是一套"打点"工具——在代码里埋点，记录"发生了多少次、每次多快"，再把数据输出成各种监控格式。迁移前，Actuator 开着但很保守：只给一个 `/actuator/health` 端点，而且 `show-details=never`（不显示细节，只返回一个笼统的 UP/DOWN），也没有针对业务行为的自定义指标，等于没真正用起来。

### 迁移后：端点开放 + 业务打点 + 存储连通性检查

- 暴露 health、info、metrics、prometheus 四个端点
- 自定义帖子发布计数器（Counter）和发布耗时计时器（Timer）
- 自定义 StorageHealthIndicator 检查存储策略连通性

`prometheus` 端点是把指标以 **Prometheus**（一套开源的监控和告警系统）能抓取的格式暴露出来，配合 **Grafana**（把监控数据画成图表的面板工具）就能看到趋势图。**Counter** 是"只增不减的计数器"，用来统计总量；**Timer** 是"计时器"，记录每次操作耗时，并能自动算出 p50/p95/p99（**百分位**：把耗时从小到大排，p95 表示 95% 的请求都在这个耗时以内，用来衡量"大部分请求有多快"，比平均值更能反映用户体验）。

### 变更清单

| 文件 | 变更 |
|---|---|
| `MetricsConfig.java` | 新建：Counter + Timer Bean |
| `StorageHealthIndicator.java` | 新建：检查存储策略连通性 |
| `PostPublishingService.java` | 注入 Counter/Timer，publish() 中埋点 |
| `application.properties` | 扩展暴露端点 + 应用信息 |

## 2. 关键难点解析

### 难点：Spring Boot 4.x Health 包迁移（破坏性变更）

Spring Boot 4.x 将 Health 相关类从 `org.springframework.boot.actuate.health` 迁移到了
`org.springframework.boot.health.contributor`。这是一个重大破坏性变更。

```java
// Spring Boot 3.x
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

// Spring Boot 4.x
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
```

**破坏性变更**：升级大版本时，老代码直接编译不过或行为变了，必须手动改代码才能迁移。**HealthIndicator** 是一个接口，实现它就能告诉 Actuator "我这个组件（比如存储、数据库）现在健康不健康"，健康检查结果里会带上它。

这段的意思是：光看代码里 `import` 的包路径就变了，如果照搬 Spring Boot 3.x 的写法，引用的类根本找不到，编译失败。这类变更不看源码或不看升级公告根本发现不了，是本切片唯一真正的技术难点——不是设计难题，而是**版本升级带来的迁移成本**。对应地，"为什么迁移"见第 5 节的八股问答。

### 难点：Counter vs Timer 使用场景

两者都是 Micrometer 的指标类型，但衡量的东西不同，选错会导致监控数据没有意义：

- **Counter（计数器）**：只增不减，用于统计总量（如总发帖数）。发帖是"发生了 N 次"，用计数器最自然。
- **Timer（计时器）**：记录每次操作的耗时和次数，自动计算 p50/p95/p99。想观察"发帖有多快、慢请求占比多少"，用计时器。

一句话区分：**统计"发生了多少次"用 Counter，统计"每次多快"用 Timer。**

## 3. 简历 STAR 写法

**Action**：增强 Actuator 配置，添加自定义业务指标（帖子发布计数器和耗时计时器），
实现 StorageHealthIndicator 检查存储连通性。健康检查结果接入 K8s 探针。

**Result**：运维可以通过 Prometheus + Grafana 监控发帖速率和性能趋势，
存储故障时健康检查自动返回 DOWN，K8s 自动重启 Pod。

（**K8s 探针**：Kubernetes 会周期性地访问健康检查端点来判断 Pod 是否存活；**DOWN** 是健康检查不健康的返回状态，一旦返回 DOWN，K8s 会认为这个 Pod 出了问题并自动重启它，不用人工介入。**Pod** 是 K8s 里运行应用的最小单元。）

## 4. 原理详解

**StorageHealthIndicator** 的工作方式是实现 `HealthIndicator` 接口，在里面去检测存储策略（切片 #2 的 MinIO 对象存储）能不能连通——尝试连接一次，成功就报告 UP，失败就报告 DOWN 并带上失败原因。这样健康检查端点返回的就不只是"应用活着"，而是"应用活着、而且它依赖的存储也是通的"，排查存储故障时一眼就能看出来。

埋点流程是：`PostPublishingService` 注入了 Counter 和 Timer 两个 Bean，在 `publish()` 方法里，发帖开始时记一下计时、发帖成功时把计数器加一、记下这次耗时。这些数据通过 `prometheus` 端点被 Prometheus 定期抓取，再由 Grafana 画成"发帖速率趋势""发帖耗时分布"这类图表，运维据此判断系统健康状况和性能变化。

## 5. 面试八股文整理

**Q: Counter 和 Gauge 的区别？**

A: Counter 只增不减（如总发帖量），**Gauge**（**仪表盘/瞬时值**：反映某一时刻的当前值，可增可减）可增可减（如当前在线用户数）。
Counter 用 `increment()`，Gauge 用 `set()` 或注册一个 lambda。

**Q: Spring Boot 4.x 的 Health 包为什么迁移？**

A: Spring Boot 4 对 actuator 做了模块化重构，health 子系统独立为 `spring-boot-health` 模块，
不再强依赖 actuator。这样只需要健康检查的项目可以不引入完整 actuator。

（**模块化重构**：把一个大模块拆成若干独立小模块，各模块可单独引用。好处是"用多少引多少"——只想要健康检查的项目不用拖上整个 actuator。包路径从 `actuate.health` 变成 `health.contributor`，正是这次拆分的结果。）

## 6. 技术选型对比

| 指标类型 | 用途 | 本项目使用 |
|---|---|---|
| Counter | 总量统计 | posts.published.total |
| Timer | 耗时统计 | posts.publish.duration |
| Gauge | 当前状态 | 未使用（暂无需要监控的动态值） |

三种 Micrometer 常用指标里，本项目发帖场景天然对应"总量 + 耗时"，所以用了 Counter 和 Timer；Gauge 适合监控"会上下波动的瞬时值"（如当前在线人数、队列积压数），本项目当前没有这类需要监控的动态值，所以暂未使用，留着以后有需要再加。

## 7. 面试叙事模板

> 我增强了 Spring Boot Actuator 配置，添加了自定义业务指标。
> 帖子发布用 Counter 统计总量、Timer 统计耗时，数据可以通过 Prometheus 采集。
> 还实现了 StorageHealthIndicator 检查存储策略连通性，
> 存储故障时健康检查返回 DOWN，K8s 会自动重启 Pod。
> 这里有个坑：Spring Boot 4.x 把 Health 类从 actuate.health 迁移到了 health.contributor 包，
> 不看源码根本不知道这个破坏性变更。
