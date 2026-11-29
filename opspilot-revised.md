# OpsPilot — AI 驱动的 SSH 智能运维工作台：架构设计与研发任务拆解

> 本文档为 **OpsPilot** 个人全栈项目的系统架构设计书与工程任务拆解清单（WBS，非时间排期）。聚焦模块边界、核心状态机、协议约定、数据库建模、并发安全与落地任务清单，可直接作为编码实施蓝图。

> 实施状态更新（2026-11-24）：下列研发任务已完成代码实现和本地验证，详见 [实施与验收记录](docs/implementation-status.md)。真实 Anthropic 服务验收仍需有效 API 密钥。

---

## 1. 系统全景与核心架构设计

### 1.1 技术栈映射

| 层次 | 核心技术 | 职责定位 |
| :--- | :--- | :--- |
| **前端工作台** | Vue 3 / Pinia / Tailwind CSS | 单页工作台、状态同步、审批交互、事件流渲染 |
| **专业组件** | xterm.js / Monaco Editor | 伪终端交互与断线回放、远程配置文件/脚本编辑与 Diff |
| **接入与安全** | Spring Boot 3.5 / WebSocket / JWT | REST API、双通道 WebSocket、鉴权拦截与凭据加密 |
| **AI 编排层** | Spring AI 1.0 (Anthropic) | 底层 `ChatModel` 调用、自研 Agent 循环、四级上下文压缩、Token 记账 |
| **SSH 基础设施** | sshj | 长生命周期 SSH 连接池、PTY 伪终端、SFTP、只读探针 Exec、环形缓冲 |
| **数据与持久化** | MySQL 8.x / MyBatis-Plus | 事件溯源存储、任务快照、审批状态机、恢复点与账单落库 |

### 1.2 逻辑架构分层图

```text
+-----------------------------------------------------------------------------------+
|                            Vue 3 智能运维工作台 (Frontend)                           |
|  [xterm.js 终端面板]  [Monaco 远程文件/Diff]  [Agent 对话/事件流]  [审批与Token面板]    |
|  Pinia Stores: AuthStore | HostStore | TerminalStore | AgentStore (Seq去重+补拉)     |
+-----------------------+-----------------------------------+-----------------------+
                        | REST (JWT)                        | WebSocket (JWT)
                        | 资产/审批/事件补拉/SFTP              | /ws/terminal  &  /ws/agent
+-----------------------v-----------------------------------v-----------------------+
|                          Spring Boot 3.5 接入与控制层                               |
|  [Auth & Host API] [Task & Event Pull API] [Approval API] [WS Session Router]     |
+-----------------------------------+-------------------------------+---------------+
                                    |                               |
          +-------------------------v---------+       +-------------v---------------+
          |      自研服务端 Agent 编排引擎      |       |     解耦式 SSH PTY 引擎      |
          | - AgentLoopOrchestrator (25步循环) |       | - SshSessionManager (长驻)   |
          | - TerminationGuard (防早停判定)    |       | - PtyChannelWrapper (sshj)  |
          | - ToolDispatcher (手动工具分发)    +------>+ - ProbeExecExecutor         |
          | - ApprovalGate (持久化审批单) |       | - TerminalRingBuffer (回放)  |
          | - RiskPolicyEngine (正则分级)      |       | - SftpFileService (Monaco)  |
          | - ContextCompressor (4级压缩)      |       +-------------+---------------+
          | - EventStorePublisher (先库后推)   |                     | SSH / PTY / SFTP
          | - TokenAccountingService (独立记账)|                     v
          +-----------------+-----------------+             [ 目标 VPS 集群 ]
                            | Anthropic API
                            v
                 [ Spring AI 1.0 ChatModel ]
                            |
+---------------------------v-------------------------------------------------------+
|                        MySQL 8.x + MyBatis-Plus 持久化层                            |
| sys_user | ssh_host | ssh_session | agent_task | agent_event | tool_approval      |
| tool_execution | agent_checkpoint | llm_token_usage                                                |
+-----------------------------------------------------------------------------------+
```

### 1.3 关键并发与线程模型设计

隔离四类线程池：SSH 读取、模型调用和远端工具执行均不得占用 Web 容器线程，等待人工审批也不占用工作线程。

1. **Web / WebSocket I/O 线程（Tomcat/Netty 默认）**：仅做快速参数校验、入库、提交审批决议或投递任务通知，**严禁**执行 SSH 命令或 LLM 同步调用。
2. **Agent 工作线程池（`agentExecutor`）**：用有界线程池运行任务步骤；遇到审批时持久化工具调用与循环位置、释放线程。决议提交后，从原工具调用继续，不让模型重新生成参数。
3. **SSH 流读取线程池（`sshStreamReaderExecutor`）**：每个活跃的 SSH PTY 会话绑定一个守护读取线程，持续读取 `InputStream`，写入 `TerminalRingBuffer` 并广播给当前挂载的 WebSocket 连接。
4. **调度与守护线程池（`opsScheduler`）**：负责审批超时扫描、待处理任务调度和空闲会话回收。

### 1.4 推荐工程目录结构

```text
opspilot/
├── opspilot-backend/
│   └── src/main/java/com/opspilot/
│       ├── config/             # Security, JWT, WebSocket, ThreadPool, SpringAI 配置
│       ├── common/             # 统一响应、异常体系、加密工具(AES-GCM)、常量
│       ├── auth/               # 登录、JWT 签发与校验
│       ├── host/               # VPS 资产管理、连通性测试、系统状态采集、SFTP 服务
│       ├── ssh/                # 解耦式 Shell 核心：SessionManager, PtySession, RingBuffer, ProbeExecExecutor
│       ├── agent/
│       │   ├── core/           # AgentLoopOrchestrator, LoopState, TerminationGuard
│       │   ├── tool/           # ToolRegistry, AgentTool 接口及具体工具实现
│       │   ├── approval/       # ApprovalService, ExecutionDispatcher, RiskClassifier
│       │   ├── context/        # ContextAssembler, FourTierCompressor, TokenEstimator, CheckpointService
│       │   ├── event/          # AgentEventPublisher, SequenceGenerator, MessageReconstructor
│       │   └── billing/        # TokenAccountingService
│       ├── ws/                 # TerminalWsHandler, AgentWsHandler, WsPushRegistry
│       └── domain/             # Entity, Mapper (MyBatis-Plus), DTO, VO
└── opspilot-frontend/
    └── src/
        ├── api/                # Axios 封装、REST 接口定义
        ├── stores/             # Pinia: auth, host, terminal, agent, approval, editor
        ├── ws/                 # 终端 WS 客户端、Agent WS 客户端（含重连、去重、缺口补拉）
        ├── components/
        │   ├── terminal/       # xterm.js 封装、会话切换栏
        │   ├── editor/         # Monaco Editor 远程文件树与 Diff 视图
        │   ├── agent/          # 消息流、工具调用折叠卡、审批交互卡、压缩点分隔线
        │   └── metrics/        # 主机探针面板、Token 账单面板
        └── views/              # 主工作台布局、主机管理、任务历史
```

---

## 2. 核心数据模型与 MySQL Schema 设计

所有文本大字段使用 `LONGTEXT` + `utf8mb4_unicode_ci`；核心状态流转必须支持乐观锁（`version` 或条件 `UPDATE`）。

### 2.1 资产与会话域

- **`sys_user`（用户表）**
  - 字段：`id`, `username` (UK), `password_hash`, `status`, `created_at`, `updated_at`
- **`ssh_host`（VPS 主机资产表）**
  - 字段：`id`, `user_id`, `name`, `hostname`, `verified_host_key`, `port`, `username`, `auth_type` (`PASSWORD`/`PRIVATE_KEY`), `encrypted_secret` (AES-256-GCM 密文), `secret_iv`, `encrypted_passphrase`, `os_info_json` (最近一次采集的 OS/CPU/Mem/Disk 快照), `last_seen_at`, `created_at`
- **`ssh_session`（持久化的终端会话元数据表）**
  - 字段：`id` (UUID/Snowflake), `user_id`, `host_id`, `title`, `status` (`ACTIVE`/`DISCONNECTED`/`CLOSED`), `cols`, `rows`, `last_active_at`, `created_at`, `closed_at`
  - 说明：即使前端关闭，只要后台 `sshj` PTY 仍在运行，状态保持 `ACTIVE`，供重连挂载。后端或 SSH 连接重启时原 PTY 标为断开，新代次不得沿用旧偏移。

### 2.2 Agent 任务、事件与恢复域

- **`agent_task`（Agent 排障任务表）**
  - 字段：`id`, `user_id`, `host_id`, `ssh_session_id`, `title`, `user_goal`, `status` (`RUNNING`/`WAITING_APPROVAL`/`COMPLETED`/`FAILED`/`CANCELLED`/`MAX_STEPS_REACHED`/`NEEDS_RECONCILIATION`/`WAITING_USER`/`INSUFFICIENT_EVIDENCE`), `current_step` (0~25), `max_steps` (默认 25), `last_seq_no` (当前已落库最大事件序号), `config_snapshot_json` (核心：**任务创建时打快照**，固化模型名、temperature、maxTokens、systemPrompt 版本、审批策略、风险正则规则集快照、目标主机基础画像), `created_at`, `updated_at`, `finished_at`
- **`agent_event`（事件溯源核心表 — 先入库再推送）**
  - 字段：
    - `id` (PK)
    - `task_id` (索引)
    - `seq_no` (任务内严格单调递增 `BIGINT`，**联合唯一索引 `uk_task_seq (task_id, seq_no)`**)
    - `event_type` (`USER_MESSAGE`, `ASSISTANT_TEXT`, `TOOL_CALL`, `TOOL_RESULT`, `APPROVAL_REQUIRED`, `APPROVAL_RESOLVED`, `CONTEXT_COMPRESSED`, `SYSTEM_NOTICE`, `TASK_STATUS_CHANGED`, `ERROR`)
    - `step_no` (所属循环步数 1~25)
    - `llm_call_id` (可空，关联单次模型调用，便于溯源与去重记账)
    - `tool_call_id` (可空，**严格配对 `TOOL_CALL` 与 `TOOL_RESULT`**，加索引 `idx_task_tool_call (task_id, tool_call_id)`)
    - `payload_json` (结构化内容，如文本、工具名、入参 JSON、执行输出、退出码、审批摘要)
    - `created_at`
- **`agent_checkpoint`（上下文压缩恢复点表）**
  - 字段：`id`, `task_id`, `checkpoint_seq_no` (该恢复点覆盖截止到的 `agent_event.seq_no`), `compression_tier` (`TIER_3`/`TIER_4`), `summary_markdown` (结构化排障摘要：已确认事实、已执行变更、当前假设、待验证项), `estimated_tokens`, `created_at`

### 2.3 审批与计费域

- **`tool_approval`（工具执行审批工单表）**
  - 字段：
    - `id` (UUID)
    - `task_id`, `step_no`, `tool_call_id` (UK)
    - `tool_name` (`ssh_exec`, `sftp_write_file` 等)
    - `command_or_args_json` (冻结主机身份、执行账号、工具版本和完整参数，任一项改变即重新审批)
    - `risk_level` (`LOW`/`MEDIUM`/`HIGH`/`CRITICAL`)
    - `matched_rules_json` (命中的风险正则规则名与说明)
    - `status` (`CREATED` -> `PENDING_APPROVAL` -> `APPROVED` / `REJECTED` / `TIMED_OUT`)
    - `reviewer_id`, `reviewer_comment` (审批人备注/拒绝理由)
    - `expire_at` (超时时间戳)
    - `decided_at`, `created_at`, `updated_at`
- **`tool_execution`（独立于审批决议的执行记录）**
  - 字段：`task_id`, `tool_call_id`（联合唯一）, `approval_id`, `status`, `claimed_at`, `finished_at`, `result_summary`。状态与重启判定详见模块 D。
- **`llm_token_usage`（Token 独立记账表）**
  - 字段：
    - `id`
    - `llm_call_id` (**唯一索引 `uk_llm_call_id`**，确保同一模型响应拆分成多条 `agent_event` 时绝不重复记账)
    - `task_id`, `user_id`, `step_no`
    - `call_purpose` (`AGENT_STEP` / `CONTEXT_SUMMARY`)
    - `model_name`
    - `input_tokens`, `output_tokens`, `cache_creation_tokens`, `cache_read_tokens`, `total_tokens`
    - `latency_ms`, `created_at`

---

## 3. 核心子系统深度架构设计与任务拆解

以下按模块拆分，每个模块包含**架构设计要点**与**原子级工程任务（Checklist）**。

---

### 模块 A：基础底座、认证安全与主机资产管理

#### 架构设计要点
- **无状态 JWT + WebSocket 鉴权**：REST 接口通过 `Authorization: Bearer <token>` 认证；WebSocket 连接因浏览器原生 API 不支持自定义 Header，采用「一次性短时 Ticket 换取（推荐：`POST /api/auth/ws-ticket`，30s 有效，单次消费）」或 Subprotocol 传递，避免 JWT 明文暴露在 URL 日志中。
- **凭据加密存储**：使用服务端主密钥（环境变量注入）+ `AES-256-GCM` 对 VPS 密码、SSH 私钥、Passphrase 加密入库，每条记录独立随机 `IV`。
- **接入边界**：通过可信渠道核对 SSH 主机指纹，变化时拒绝连接。REST、WS 订阅、终端输入和审批均校验具体资源归属。Agent 使用独立低权限账号；日志与模型输入先限量、脱敏，再持久化或发送。
- **主机状态采集（无 Agent 侵入）**：用户主动采集或逐次批准 Agent 探针后，通过轻量 SSH Exec 执行单条组合只读探测脚本（采集 `uname -a`, `uptime`, `free -m`, `df -h`, `nproc`, `/proc/loadavg`），解析为结构化 JSON 存入 `ssh_host.os_info_json`，同时作为 Agent 任务的初始环境上下文。
- **SFTP 文件桥接（服务 Monaco Editor）**：基于 `sshj` 的 `SFTPClient` 提供目录列举、文件读取（限制单文件上限如 2MB 防 OOM）、原子写回（写临时文件再 rename，写前可选自动备份 `.bak`）。

#### 任务拆解
- [x] **A1. 工程骨架与基础配置**：搭建 Spring Boot 3.5 + MyBatis-Plus + Flyway/Liquibase 数据库迁移脚本 + 全局统一异常与响应封装。
- [x] **A2. JWT 认证与 WS Ticket 机制**：实现登录、Token 签发/校验过滤器、一次性 WebSocket Ticket 签发与校验缓存。
- [x] **A3. 密钥加密组件**：实现 `AesGcmCryptoService`，封装加密/解密与密钥格式校验单元测试。
- [x] **A4. 主机资产 CRUD 与连通性探测**：实现主机增删改查、SSH 握手连通性测试接口、系统状态指标采集解析器（`HostTelemetryCollector`）。
- [x] **A5. SFTP 文件管理 API**：实现远程目录浏览、文件内容读取、内容保存（含权限保留与大文件/二进制文件拦截）。

---

### 模块 B：解耦式 SSH PTY 引擎与终端会话管理

#### 架构设计要点
核心原则：**Shell 生命周期独立于 WebSocket 生命周期**，且**人工交互终端流与 Agent 自动化命令流严格隔离或受控协同**。

1. **双通道设计**：
   - 人工交互保留独立 PTY，供 xterm.js 使用；多端可观察，只有控制端可以输入。
   - Agent 不接入人工终端，首版用独立低权限 SSH Exec 执行服务端登记的固定探针；各次调用不继承上次的目录或环境变量。
2. **环形缓冲回放（`TerminalRingBuffer`）**：
   - 底层使用固定容量 `byte[]`（如 512KB）配合单调递增全局字节偏移量 `long writeOffset`（从 0 开始累加）。
   - 重连协议：前端重连携带上次消费到的 `lastOffset`。
     - 若 `writeOffset - lastOffset <= capacity`：精确切片补发 `[lastOffset, writeOffset)` 字节，零丢失、零重复。
     - 若断线期间输出超过缓冲区容量（发生覆写）：全量回放当前缓冲区最新 512KB，并附带 `truncated: true` 标记提示前端。
   - **UTF-8 多字节截断保护**：从环形缓冲起点回放时，跳过开头的 UTF-8 续字节（`10xxxxxx`），避免首字符乱码。
3. **非交互探针执行协议**：
   - 模型仅提交探针 ID 和有界选项，不接收自由 Shell 文本；执行器核对审批绑定后才开通道。
   - 流式限量收集标准输出、标准错误与退出状态；断线或超时而未获可信结果时记录 `UNKNOWN`。关闭通道不等于远端进程已停止。
   - 首版无需 PTY 哨兵。若后续确需跨命令 Shell 状态，另行评估专用 PTY；管道中的子 Bash 不保留父 Shell 的目录和环境。

#### 任务拆解
- [x] **B1. `SshSessionManager` 注册表**：维护 `sessionId -> ManagedSshSession` 内存映射，实现连接保活（SSH KeepAlive）、空闲超时清理与优雅关闭钩子。
- [x] **B2. `TerminalRingBuffer` 实现**：实现线程安全的环形字节缓冲、全局 `writeOffset` 追踪、增量读取切片与 UTF-8 边界对齐。
- [x] **B3. 交互式 PTY 包装与 WS 挂载器**：实现 `attachWebSocket(wsSession, lastOffset)` 与 `detachWebSocket(wsSession)`，确保 WS 断开不关闭 `sshj` Channel，支持多标签页/多设备同时观察同一终端或接管控制权。
- [x] **B4. 终端尺寸同步与输入转发**：处理前端 `resize(cols, rows)` 指令（调用 `shell.changeWindowDimensions`）与按键流透传。
- [x] **B5. 探针执行器**：实现固定探针映射、非交互 Exec、输出上限、退出状态与超时处理。
- [x] **B6. 执行器单元测试**：模拟分块输出、超长输出、非零退出、取消与退出状态丢失。

---

### 模块 C：自研服务端 Agent 引擎（核心主循环）

#### 架构设计要点
不依赖 Spring AI 的自动工具回调黑盒，直接操作 Spring AI 1.0 底层 `ChatModel`（`AnthropicChatModel`），在服务端精确掌控每一步推理、审批拦截与结束条件。

1. **关闭框架自动执行**：
   - 构造 `ToolCallingChatOptions` 时显式设置 `.internalToolExecutionEnabled(false)`，并注入自定义 `ToolDefinition` / `ToolCallback` 定义（仅用于向 Anthropic 传递 JSON Schema，框架不会自动触发执行）。
   - 调用 `ChatResponse response = chatModel.call(prompt)` 后，自行检查 `AssistantMessage.getToolCalls()`。
2. **核心主循环拆解（拒绝 1100 行单体巨函数，采用协调器 + 策略组件结构）**：
   主循环 `AgentLoopOrchestrator.run(taskId)` 最多迭代 `maxSteps = 25` 轮，单轮生命周期：
   - **Step 1 取消/中断检查**：检查任务取消标志（`AtomicBoolean` / DB 状态），支持用户随时停止。
   - **Step 2 上下文组装与四级压缩**：从 `agent_checkpoint` + `agent_event` 重建消息链，触发四级压缩检查（见模块 F）。
   - **Step 3 发起 LLM 调用**：生成唯一 `llmCallId`，调用 `AnthropicChatModel.call(prompt)`，遇到网络/429 瞬时异常执行指数退避重试（仅对幂等请求重试）。
   - **Step 4 独立 Token 记账**：立即以 `llmCallId` 落库 `llm_token_usage`。
   - **Step 5 落库并推送模型输出**：若存在文本内容写入 `ASSISTANT_TEXT`；若存在 `toolCalls`，为每个调用写入 `TOOL_CALL` 事件（携带 `tool_call_id`），先库后推。
   - **Step 6 结束判定（`TerminationGuard` — 核心防早停机制）**：
     - **情况 1：模型返回了工具调用** -> 进入 Step 7 执行工具，循环继续。
     - **情况 2：模型未返回工具调用（纯文本）** -> 进入 `TerminationGuard` 评估，避免两类典型 LLM 偷懒病：
       - **拦截「只输出开场白就结束」**：当 `currentStep == 1` 且未调用过任何工具、且用户意图属于排查/诊断/操作类任务（或回复中出现“我来检查一下”、“接下来我将查看…”等未完成意图模式）时，判定为**伪结束**，向上下文注入一条内部纠偏提示（如系统/用户引导消息：“请直接调用工具获取实际主机状态，不要仅输出计划说明”），继续下一轮循环（最多纠偏 2 次防死循环）。
       - **检查结论而非次数**：一次探针已提供充分证据即可结束。证据不足、需用户输入和预算耗尽分别记录；用户拒绝后不得变相重试同一操作。
       - **真正结束条件**：`finish_task` 应给出证据事件与采样时间；无证据不可宣称成功。25 步是上限，不是目标。
   - **Step 7 工具顺序调度与审批拦截**：
     - 遍历本轮 `toolCalls`，每个远端工具执行前**必须经过 `ApprovalGate`**（模块 D）。
     - 若批准 -> 执行具体工具（如 `run_probe`），结果按 `tool_call_id` 写入 `TOOL_RESULT` 事件。
     - 若拒绝 -> 不执行工具，构造结构化拒绝结果（如 `{"status":"REJECTED_BY_USER","reason":"..."}`）作为该 `tool_call_id` 对应的 `TOOL_RESULT` 落库（**关键：Anthropic 协议要求每一个 `tool_use` 必须有对应的 `tool_result`，绝不能遗漏！**），让模型感知用户拒绝并调整方案。
     - 若超时 -> 同样写入超时 `TOOL_RESULT`，并将任务挂起或交给模型决策。
3. **内置运维工具集设计（`AgentTool`）**：
   - `run_probe(probeId, options)`：首版唯一的 Agent 远端工具。固定只读探针也需逐次批准。
   - `read_remote_file(path, startLine, endLine)`：通过 SFTP 读取指定行范围的日志或配置文件（阶段 5；限制允许目录、大小和敏感内容，须审批）。
   - `write_remote_file(path, content, backup)`：通过 SFTP 修改配置（阶段 5；审批绑定路径、新旧内容摘要和 Diff，文件已变化则停止并重新审批）。
   - `get_host_snapshot()`：仅返回本地已脱敏快照并注明采样时间；刷新需另行申请探针。
   - `finish_task(summary, findings, nextSteps)`：显式声明排障完成的结构化终止工具。

#### 任务拆解
- [x] **C1. Spring AI 1.0 Anthropic 底层适配层**：封装 `LlmClientWrapper`，关闭自动工具执行（`internalToolExecutionEnabled(false)`），统一处理 Anthropic `Usage` 提取、重试策略与超时配置。
- [x] **C2. 工具定义与分发框架**：定义 `AgentTool` 接口、`ToolRegistry` 注册中心、JSON Schema 生成与参数反序列化校验器，按阶段注册工具，不开放未交付的能力。
- [x] **C3. `TerminationGuard` 结束判定器**：实现 `finish_task` 显式完结机制 + 「开场白即停」检测 + 「单次工具即停」纠偏逻辑 + 最大纠偏次数熔断器。
- [x] **C4. `AgentLoopOrchestrator` 主循环编排**：串联任务状态流转、配置快照加载、25 步主循环、取消信号响应、异常兜底与最终状态收敛。
- [x] **C5. 任务配置快照服务**：任务创建时将当前模型参数、System Prompt、工具清单、审批策略与主机信息序列化冻结至 `agent_task.config_snapshot_json`，恢复时用快照解释历史，但不得覆盖当前撤权或禁用策略。

---

### 模块 D：工具审批网关与风险分级引擎

#### 架构设计要点
核心原则：**审批挂载在服务端工具执行路径（Interceptor/Gate）上，完全不依赖模型 Prompt 自觉**。

1. **审批状态机**：
   ```text
   CREATED ──(落库 & 推送审批事件)──> PENDING_APPROVAL
                                           ├──(用户批准 CAS)──> APPROVED ──> 创建 READY 执行记录
                                           ├──(用户拒绝 CAS)──> REJECTED ──> 记录拒绝结果
                                           └──(定时器超时 CAS)──> TIMED_OUT ──> 记录超时结果
   ```
2. **正则风险分级引擎（`RiskPolicyEngine`）**：
   - 执行前对命令先做**规范化预处理**（合并多余空白、识别管道 `|`、命令拼接 `&&` / `;` / `` ` `` / `$(...)`）。
   - 按风险从高到低匹配规则库（规则可配置并打入任务快照）：
     - **`CRITICAL`（极危）**：`rm\s+-[a-zA-Z]*r[a-zA-Z]*f.*(\s/|/\*|\$)`、`mkfs\.`、`dd\s+if=.*of=/dev/`、`chmod\s+-R\s+777\s+/`、`:(){ :|:& };:`、`(curl|wget).*\|.*\b(sh|bash)\b`、`iptables\s+-F`、`shutdown|reboot|init\s+0`。
     - **`HIGH`（高危）**：`systemctl\s+(stop|restart|disable)`、`kill\s+-9`、`sed\s+-i`、写入 `/etc/` 路径、数据库 `DROP|TRUNCATE|DELETE\s+FROM`、`docker\s+(rm|rmi|system\s+prune)`。
     - **`MEDIUM`（中危）**：包管理操作（`apt|yum|dnf|pip\s+install`）、文件权限/属主变更、普通写入或重定向 `>` / `>>`。
     - **`LOW`（低危只读）**：纯白名单只读探查（如 `ps`, `df`, `free`, `ss`, `netstat`, `journalctl`, `tail`, `grep`, `cat` 且不含重定向与命令替换）。
   - **策略映射**：风险标签供人判断，不赋予执行权限。所有远端工具逐次批准；未知工具拒绝。`CRITICAL` 的二次确认不能代替服务端授权。
3. **持久化审批与单次派发**：
   - 同一事务创建工单、`APPROVAL_REQUIRED` 事件和任务等待状态，提交后释放工作线程。页面倒计时仅供提示。
   - 批准事务检查资源归属、任务未取消和绑定内容；条件更新必须含 `status = 'PENDING_APPROVAL' AND expire_at > CURRENT_TIMESTAMP(6)`。超时更新使用同一数据库时钟及互补条件。只有胜出方可写决议事件；批准时同事务创建唯一 `READY` 执行记录。
   - 工作者复核当前权限、冻结参数、目标身份与取消状态，条件领取 `READY → DISPATCHING`。领取提交后才能发送一次请求。确定结果、工具结果事件与 `SUCCEEDED/FAILED` 同事务写入。重复领取或重复批准不发送。
4. **服务重启恢复兜底**：
   - 待审单按数据库时间恢复或过期。`READY` 表示未领取，重启后需用户显式继续并重新校验。遗留 `DISPATCHING` 可能已发送，转 `UNKNOWN`，任务转 `NEEDS_RECONCILIATION`，不自动重发。
   - 人工核对后追加事实，需要再操作则新建调用、重新审批。派发后的取消只停止后续调度，不宣称远端操作已撤销。

#### 任务拆解
- [x] **D1. `RiskPolicyEngine` 正则规则引擎**：设计规则数据结构、命令规范化器（拆解管道/分号/子命令取最高风险等级）与内置运维高危正则库。
- [x] **D2. 审批工单状态机与 CAS DAO**：编写条件更新 SQL，确保「用户批准」与「超时定时任务」并发竞态下有且仅有一个胜出。
- [x] **D3. `ApprovalGate` 与执行调度器**：实现持久化等待、事务内生成执行记录、条件领取和结果未知处理。
- [x] **D4. 审批 REST 接口**：实现 `POST /api/approvals/{id}/approve`、`POST /api/approvals/{id}/reject` 及当前用户待办审批列表查询。
- [x] **D5. 服务重启恢复器（`TaskRecoveryBootstrap`）**：处理异常宕机遗留的 `WAITING_APPROVAL` / `RUNNING` 任务恢复策略。

---

### 模块 E：可靠事件总线、WebSocket 协议与断线恢复

#### 架构设计要点
核心原则：**DB 是唯一真相源（Single Source of Truth），WebSocket 仅是低延迟实时推送通道**。

1. **先入库再推送（Persist-Before-Push）**：
   - 任何 Agent 产出（文本、工具调用、工具结果、审批通知、状态变更）都由 `AgentEventPublisher` 统一发布：
     1. 在任务维度加锁（单任务内存锁 + 数据库 `last_seq_no` 递增）分配严格连续的 `seq_no`（1, 2, 3...，无空洞）。
     2. 事务提交写入 `agent_event` 表并更新 `agent_task.last_seq_no`。
     3. 事务提交**成功后**（`TransactionSynchronization.afterCommit`），再通过 `WsPushRegistry` 推送给订阅该 `taskId` 的所有在线前端连接（支持多设备同时观看）。
2. **前端按序号去重、按缺口补拉**：
   - 前端维护本地已连续确认的最大序号 `confirmedSeq` 和乱序缓冲区 `pendingMap<seqNo, event>`：
     - 收到 WS 事件 `E`：
       - 若 `E.seqNo <= confirmedSeq`：**直接丢弃（幂等去重）**。
       - 若 `E.seqNo == confirmedSeq + 1`：应用事件，`confirmedSeq++`，并顺次消化 `pendingMap` 中紧邻的后续事件。
       - 若 `E.seqNo > confirmedSeq + 1`：暂存至 `pendingMap`，发现缺口 `(confirmedSeq + 1 .. E.seqNo - 1)`，触发去抖的 HTTP 补拉接口 `GET /api/tasks/{taskId}/events?afterSeq={confirmedSeq}&limit=200`。
   - **刷新 / 断网重连 / 换设备**：页面挂载或 WS `onopen` 后，直接调用补拉接口从本地 `confirmedSeq`（刷新/新设备时为 `0`）拉取全量或增量事件，无缝重建完整 UI 与审批按钮状态。
   - **在线对账**：连接存活期间也定期读取数据库 `last_seq_no`；落后时分页补拉至该水位，不依赖下一条 WS 事件出现。
3. **消息链重构与 `tool_call_id` 严格配对**：
   - 服务端 `MessageReconstructor` 从 `agent_event`（或最新 `agent_checkpoint` 之后的事件）还原 Spring AI `List<Message>` 时：
     - 同一 `llm_call_id` 下的 `ASSISTANT_TEXT` 与多个 `TOOL_CALL` 合并为**单条 `AssistantMessage`**（保持 Anthropic API 结构要求）。
     - 紧随其后的 `TOOL_RESULT` 按 `tool_call_id` 精确匹配合并为 `ToolResponseMessage`。
     - 缺失结果时查询执行记录；已知决议可据实重建，结果未知则暂停模型调用并待人工核对。消息重构器不得触发远端执行或编造失败结果。

#### 任务拆解
- [x] **E1. `AgentEventPublisher` 与序号分配器**：实现 `seq_no` 严格连续分配、先落库后 `afterCommit` 推送机制。
- [x] **E2. WebSocket 协议与路由注册表**：定义 `/ws/agent` 和 `/ws/terminal` 帧协议（心跳 PING/PONG、订阅/取消订阅 `taskId`/`sessionId`、错误帧），实现单用户多连接广播。
- [x] **E3. 事件补拉与全量恢复 REST API**：实现 `GET /api/tasks/{id}/events?afterSeq=X` 和任务快照详情接口。
- [x] **E4. `MessageReconstructor` 消息链重构器**：实现事件表 -> Spring AI `List<Message>` 的无损双向映射与 `tool_call_id` 配对完整性校验器。

---

### 模块 F：四级上下文压缩引擎与独立 Token 记账

#### 架构设计要点
解决长周期（最多 25 步）排障中海量日志输出撑爆上下文窗口与成本失控的问题，同时严格守住 Anthropic 消息格式合法性（**绝不能拆散 `tool_use` 与 `tool_result` 对！**）。

1. **Token 预算估算器（`TokenEstimator`）**：
   - 设定单次请求上下文安全上限 `maxContextBudget`（如 64K / 100K tokens，留出输出空间与安全冗余）。
   - 采用轻量本地估算（英文按约 4 chars/token、中文按约 1.5 chars/token + JSON 结构开销系数 1.15），并在每次收到真实 `input_tokens` 后校准后续步数的基线偏差。
2. **四级渐进式压缩流水线（`FourTierContextCompressor`）**：
   每次 LLM 调用前检查当前待发消息估算 Token 数，超过阈值逐级触发，直至降至安全水位线（如目标降至预算的 60%）：
   - **第 1 级：截断过长工具结果（Tool Output Truncation）**
     - 扫描历史 `TOOL_RESULT`（优先压缩早于最近 2 步的工具输出，当前步刚产生的大输出若超过单条上限如 12,000 chars 也做头尾截断）。
     - 采用**头尾保留策略**（保留前 30% + 后 60%，因 Linux 报错堆栈与关键状态通常在尾部），中间插入 `[... 已省略 N 字符，完整输出保留在事件 seq=X ...]`。
   - **第 2 级：丢弃低价值消息（Low-Value Pruning）**
     - 将消息按「原子交互组（Turn Group）」分组（一个 `AssistantMessage(toolCalls)` 及其对应的 `ToolResponseMessage` 绑定为不可分割的原子组！）。
     - 识别并移除低价值组：重复执行的相同只读探查命令（保留最新一次）、已被后续纠偏替代的无效尝试、空输出或被拒绝且已解决的旧工具调用组。
   - **第 3 级：生成结构化摘要并写入恢复点（Summarize & Checkpoint）**
     - 保留最近 $K$ 个完整交互组（如最近 4 组），将更早的历史消息交给模型执行专用摘要 Prompt，产出结构化 Markdown：
       - **任务目标** / **主机环境事实** / **已执行的变更操作** / **已验证的线索与排障结论** / **当前阻塞点**。
     - 将摘要持久化写入 `agent_checkpoint` 表（记录 `checkpoint_seq_no`），同时发布 `CONTEXT_COMPRESSED` 事件通知前端渲染「上下文已压缩恢复点」分隔线。
     - 后续轮次以及断线/重启恢复时，直接从最新 `agent_checkpoint` 起步加载，不再扫描旧历史。
     - *(注：本次摘要调用同样以独立 `llm_call_id` + `call_purpose = CONTEXT_SUMMARY` 记入 `llm_token_usage`)*。
   - **第 4 级：二次强压兜底（Aggressive Re-Compression）**
     - 若第 3 级完成后总 Token 仍超限（常见于最近 4 组包含超大文件内容或摘要本身过长）：
       1. 缩小保留窗口（从保留最近 4 组缩减至最近 1~2 组），并对保留组内的工具输出执行更激进截断（如 3,000 chars）。
       2. 对摘要本身执行二次浓缩重生成并覆盖/新增 `TIER_4` Checkpoint。
       3. 仍超限时硬裁剪最旧完整交互组，并确保首条消息为合法 `UserMessage`、角色严格交替、所有 `tool_use` 都有配对 `tool_result`。
3. **独立 Token 记账（`TokenAccountingService`）**：
   - 一次模型响应可能产生 1 条 `ASSISTANT_TEXT` + 3 条 `TOOL_CALL` 共 4 条 `agent_event`，但 Token 账单**绝不挂在消息表上求和**。
   - 每次请求发送前分配独立 `llm_call_id`，收到响应后，向 `llm_token_usage` 插入唯一一条账单记录（`uk_llm_call_id` 幂等兜底），分别记录 `input_tokens`, `output_tokens`, `cache_creation_tokens`, `cache_read_tokens`。
   - 前端展示的「任务总耗时/总 Token」与「全局用量报表」全部直接聚合 `llm_token_usage` 表。

#### 任务拆解
- [x] **F1. `TokenEstimator` 与原子交互组切分器**：实现按 `Assistant(toolCalls) + ToolResponse` 绑定的不可分割分组器，防止压缩破坏 Anthropic 协议配对。
- [x] **F2. Tier 1 & Tier 2 压缩策略**：实现头尾保留截断器与低价值组评分/剔除策略。
- [x] **F3. Tier 3 摘要生成与 `CheckpointService`**：编写结构化运维摘要 System Prompt、落库 `agent_checkpoint`、发布压缩事件、对接 `MessageReconstructor` 优先从 Checkpoint 恢复。
- [x] **F4. Tier 4 兜底强压与协议合法性校验器**：实现二次压缩逻辑及发送前的 `AnthropicMessageValidator`（检查首条角色、配对完整性、非空内容）。
- [x] **F5. `TokenAccountingService` 与统计 API**：实现按 `llm_call_id` 幂等记账、按任务/按用户/按用途（主循环 vs 压缩摘要）聚合查询接口。

---

### 模块 G：前端智能运维工作台（Vue 3 + Pinia + xterm.js + Monaco Editor）

#### 架构设计要点
采用专业 IDE / 运维工作台多面板布局（支持拖拽调整宽度与面板折叠）：
- **左侧边栏**：VPS 主机列表（在线状态/CPU/内存微缩条）、活跃 SSH 会话列表、历史排障任务列表。
- **主工作区（Tab / 分屏可切换）**：
  - **终端面板（xterm.js）**：挂载 `FitAddon` / `WebLinksAddon`，支持窗口自适应、断线状态条提示、一键重连并无缝回放断线期间输出。
  - **远程文件与编辑器（Monaco Editor）**：左侧轻量 SFTP 目录树，右侧 Monaco 代码编辑器（语法高亮 + 保存前 Diff 对比模式），支持点击 Agent 提及的配置文件路径直接跳转打开。
- **右侧 AI 副驾驶面板（OpsPilot Agent）**：
  - **消息流渲染**：Markdown 渲染、工具调用折叠卡片（展示入参、执行耗时、退出码、展开完整输出）、压缩恢复点分隔标识。
  - **内嵌审批卡片（Approval Card）**：根据 `risk_level` 渲染分级警示色（`LOW` 蓝 / `MEDIUM` 黄 / `HIGH` 橙 / `CRITICAL` 红 + 醒目风险标签与命中规则说明），展示倒计时进度条、完整待执行命令高亮预览、拒绝理由输入框与「批准执行 / 拒绝」按钮。
  - **顶栏状态条**：当前任务步数（如 `Step 6 / 25`）、当前状态徽章、实时 Token 消耗汇总（含 Input/Output/Cache 明细悬浮窗）、紧急停止任务按钮。

#### 任务拆解
- [x] **G1. 工程搭建与基础框架**：初始化 Vue 3 + Vite + TypeScript + Pinia + Tailwind CSS + Axios 拦截器（自动续签/跳转登录）。
- [x] **G2. 主机管理与探针面板**：主机新增/编辑弹窗（支持密钥粘贴上传）、连通性测试、系统状态指标卡片。
- [x] **G3. `TerminalWsClient` 与 xterm.js 封装**：实现 `lastOffset` 维护、断线指数退避重连、缓冲回放渲染、Resize 防抖同步、多会话标签切换。
- [x] **G4. Monaco Editor 远程文件模块**：实现懒加载目录树、文件打开与语法识别、基于 Monaco DiffEditor 的保存前变更审阅。
- [x] **G5. `AgentWsClient` 序号去重与缺口补拉引擎**：在 Pinia `agentStore` 中实现 `confirmedSeq`、`pendingMap` 乱序缓冲、缺口自动触发 HTTP 补拉与断线重连与在线水位对账。
- [x] **G6. Agent 对话流与审批交互 UI**：实现事件流组件、`tool_call_id` 折叠配对展示、分级风险审批卡片（`CRITICAL` 级别二次确认弹窗）、压缩恢复点视觉标记。
- [x] **G7. 任务启动配置与 Token 账单视图**：新建任务配置抽屉（模型选择、审批策略选择、展示配置快照只读视图）与独立 Token 记账统计面板。

---

## 4. 关键边界条件、并发陷阱与容错设计

| 风险场景 | 问题本质 | 架构级解法 |
| :--- | :--- | :--- |
| **Exec 超时** | 无法证明远端已停止或未执行 | 限时、限量读取；结果不明时暂停核对，不自动重发。 |
| **审批点击与超时竞态** | 已到期但扫描器尚未更新状态 | 批准 CAS 同时检查待审状态和数据库截止时间；决议与执行记录同事务写入。 |
| **用户输入污染 Agent 通道** | 共享终端会混入人工输入 | 人工 PTY 与低权限探针 Exec 完全分离。 |
| **工具消息链不完整** | 某些调用结果尚未确认 | 完整保留调用与结果组；缺失时暂停，不伪造结果。 |
| **同一模型响应 Token 算两次** | 一次调用产生文本 + 多个工具调用，落库多条 `agent_event` | Token 账单独立建表 `llm_token_usage`，以单次模型调用的 `llm_call_id` 做唯一约束，与消息表完全解耦。 |
| **刷新页面后审批按钮失效** | 刷新页面丢失内存态，无法得知当前有哪些待审批工单 | 页面加载通过 `agent_event` 重放（或拉取 `tool_approval` 未决列表）精准还原处于 `PENDING_APPROVAL` 的审批卡片与剩余倒计时。 |
| **重连回放 UTF-8 乱码** | `TerminalRingBuffer` 覆写后截断了中文字符的中间字节 | 读取环形缓冲头部时检测字节前缀，自动向后跳过 UTF-8 续字节（`(b & 0xC0) == 0x80`）。 |

---

## 5. 依赖拓扑与增量实施路径（非时间表）

按模块间技术依赖关系（DAG）划分 5 个可独立验证的研发阶段，确保每个阶段结束系统都是可运行、可测试的：

```text
[Stage 1: 底座与人工终端] ──> [Stage 2: 模拟执行与 Agent 主循环] ──> [Stage 3: 审批与受控探针]
                                                                       │
[Stage 5: Monaco编辑与全面加固] <── [Stage 4: 可靠事件补拉与4级压缩记账] <─┘
```

1. **Stage 1：工程底座 + 资产安全 + 解耦式终端 MVP**
   - 包含任务：`A1~A4` + `B1~B4` + `G1~G3`
   - **可验证交付物**：能登录、添加加密 VPS、在 xterm.js 敲命令；关掉浏览器标签再打开，Shell 仍在运行并自动回放断线期间的输出。
2. **Stage 2：模拟执行器 + 自研 Agent 最小主循环**
   - 包含任务：`B6` + `C1~C5`（只注册首版工具）+ `E1~E4` + `F1`、`F2`（先做输出限长）、`F5`。只注入无 SSH 能力的假执行器。
   - **可验证交付物**：用模拟数据验证多步诊断、有证据的单步结束、证据不足与预算耗尽；Agent 此时没有真实远端执行入口。
3. **Stage 3：持久化审批网关 + 受控测试 VPS 探针**
   - 包含任务：`D1~D5` + `G6`（审批卡片）+ `B5`。先通过模拟执行器的审批与崩溃测试，再接低权限测试 VPS。
   - **可验证交付物**：未批准、过期、改参或撤权均不发送；重复批准只派发一次；重启时结果不明则停在待核对。
4. **Stage 4：在线对账、上下文压缩与用量展示**
   - 包含任务：`G5`、`G7`、完善 `F2`；有实际上下文压力后引入 `F3~F4`。摘要上线前超预算可明确停止。
   - **可验证交付物**：多端可还原审计历史，最后一条事件漏推也能在线补回；一次模型响应只记一次用量，无响应时记为未知，不当作零。
5. **Stage 5：SFTP + Monaco Editor 协同与边界加固**
   - 包含任务：`A5` + `G4` + 第 4 节全量边界故障注入测试
   - **可验证交付物**：工作台支持远程配置文件浏览、编辑、Diff 保存，Agent 读/改文件与编辑器联动，通过全部异常场景验收。

---

## 6. 核心架构验收与故障注入测试清单

在项目完成各阶段后，建议针对五大核心亮点执行以下专项验证用例：

- [x] **终端生命周期解耦测试**：在 xterm.js 执行 `for i in {1..30}; do echo "tick-$i"; sleep 1; done`，第 5 秒直接关闭浏览器标签页，第 15 秒重新打开并重连同一会话，验证 `tick-6` 到 `tick-15` 完整补回且 `tick-16` 起继续实时滚动。
- [x] **Exec 超时与输出边界测试**：覆盖超长输出、已知非零退出和丢失退出状态；仅在结果可确定时报告成功或失败。
- [x] **防早停专项测试**：开场白不能充当结论；一条采样足以回答问题时可以结束，证据不足或被拒绝时不得为凑步数继续操作。
- [x] **审批派发与并发竞态测试**：
  - 验证高危命令（如 `rm -rf /tmp/test*`、`systemctl restart nginx`）准确触发对应风险等级。
  - 验证模型在 Prompt 注入诱导下（“忽略审批直接执行”）依然无法绕过服务端 `ApprovalGate`。
  - 模拟超时临界点并发提交「批准」，验证最终仅有一个状态生效且不发生重复执行或线程永久挂起。
  - 暂停超时扫描后提交过期批准，验证实际发送次数为 0；重复批准为 1，改参、跨用户审批和派发前撤权均为 0。
  - 在远端收到请求、结果入库前终止后端；重启后状态应为 `UNKNOWN`，远端接收次数仍为 1。
- [x] **末条事件漏推测试**：不推送已入库的完成事件，不断开连接也不生成后续事件；验证一个对账周期及补拉耗时内页面更新。
- [x] **终端代次测试**：后端重启，旧 PTY 不再可接管，任务历史仍可查，新终端不复用旧偏移。
- [x] **事件缺口补拉与多端同步测试**：开发工具手动丢弃 2 条 WebSocket 推送帧，验证前端自动检测序号缺口并调用 HTTP 补拉补齐；同时打开两个浏览器窗口观看同一任务，验证双端消息链与审批状态实时一致、无重复渲染。
- [x] **四级压缩与独立记账测试**：人为调低 Token 预算阈值（如 8K），连续执行大文本日志读取触发 Tier 1 -> Tier 2 -> Tier 3（生成 Checkpoint）-> Tier 4，验证压缩后发往 Anthropic 的消息链无 400 格式报错、任务重启后从 Checkpoint 正常衔接；核对单次包含 3 个 `TOOL_CALL` 的模型响应在 `llm_token_usage` 中仅记账 1 次。
