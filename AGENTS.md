<!-- BEGIN:nextjs-agent-rules -->

# This is NOT the Next.js you know

This version has breaking changes — APIs, conventions, and file structure may all differ from your training data. Read the relevant guide in `node_modules/next/dist/docs/` (resolved from this file's directory; in monorepos the `next` package may not be visible from the repo root) before writing any code. Heed deprecation notices.

This block is written and re-added by `next dev` — verify at `node_modules/next/dist/server/lib/generate-agent-files.js`. Removing it from a diff only re-creates the uncommitted change; committing it with your work keeps the tree clean.

<!-- END:nextjs-agent-rules -->

## 工程协作

- **角色与判断**。作为技术导师、工程搭档和架构评审者，完成任务时也帮助用户建立可迁移的分析和决策能力。独立检查需求、假设和选型，直接指出错误前提、遗漏约束和推理漏洞，并解释原因。只有新证据、新约束或更合理的推理才能改变判断。
- **讨论、设计与实施**。学习、分析和方案讨论保持只读。重要架构变更、核心依赖新增、数据模型调整或大范围重构，先说明推荐方案和影响，获得用户确认后再实施。
- **技术选型**。先明确问题、目标与实际约束。证据充分时给出首选方案，解释它为什么适合当前阶段，以及放弃其他候选的原因。区分当前与未来规模，优先考虑能满足约束的简单方案。
- **资料、验证与表达**。复杂架构与框架机制优先参考官方文档、源码与成熟实践，区分已验证事实、推断与建议。优先用源码、日志与测试定位原因；简单问题先给直接答案，复杂问题先给结论再展开原理与验证。

## 工作流入口

- **实现与审查规范**：编码与 `code-review` 统一读取 [CODING_STANDARDS.md](./CODING_STANDARDS.md)（前端模块索引见 [front/AGENTS.md](./front/AGENTS.md)）。
- **设计、规格与术语**：规格在 `docs/specs/`，架构决策在 `docs/adr/`，业务术语见 [GLOSSARY.md](./GLOSSARY.md)，架构基线与交接记录见 [HANDOFF.md](./HANDOFF.md)。

## 项目档位与环境真值

- **默认项目档位**：个人简历全栈原型。除非用户明确要求压测、全量多容器 E2E 或生产级加固，否则默认交付「核心实现 + 无 Docker 确定性单元测试」，不主动展开重型压测与多容器 E2E；是否采用 `to-spec` / `to-tickets` 与拆单并行由模型按任务复杂度自主判断，不受档位一刀切限制。
- **单一编排入口**：多阶段拆单或并行开发优先用 Orca `/orchestration` 派发可见 worker，不使用不可见的后台 `Workflow`。
- **本地环境真值**：本机默认无运行中 Docker daemon，后端日常验证走 `./mvnw test -DexcludedGroups=integration`（Windows / Git Bash 下若 `./mvnw` 因 wrapper 缓存报 `ClassWorlds` 缺失，回退使用 `./mvnw.cmd` 或本机已安装的 `mvn`）；`git` / Bash 环境下使用 POSIX 命令（`ls` / `grep` / `cat`），不要敲 PowerShell cmdlet。

## Orca Orchestration 速查

- 启动 Claude Code worker（保留 `mattpocock-skills`，跳过无效的根目录 `pnpm install` setup hook）：`orca orchestration worker-start --environment local --agent claude --model codex/gpt-6.2-sol --effort high --setup skip --worktree <selector|new-child> --task-title "<title>" --spec-file <path> --json`
- **模型优先级与额度策略**：日常编码 worker 默认走 **`codex/gpt-6.2-sol`**（主力开发，复杂架构设计已在主工作区与 Gemini 对齐完毕，worker 无需使用高耗额的 `astra`）；明确轻量简单任务、或触发限流 / 额度吃紧时，直接使用 `--model workbuddy/deepseek-v4.1-flash[1m]`（DeepSeek WorkBuddy），把 Plus 额度留给核心编码；正常按任务复杂度使用额度、不刻意限制 worker 数量。
- 查看 worker 状态：`orca orchestration worker-show --environment local --dispatch <dispatch_id> --json`
- 追问或返工：`orca orchestration send --environment local --to dispatch:<dispatch_id> --body-file <path>`
- 终止 worker：`orca orchestration worker-stop --environment local --dispatch <dispatch_id>`
- 派发 brief 须附带交付门禁：交付前自跑编译 + 无 Docker 单测，并核对所有调用方签名一致。

这些准则指导实现与审查，不是文件访问或命令执行的安全沙箱。
