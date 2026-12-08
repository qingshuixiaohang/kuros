# 实现与代码审查共用规范（CODING_STANDARDS）

本文件供编码实现与 `code-review` / PR 审查共同读取，与 [AGENTS.md](./AGENTS.md) 的工程协作流程配合使用。

## 1. 复用与边界契约

1. **新增公共能力前，先沿调用路径搜索同类实现**。前端从 `front/AGENTS.md` 的模块索引开始；后端先看同模块及 `shared/`。存在相近候选但选择新建时，解释契约或职责差异。
2. **不绕开既有 Domain / Repository 批量方法重复手写 SQL**。批量状态流转（如 `markApplied`）、公共查询和统计优先复用既有组件与仓储契约，避免逻辑分叉。
3. **新增判空、默认值、配置清洗或 `catch` 前，确认输入来源和真实契约**（校验、类型、schema、调用方）。只处理真实可能的失败；必要配置缺失明确报错，合法可选配置可用有依据的默认值。
4. **外部输入用 `unknown` 表达未验证状态并在边界收窄**；内部代码复用已建立的契约。TypeScript 类型不是外部数据的运行时保证。

## 2. 抽象与异常处理

5. **抽象用于封装真实重复、变化边界、外部依赖或复杂性**。先考虑直接实现；新增接口、策略或工厂需说明当前用途，调用点数量本身不构成理由。
6. **`catch` 用于恢复、清理、转换边界错误或补充必要上下文**；没有处理策略时让异常到达已有处理层。修改异常行为前先读该模块的异常处理器与调用方。
7. **按业务顺序组织主路径**，以准确命名和适当提取降低跳转；注释解释约束与取舍。遵守现行 lint，审查时关注嵌套背后的复杂性，不为层数机械拆方法。

## 3. 异步队列与状态机纪律

8. **异步队列与收件箱必须定义毒消息隔离与终态清理**。消费 `PENDING` / `PAUSED` 等状态机时，单条异常/`PAUSED` 记录不得阻塞同分区或同批后续正常消息；`APPLIED` / `RESOLVED` 等终态行必须定义有界保留期或清理策略。

## 4. Spring 装配、测试与交付门禁

9. **改动聚焦已授权结果；保留必要的安全检查、失败语义和测试**。范围外的整理另记任务；更新既有测试断言前须核实契约或种子数据变化并说明原因。
10. **Spring Bean 构造与工厂方法纪律**：多构造函数 Spring Bean 必须显式标注 `@Autowired` 指定注入构造；`@Configuration` 类上不依赖实例字段的 `@Bean` 工厂方法优先声明为 `static`，避免与同配置类的构造注入形成循环依赖。
11. **无 Docker 门禁与集成测试标记**。`kuros-backend` 的 `@SpringBootTest` 测试和各模块依赖 Docker 或 Testcontainers 的测试类须标注 `@Tag("integration")`。`kuros-gateway` 使用进程内 `StubBackend` 的无 Docker WebFlux 测试省略该标记，使 `Gateway tests` 作业通过 `./mvnw test -DexcludedGroups=integration` 验证真实 Netty HTTP 路由与限流。
12. **禁止假绿灯测试**：验证路由、分片或 ID 传递的单测必须 stub 非零/非默认值（防止 Mockito 默认返回 `0`/`false`/`null` 误过）；概率衰减或条件分支测试必须同时覆盖命中与保护两侧路径。
13. **Orca Worker 交付前自检门禁**：交付前必须在当前分支自跑编译与无容器验证（后端 `./mvnw test-compile && ./mvnw test -DexcludedGroups=integration`，前端 `npm run lint && npx tsc --noEmit && npm run test`），并沿所有调用方核对方法签名与状态流转一致性。
