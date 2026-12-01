# 23 · MinIO 源码构建与 Compose 启动验收

> 提交范围：CI 中 MinIO 镜像 401 的定位、源码构建替代方案，以及全栈暴露的 user profile 缺失修复。
>
> 对应 ADR：[0008-build-minio-from-source.md](../adr/0008-build-minio-from-source.md)

这篇讲一个基础设施问题：CI（持续集成，自动跑测试和构建的流水线）里用的对象存储镜像拉不下来，导致整套验收链路断了。在 Kuros 里，MinIO（对象存储，类似网盘，用来存图片）承担图片存储，开发环境靠 Compose 一键拉起，后端的集成测试靠 Testcontainers（测试时自动起真实容器的库）跑真实容器。两者原本都从同一个官方镜像 `quay.io/minio/minio:latest` 拉 MinIO。镜像拉取返回 401（未授权）后，部署冒烟和后端 MinIO 集成测试全做不了。这次的解法是：不换存储实现，改成在仓库里从固定上游版本编译 MinIO，让 Compose 和 Testcontainers 共用同一个 Dockerfile。修好 MinIO 后，CI 又暴露出 user 服务漏配 profile 的问题，一并修掉。

## 一、架构迁移全景

**问题怎么来的。** CI 原来从 `quay.io/minio/minio:latest` 拉取 MinIO 镜像。镜像拉取返回 401 后，部署冒烟（用 Compose 起一套完整环境验证能不能跑通）和后端 MinIO 集成测试（Testcontainers 起真实 MinIO 容器测存储逻辑）都无法完成，整条验收链路卡死。

**怎么解的。** 项目保留现有 MinIO、S3 API（MinIO 兼容的 S3 对象存储接口）、Java SDK 和数据卷，不换实现。改为在仓库的 `docker/minio/Dockerfile` 里，从固定上游版本编译 MinIO。这样镜像来源不再依赖那个 401 的分发渠道。

**让两种容器消费者用同一个构建定义。** Compose（开发环境部署）和 Testcontainers（后端集成测试）共用这份 Dockerfile，降低"开发环境、集成测试、部署验收用不同镜像、行为不一致"的风险。镜像的 Go builder（Go 语言的编译环境）和 Alpine runtime（最终运行容器用的轻量 Linux）都固定到多架构 digest（镜像的精确指纹，比标签更稳）。健康检查改为访问 MinIO 的 HTTP readiness endpoint（就绪探针，告诉外界"我准备好了"的 HTTP 接口）。

**MinIO 修好后又暴露出第二个问题。** CI 继续跑下去，发现 `user` 服务收到了开发验证码，但没有 Spring profile（Spring 的配置档，决定加载哪套配置）。项目的 DevCodeSafetyValidator（开发验证码安全校验器，防止开发验证码泄露到非开发环境）按设计拒绝启动。根因是 Compose 只为 `user` 默认设置了 `dev` profile，却漏传了环境变量。修法是：Compose 给 `user` 默认设 `dev` profile，并提供 `USER_SPRING_PROFILES_ACTIVE` 环境变量覆盖入口；安全校验器保持 fail-fast（快速失败，有问题就拒绝启动），不改它的规则。

## 二、关键难点解析

**1. 区分"镜像拉取失败"和"MinIO 服务故障"。** 401 出现在镜像分发环节（拉镜像这一步就没拿到），不是 MinIO 服务本身坏了。现有 S3 接口和存储代码都不是根因，不能被表象误导去改业务代码。

**2. 让两种容器消费者用同一个构建定义。** Compose 部署和 Testcontainers 后端测试都从仓库 Dockerfile 构建 MinIO，避免"只修了一条链路、另一条还是坏的"。共用一个 Dockerfile，两边行为一致。

**3. 固定所有可变构建输入。** MinIO 使用明确的 release 版本，Go 和 Alpine 基础镜像都固定 manifest digest。为什么不只 pin 标签？因为版本标签可能被上游重新指向不同镜像，digest 固定实际的多架构 manifest，CI 复跑时用相同的构建输入，更容易复现差异、定位问题。

**4. 让失败继续暴露后续问题，而不是绕过。** MinIO 修复后部署阶段继续往下跑，才顺带发现了 user 服务的 profile 配置遗漏。正确做法是保留安全校验器、修正 Compose 的 profile 配置，让开发配置和校验规则保持一致，而不是放宽安全规则去掩盖问题。

**5. 区分本地限制和代码失败。** 本机没有 Docker daemon（Docker 的后台服务），无法运行真实容器测试；CI 的 Docker runner 完成了源码构建、MinIO 集成测试和全栈验收。本地跑不了不代表代码有问题，要把环境限制和真实失败分开看。

## 三、简历 STAR 写法

**Situation（情境）**：CI 的 Compose 部署冒烟和 MinIO Testcontainers 测试，都因为拉取官方 MinIO 镜像返回 401 而失败，整条验收链路断了。

**Task（任务）**：保留现有 S3 集成，恢复可复现的开发、集成测试与 Compose 验收链路。

**Action（行动）**：固定 MinIO 源码版本和 builder/runtime 的 digest；创建仓库 Dockerfile；让 Compose 和 Testcontainers 共用它；把 readiness 检查改成 HTTP endpoint。随后根据 CI 暴露的真实启动错误，给 Compose 的 user 服务设置默认 dev profile 与环境变量覆盖入口，不改安全校验器。

**Result（结果）**：CI 全量后端测试、前端检查、用户与 Gateway 测试及全栈 Compose 验收通过。部署覆盖了健康检查、认证冒烟、文件持久化、CDC（数据库变更捕获，见 README）和服务重启后复验。完整最终验证见 CI run `39396909433`。

## 四、原理详解

```mermaid
flowchart LR
  S[固定 MinIO release] --> G[Go builder 编译]
  G --> B[轻量 Alpine runtime]
  B --> C[Compose 服务]
  B --> T[Testcontainers 集成测试]
  C --> H[HTTP readiness]
  C --> U[user 服务 dev profile]
  U --> A[健康检查与认证冒烟]
```

**构建分两个阶段。** 第一阶段是 Go builder：下载固定版本的 MinIO 源码，用 Go 编译出 MinIO 可执行文件。第二阶段是 Alpine runtime：一个轻量的基础镜像，只安装 CA 证书（让容器能做 HTTPS）并把编译好的二进制复制进来，减少最终镜像的体积和内容。这是 multi-stage build（多阶段构建）的典型用法——编译环境和运行环境分开，最终镜像不带编译工具。

**配置和契约保持不变。** `MINIO_*` 配置、数据卷和 S3 端口都沿用现有契约，只换镜像来源，不换接口和数据布局。

## 五、面试八股文整理

**问：为什么不换成另一个 S3 兼容对象存储？**

问题出在 CI 镜像分发链路，不在存储实现。保留 MinIO 可以维持现有 SDK、数据布局和开发习惯，替换会扩大改动范围。源码构建让当前 CI 恢复可用，同时把生产维护风险（MinIO 上游已归档）明确记录为后续架构评估项，而不是偷偷换掉。

**问：为什么 pin 基础镜像 digest？**

版本标签可能被上游重新指向不同镜像，今天拉的和明天拉的虽然标签一样、内容却不同。digest 固定实际的多架构 manifest，CI 复跑时用相同构建输入，更容易复现差异、避免"昨天能过今天不能过"的玄学问题。

**问：为什么保留 DevCodeSafetyValidator，而不是放宽它让服务启动？**

它正确拒绝了"profile 为空却注入开发验证码"这种危险配置。问题出在 Compose 漏传 profile，应该修正调用环境（补上默认 dev profile），不能放宽启动安全规则去掩盖配置遗漏。修环境，不修规则。

## 六、技术选型对比

| 方案 | 优点 | 代价与限制 | 结论 |
|---|---|---|---|
| 继续拉取官方预构建镜像 | 构建快，配置简单 | 当前 CI 返回 401，拉不到 | 不可用于当前验收链路 |
| 改用社区 S3 兼容镜像 | 通常可直接拉取，保留 S3 协议 | 更换上游与镜像来源，需评估兼容和维护 | 本次未选 |
| 从固定 MinIO 源码构建 | 保留现有 S3 实现和接口，构建输入可固定 | 首次编译较慢；上游已归档，缺少持续维护保证 | 用于当前开发和 CI |

## 七、面试叙事模板

**30 秒版**：我修复了对象存储的 CI 验收链。MinIO 镜像拉取 401 后，我保留 S3 集成，从固定上游版本构建本地镜像，并让 Compose 与 Testcontainers 共用 Dockerfile。修复后 CI 又暴露 user 服务漏传 dev profile，我修了 Compose 默认值并保留安全校验器。最后全栈的健康、认证、持久化、CDC 和重启复验全部通过。

**2 分钟版**：项目的 MinIO 服务和集成测试都依赖同一个官方容器镜像，但 CI 拉取时收到 401。因为失败发生在镜像分发环节，而项目已经围绕 MinIO 的 S3 API 建好了接口，我选择固定源码版本构建镜像，没有扩大范围去替换存储实现。我在 multi-stage Dockerfile 里固定了 Go 和 Alpine 的 manifest digest，并让 Compose 与 Testcontainers 共享同一个构建定义。MinIO 启动后，部署的健康检查开始暴露 user 服务另一处配置遗漏：Compose 注入了开发验证码，却没有激活 dev profile，安全校验器因此按设计拒绝启动。我只在 user 的 Compose 服务加了默认 profile 和覆盖变量，没有改安全规则。完整 CI 最终通过了后端全量测试和全栈验收。因为 MinIO 上游已归档，这个镜像仅支持当前开发与 CI，生产环境仍需单独评估维护和安全更新来源。

## 八、已知限制

MinIO 上游仓库已归档（停止维护）。本次源码构建解决的是当前开发、集成测试和 Compose 验收的镜像可用性问题；它不提供持续安全维护承诺，生产环境的对象存储方案仍需单独评估维护和安全更新的来源。
