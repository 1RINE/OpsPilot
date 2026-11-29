# OpsPilot — AI 驱动的 SSH 智能运维工作台：架构设计与研发任务拆解

> 本文档为 **OpsPilot** 个人全栈项目的系统架构设计书与工程任务拆解清单（WBS，非时间排期）。聚焦模块边界、核心状态机、协议约定、数据库建模、并发安全与落地任务清单，可直接作为编码实施蓝图。

---

## 1. 系统全景与核心架构设计

### 1.1 技术栈映射

| 层次 | 核心技术 | 职责定位 |
| :--- | :--- | :--- |
| **前端工作台** | Vue 3 / Pinia / Tailwind CSS | 单页工作台、状态同步、审批交互、事件流渲染 |
| **专业组件** | xterm.js / Monaco Editor | 伪终端交互与断线回放、远程配置文件/脚本编辑与 Diff |
| **接入与安全** | Spring Boot 3.5 / WebSocket / JWT | REST API、双通道 WebSocket、鉴权拦截与凭据加密 |
| **AI 编排层** | Spring AI 1.0 (Anthropic) | 底层 `ChatModel` 调用、自研 Agent 循环、四级上下文压缩、Token 记账 |
| **SSH 基础设施** | sshj | 长生命周期 SSH 连接池、PTY 伪终端、SFTP、哨兵命令执行、环形缓冲 |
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
          | - ToolDispatcher (手动工具分发)    +------>+ - SentinelCommandExecutor   |
          | - ApprovalGate (CompletableFuture) |       | - TerminalRingBuffer (回放)  |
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
| agent_checkpoint | llm_token_usage                                                |
+-----------------------------------------------------------------------------------+
```

### 1.3 关键并发与线程模型设计

为了防止阻塞式审批（`CompletableFuture.get()`）与长连接 SSH 流读取耗尽 Web 容器线程，系统强制隔离四类线程池：

1. **Web / WebSocket I/O 线程（Tomcat/Netty 默认）**：仅做快速参数校验、入库、向内存队列投递或唤醒 `CompletableFuture`，**严禁**执行 SSH 命令或 LLM 同步调用。
2. **Agent 任务执行线程池（`agentExecutor`，推荐使用 Java 17 固定上限自定义线程池或受控弹性池，按任务隔离）**：每个活跃 `AgentTask` 占用一个执行线程，驱动「组装上下文 -> 调模型 -> 解析工具 -> 审批阻塞 -> 执行工具 -> 事件落库」主循环。
3. **SSH 流读取线程池（`sshStreamReaderExecutor`）**：每个活跃的 SSH PTY 会话绑定一个守护读取线程，持续读取 `InputStream`，写入 `TerminalRingBuffer` 并广播给当前挂载的 WebSocket 连接。
4. **调度与守护线程池（`opsScheduler`）**：负责审批超时扫描与唤醒、空闲 SSH 会话回收、VPS 指标定时探测。

### 1.4 推荐工程目录结构

```text
opspilot/
├── opspilot-backend/
│   └── src/main/java/com/opspilot/
│       ├── config/             # Security, JWT, WebSocket, ThreadPool, SpringAI 配置
│       ├── common/             # 统一响应、异常体系、加密工具(AES-GCM)、常量
│       ├── auth/               # 登录、JWT 签发与校验
│       ├── host/               # VPS 资产管理、连通性测试、系统状态采集、SFTP 服务
│       ├── ssh/                # 解耦式 Shell 核心：SessionManager, PtySession, RingBuffer, SentinelExecutor
│       ├── agent/
│       │   ├── core/           # AgentLoopOrchestrator, LoopState, TerminationGuard
│       │   ├── tool/           # ToolRegistry, AgentTool 接口及具体工具实现
│       │   ├── approval/       # ApprovalService, ApprovalWaitRegistry, RiskClassifier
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
  - 字段：`id`, `user_id`, `name`, `hostname`, `port`, `username`, `auth_type` (`PASSWORD`/`PRIVATE_KEY`), `encrypted_secret` (AES-256-GCM 密文), `secret_iv`, `encrypted_passphrase`, `os_info_json` (最近一次采集的 OS/CPU/Mem/Disk 快照), `last_seen_at`, `created_at`
- **`ssh_session`（持久化的终端会话元数据表）**
  - 字段：`id` (UUID/Snowflake), `user_id`, `host_id`, `title`, `status` (`ACTIVE`/`DISCONNECTED`/`CLOSED`), `cols`, `rows`, `last_active_at`, `created_at`, `closed_at`
  - 说明：即使前端关闭，只要后台 `sshj` PTY 仍在运行，状态保持 `ACTIVE`，供重连挂载。

### 2.2 Agent 任务、事件与恢复域

- **`agent_task`（Agent 排障任务表）**
  - 字段：`id`, `user_id`, `host_id`, `ssh_session_id`, `title`, `user_goal`, `status` (`RUNNING`/`WAITING_APPROVAL`/`COMPLETED`/`FAILED`/`CANCELLED`/`MAX_STEPS_REACHED`), `current_step` (0~25), `max_steps` (默认 25), `last_seq_no` (当前已落库最大事件序号), `config_snapshot_json` (核心：**任务创建时打快照**，固化模型名、temperature、maxTokens、systemPrompt 版本、审批策略、风险正则规则集快照、目标主机基础画像), `created_at`, `updated_at`, `finished_at`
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
    - `command_or_args_json` (待审完整命令与参数)
    - `risk_level` (`LOW`/`MEDIUM`/`HIGH`/`CRITICAL`)
    - `matched_rules_json` (命中的风险正则规则名与说明)
    - `status` (`CREATED` -> `PENDING_APPROVAL` -> `APPROVED` / `REJECTED` / `TIMED_OUT`)
    - `reviewer_comment` (审批人备注/拒绝理由)
    - `expire_at` (超时时间戳)
    - `decided_at`, `created_at`, `updated_at`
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
- **主机状态采集（无 Agent 侵入）**：通过轻量 SSH Exec 执行单条组合只读探测脚本（采集 `uname -a`, `uptime`, `free -m`, `df -h`, `nproc`, `/proc/loadavg`），解析为结构化 JSON 存入 `ssh_host.os_info_json`，同时作为 Agent 任务的初始环境上下文。
- **SFTP 文件桥接（服务 Monaco Editor）**：基于 `sshj` 的 `SFTPClient` 提供目录列举、文件读取（限制单文件上限如 2MB 防 OOM）、原子写回（写临时文件再 rename，写前可选自动备份 `.bak`）。

#### 任务拆解
- [ ] **A1. 工程骨架与基础配置**：搭建 Spring Boot 3.5 + MyBatis-Plus + Flyway/Liquibase 数据库迁移脚本 + 全局统一异常与响应封装。
- [ ] **A2. JWT 认证与 WS Ticket 机制**：实现登录、Token 签发/校验过滤器、一次性 WebSocket Ticket 签发与校验缓存。
- [ ] **A3. 密钥加密组件**：实现 `AesGcmCryptoService`，封装加密/解密与密钥格式校验单元测试。
- [ ] **A4. 主机资产 CRUD 与连通性探测**：实现主机增删改查、SSH 握手连通性测试接口、系统状态指标采集解析器（`HostTelemetryCollector`）。
- [ ] **A5. SFTP 文件管理 API**：实现远程目录浏览、文件内容读取、内容保存（含权限保留与大文件/二进制文件拦截）。

---

### 模块 B：解耦式 SSH PTY 引擎与终端会话管理

#### 架构设计要点
核心原则：**Shell 生命周期独立于 WebSocket 生命周期**，且**人工交互终端流与 Agent 自动化命令流严格隔离或受控协同**。

1. **双通道/协同模式设计（关键决策）**：
   - **方案推荐（双通道解耦）**：同一个 `sshj` `SSHClient` 连接上，允许开启两个独立 Channel：
     1. **交互式 PTY Channel（给 xterm.js）**：用户自由敲命令、跑 `top`/`vim`，输出进入 `TerminalRingBuffer`，支持浏览器关闭后继续运行、重连回放。
     2. **Agent 专用非回显 PTY Channel（给 Agent 哨兵执行）**：独立维持 `cwd`、环境变量与会话状态，启动时初始化 `stty -echo`、`export PS1=''`、`export DEBIAN_FRONTEND=noninteractive`，避免用户手敲字符与 Agent 哨兵输出交叉污染！同时将 Agent 执行的命令与输出作为只读镜像日志同步展示到前端（或可选附着到终端视口）。
   - 如果需求要求 Agent 与用户在**同一个 PTY** 中操作，则必须引入会话级 `ReentrantLock`：Agent 执行哨兵命令期间前端终端置为只读锁定态，防止用户输入破坏哨兵边界。
2. **环形缓冲回放（`TerminalRingBuffer`）**：
   - 底层使用固定容量 `byte[]`（如 512KB）配合单调递增全局字节偏移量 `long writeOffset`（从 0 开始累加）。
   - 重连协议：前端重连携带上次消费到的 `lastOffset`。
     - 若 `writeOffset - lastOffset <= capacity`：精确切片补发 `[lastOffset, writeOffset)` 字节，零丢失、零重复。
     - 若断线期间输出超过缓冲区容量（发生覆写）：全量回放当前缓冲区最新 512KB，并附带 `truncated: true` 标记提示前端。
   - **UTF-8 多字节截断保护**：从环形缓冲起点回放时，跳过开头的 UTF-8 续字节（`10xxxxxx`），避免首字符乱码。
3. **哨兵协议（Sentinel Protocol）**：
   - 启动专用 PTY 后立即执行初始化：`stty -echo; stty cols 200 rows 50; unset PROMPT_COMMAND; PS1=''; PS2=''`（关闭回显与提示符干扰）。
   - 每次执行命令生成唯一 `token = UUID`，将用户命令进行 **Base64 封装**（彻底规避单引号、换行符、特殊字符转义地狱），发送格式如下：
     ```bash
     printf '\n__OPS_BEGIN_%s__\n' '<token>'; \
     printf '%s' '<base64_cmd>' | base64 -d | bash; \
     __ops_rc=$?; \
     printf '\n__OPS_END_%s_%d__\n' '<token>' "$__ops_rc"
     ```
     *(注：也可针对 `cd` / `export` 等需保留 Shell 上下文的命令使用 `eval "$(printf '%s' '<base64_cmd>' | base64 -d)"`，在当前 Shell 进程内生效。)*
   - **状态机流解析器（`SentinelOutputParser`）**：逐块读取 PTY 字节流，过滤 `\r` 与可选 ANSI 序列，精确匹配 `BEGIN` 之后到 `END_<token>_<exitCode>` 之间的正文，同时提取精确 `exitCode`。
   - **超时与卡死自救**：单条命令配置执行超时（如默认 60s）；若超时仍未收到 `END` 哨兵（如误触交互式输入提示），自动发送 `0x03` (`Ctrl+C`) 尝试中断并回收终端，若仍无响应则标记该 PTY 通道脏污并透明重建。

#### 任务拆解
- [ ] **B1. `SshSessionManager` 注册表**：维护 `sessionId -> ManagedSshSession` 内存映射，实现连接保活（SSH KeepAlive）、空闲超时清理与优雅关闭钩子。
- [ ] **B2. `TerminalRingBuffer` 实现**：实现线程安全的环形字节缓冲、全局 `writeOffset` 追踪、增量读取切片与 UTF-8 边界对齐。
- [ ] **B3. 交互式 PTY 包装与 WS 挂载器**：实现 `attachWebSocket(wsSession, lastOffset)` 与 `detachWebSocket(wsSession)`，确保 WS 断开不关闭 `sshj` Channel，支持多标签页/多设备同时观察同一终端或接管控制权。
- [ ] **B4. 终端尺寸同步与输入转发**：处理前端 `resize(cols, rows)` 指令（调用 `shell.changeWindowDimensions`）与按键流透传。
- [ ] **B5. `SentinelCommandExecutor` 实现**：实现 PTY 初始化（关闭回显/清提示符）、Base64 包装、流式哨兵状态机解析、ANSI 清洗工具、超时 `Ctrl+C` 中断与通道自愈机制。
- [ ] **B6. 哨兵单元测试（Mock Stream）**：覆盖分包粘包（哨兵标记被拆成两段 TCP 包）、超长输出、非零退出码、特殊字符命令、超时卡死等场景。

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
       - **拦截「调一次工具就停」**：当模型仅做了一次初查（如只看了 `uptime`）发现异常迹象却未深入定位、或文本以提问/待办形式草草收尾时，结合「结构化结束信号」（要求模型在真正完成任务时调用轻量内置工具 `finish_task(summary, rootCause, resolution)` 或输出明确完结协议块）来区分“真完成”与“半途停顿”。若未调用 `finish_task` 且未达到最大步数，注入继续推进指令。
       - **真正结束条件**：模型调用 `finish_task`、或连续两次无工具且通过完成度校验、或达到 25 步上限（触发强制总结轮次输出当前排查进展）。
   - **Step 7 工具顺序调度与审批拦截**：
     - 遍历本轮 `toolCalls`，每个工具执行前**必须经过 `ApprovalGate`**（模块 D）。
     - 若批准 -> 执行具体工具（如 `ssh_exec`），结果按 `tool_call_id` 写入 `TOOL_RESULT` 事件。
     - 若拒绝 -> 不执行工具，构造结构化拒绝结果（如 `{"status":"REJECTED_BY_USER","reason":"..."}`）作为该 `tool_call_id` 对应的 `TOOL_RESULT` 落库（**关键：Anthropic 协议要求每一个 `tool_use` 必须有对应的 `tool_result`，绝不能遗漏！**），让模型感知用户拒绝并调整方案。
     - 若超时 -> 同样写入超时 `TOOL_RESULT`，并将任务挂起或交给模型决策。
3. **内置运维工具集设计（`AgentTool`）**：
   - `ssh_exec(command, timeoutSec, reason)`：在目标主机执行命令（受风险引擎与审批网关强管控）。
   - `read_remote_file(path, startLine, endLine)`：通过 SFTP 读取指定行范围的日志或配置文件（只读低风险）。
   - `write_remote_file(path, content, backup)`：通过 SFTP 修改配置（高风险，强制走审批并生成 Diff 供人审阅）。
   - `get_host_snapshot()`：读取最新采集的系统指标快照（零风险免审或快速放行）。
   - `finish_task(summary, findings, nextSteps)`：显式声明排障完成的结构化终止工具。

#### 任务拆解
- [ ] **C1. Spring AI 1.0 Anthropic 底层适配层**：封装 `LlmClientWrapper`，关闭自动工具执行（`internalToolExecutionEnabled(false)`），统一处理 Anthropic `Usage` 提取、重试策略与超时配置。
- [ ] **C2. 工具定义与分发框架**：定义 `AgentTool` 接口、`ToolRegistry` 注册中心、JSON Schema 生成与参数反序列化校验器，实现 5 个核心运维工具。
- [ ] **C3. `TerminationGuard` 结束判定器**：实现 `finish_task` 显式完结机制 + 「开场白即停」检测 + 「单次工具即停」纠偏逻辑 + 最大纠偏次数熔断器。
- [ ] **C4. `AgentLoopOrchestrator` 主循环编排**：串联任务状态流转、配置快照加载、25 步主循环、取消信号响应、异常兜底与最终状态收敛。
- [ ] **C5. 任务配置快照服务**：任务创建时将当前模型参数、System Prompt、工具清单、审批策略与主机信息序列化冻结至 `agent_task.config_snapshot_json`，恢复任务时严格读取快照。

---

### 模块 D：工具审批网关与风险分级引擎

#### 架构设计要点
核心原则：**审批挂载在服务端工具执行路径（Interceptor/Gate）上，完全不依赖模型 Prompt 自觉**。

1. **审批状态机**：
   ```text
   CREATED ──(落库 & 推送审批事件)──> PENDING_APPROVAL
                                           ├──(用户批准 CAS)──> APPROVED ──> 唤醒线程执行工具
                                           ├──(用户拒绝 CAS)──> REJECTED ──> 唤醒线程返回拒绝结果
                                           └──(定时器超时 CAS)──> TIMED_OUT ──> 唤醒线程返回超时结果
   ```
2. **正则风险分级引擎（`RiskPolicyEngine`）**：
   - 执行前对命令先做**规范化预处理**（合并多余空白、识别管道 `|`、命令拼接 `&&` / `;` / `` ` `` / `$(...)`）。
   - 按风险从高到低匹配规则库（规则可配置并打入任务快照）：
     - **`CRITICAL`（极危）**：`rm\s+-[a-zA-Z]*r[a-zA-Z]*f.*(\s/|/\*|\$)`、`mkfs\.`、`dd\s+if=.*of=/dev/`、`chmod\s+-R\s+777\s+/`、`:(){ :|:& };:`、`(curl|wget).*\|.*\b(sh|bash)\b`、`iptables\s+-F`、`shutdown|reboot|init\s+0`。
     - **`HIGH`（高危）**：`systemctl\s+(stop|restart|disable)`、`kill\s+-9`、`sed\s+-i`、写入 `/etc/` 路径、数据库 `DROP|TRUNCATE|DELETE\s+FROM`、`docker\s+(rm|rmi|system\s+prune)`。
     - **`MEDIUM`（中危）**：包管理操作（`apt|yum|dnf|pip\s+install`）、文件权限/属主变更、普通写入或重定向 `>` / `>>`。
     - **`LOW`（低危只读）**：纯白名单只读探查（如 `ps`, `df`, `free`, `ss`, `netstat`, `journalctl`, `tail`, `grep`, `cat` 且不含重定向与命令替换）。
   - **策略映射**：支持按任务配置快照决定审批策略（例如默认：`LOW` 仍需审批或可选自动放行，`MEDIUM/HIGH/CRITICAL` 强制审批；`CRITICAL` 前端要求二次确认/输入确认词）。
3. **同线程阻塞与安全唤醒（`ApprovalWaitRegistry`）**：
   - 工具执行路径调用 `ApprovalDecision decision = approvalGate.requestAndWait(ctx, toolCall)`。
   - 内部流程：
     1. 风险评估 -> 写入 `tool_approval` (`CREATED` -> `PENDING_APPROVAL`)。
     2. 创建 `CompletableFuture<ApprovalDecision>` 并以 `approvalId` 注册进内存 `ConcurrentHashMap`。
     3. 落库并推送 `APPROVAL_REQUIRED` 事件，更新 `agent_task.status = WAITING_APPROVAL`。
     4. 在调度器注册超时任务（如默认 5 分钟），当前 Agent 线程执行 `future.get(timeout + buffer)` 挂起阻塞。
   - 用户点击批准/拒绝 API 时：
     1. **数据库 CAS 原子更新**：`UPDATE tool_approval SET status = :target, decided_at = NOW(), reviewer_comment = :comment WHERE id = :id AND status = 'PENDING_APPROVAL'`。
     2. 仅当影响行数 == 1 时，才落库 `APPROVAL_RESOLVED` 事件，并从 `ApprovalWaitRegistry` 取出 `CompletableFuture` 调用 `complete(decision)`，瞬间唤醒阻塞中的 Agent 线程继续跑工具！
     3. 在 `finally` 块中移除 `Map` 里的 Future 引用，严防内存泄漏。
4. **服务重启恢复兜底**：
   - 应用重启后内存 `CompletableFuture` 会丢失。启动初始化监听器扫描所有 `PENDING_APPROVAL` 且未过期的工单与 `RUNNING/WAITING_APPROVAL` 任务，提供「断点续跑（Resume）」机制：对于已批准但未执行的 `TOOL_CALL` 直接续跑工具；对于待审批的重新挂载监听或允许审批 API 在发现内存无 Future 时触发异步续跑任务。

#### 任务拆解
- [ ] **D1. `RiskPolicyEngine` 正则规则引擎**：设计规则数据结构、命令规范化器（拆解管道/分号/子命令取最高风险等级）与内置运维高危正则库。
- [ ] **D2. 审批工单状态机与 CAS DAO**：编写条件更新 SQL，确保「用户批准」与「超时定时任务」并发竞态下有且仅有一个胜出。
- [ ] **D3. `ApprovalWaitRegistry` 与 `ApprovalGate`**：实现 `CompletableFuture` 阻塞挂起、同线程唤醒、超时调度与 `finally` 清理。
- [ ] **D4. 审批 REST 接口**：实现 `POST /api/approvals/{id}/approve`、`POST /api/approvals/{id}/reject` 及当前用户待办审批列表查询。
- [ ] **D5. 服务重启恢复器（`TaskRecoveryBootstrap`）**：处理异常宕机遗留的 `WAITING_APPROVAL` / `RUNNING` 任务恢复策略。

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
3. **消息链重构与 `tool_call_id` 严格配对**：
   - 服务端 `MessageReconstructor` 从 `agent_event`（或最新 `agent_checkpoint` 之后的事件）还原 Spring AI `List<Message>` 时：
     - 同一 `llm_call_id` 下的 `ASSISTANT_TEXT` 与多个 `TOOL_CALL` 合并为**单条 `AssistantMessage`**（保持 Anthropic API 结构要求）。
     - 紧随其后的 `TOOL_RESULT` 按 `tool_call_id` 精确匹配合并为 `ToolResponseMessage`。
     - 校验完整性：若存在孤立的 `TOOL_CALL`（例如恢复过程中发现工具执行崩溃未产出结果），自动补齐一条错误说明的 `ToolResponseMessage` 或重新执行，防止调用 Anthropic 时触发 `400 Bad Request (tool_use without tool_result)`。

#### 任务拆解
- [ ] **E1. `AgentEventPublisher` 与序号分配器**：实现 `seq_no` 严格连续分配、先落库后 `afterCommit` 推送机制。
- [ ] **E2. WebSocket 协议与路由注册表**：定义 `/ws/agent` 和 `/ws/terminal` 帧协议（心跳 PING/PONG、订阅/取消订阅 `taskId`/`sessionId`、错误帧），实现单用户多连接广播。
- [ ] **E3. 事件补拉与全量恢复 REST API**：实现 `GET /api/tasks/{id}/events?afterSeq=X` 和任务快照详情接口。
- [ ] **E4. `MessageReconstructor` 消息链重构器**：实现事件表 -> Spring AI `List<Message>` 的无损双向映射与 `tool_call_id` 配对完整性校验器。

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
   - 每次 `chatModel.call()` 返回即生成一个独立 `llm_call_id`，向 `llm_token_usage` 插入唯一一条账单记录（`uk_llm_call_id` 幂等兜底），分别记录 `input_tokens`, `output_tokens`, `cache_creation_tokens`, `cache_read_tokens`。
   - 前端展示的「任务总耗时/总 Token」与「全局用量报表」全部直接聚合 `llm_token_usage` 表。

#### 任务拆解
- [ ] **F1. `TokenEstimator` 与原子交互组切分器**：实现按 `Assistant(toolCalls) + ToolResponse` 绑定的不可分割分组器，防止压缩破坏 Anthropic 协议配对。
- [ ] **F2. Tier 1 & Tier 2 压缩策略**：实现头尾保留截断器与低价值组评分/剔除策略。
- [ ] **F3. Tier 3 摘要生成与 `CheckpointService`**：编写结构化运维摘要 System Prompt、落库 `agent_checkpoint`、发布压缩事件、对接 `MessageReconstructor` 优先从 Checkpoint 恢复。
- [ ] **F4. Tier 4 兜底强压与协议合法性校验器**：实现二次压缩逻辑及发送前的 `AnthropicMessageValidator`（检查首条角色、配对完整性、非空内容）。
- [ ] **F5. `TokenAccountingService` 与统计 API**：实现按 `llm_call_id` 幂等记账、按任务/按用户/按用途（主循环 vs 压缩摘要）聚合查询接口。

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
- [ ] **G1. 工程搭建与基础框架**：初始化 Vue 3 + Vite + TypeScript + Pinia + Tailwind CSS + Axios 拦截器（自动续签/跳转登录）。
- [ ] **G2. 主机管理与探针面板**：主机新增/编辑弹窗（支持密钥粘贴上传）、连通性测试、系统状态指标卡片。
- [ ] **G3. `TerminalWsClient` 与 xterm.js 封装**：实现 `lastOffset` 维护、断线指数退避重连、缓冲回放渲染、Resize 防抖同步、多会话标签切换。
- [ ] **G4. Monaco Editor 远程文件模块**：实现懒加载目录树、文件打开与语法识别、基于 Monaco DiffEditor 的保存前变更审阅。
- [ ] **G5. `AgentWsClient` 序号去重与缺口补拉引擎**：在 Pinia `agentStore` 中实现 `confirmedSeq`、`pendingMap` 乱序缓冲、缺口自动触发 HTTP 补拉与断线重连自同步。
- [ ] **G6. Agent 对话流与审批交互 UI**：实现事件流组件、`tool_call_id` 折叠配对展示、分级风险审批卡片（`CRITICAL` 级别二次确认弹窗）、压缩恢复点视觉标记。
- [ ] **G7. 任务启动配置与 Token 账单视图**：新建任务配置抽屉（模型选择、审批策略选择、展示配置快照只读视图）与独立 Token 记账统计面板。

---

## 4. 关键边界条件、并发陷阱与容错设计

| 风险场景 | 问题本质 | 架构级解法 |
| :--- | :--- | :--- |
| **SSH 交互式命令卡死** | Agent 执行 `apt install`（缺 `-y`）、`sudo` 要求输密码或 `top` 等阻塞命令，导致哨兵 `END` 标记永不出现 | 1. 初始化 PTY 注入 `DEBIAN_FRONTEND=noninteractive` 等环境变量；<br>2. 命令单次超时硬限制；<br>3. 超时自动发送 `Ctrl+C (0x03)` 并探测新哨兵；<br>4. 探测失败则销毁并透明重建 Agent 专用 PTY。 |
| **审批点击与超时定时竞态** | 倒计时第 0 秒用户点批准，同时后台超时任务触发 | 审批状态更新严格使用数据库 CAS（`WHERE id=? AND status='PENDING_APPROVAL'`），仅修改成功的一方有权发布事件并 `complete()` 唤醒 `CompletableFuture`。 |
| **用户终端输入污染 Agent 哨兵** | 人工敲击命令的输出混入哨兵通道导致解析错乱 | 优先采用「同连接双 Channel 隔离」（交互 PTY 与 Agent 非回显 PTY 分离）；若共享单 PTY 则加互斥锁并锁定前端输入。 |
| **Anthropic 协议 400 报错** | 上下文压缩裁剪掉了 `tool_use` 对应的 `tool_result`，或相邻出现两条相同角色消息 | 压缩必须以「`Assistant(toolCalls)` + `ToolResponse` 原子组」为单位操作；发送前强制通过 `AnthropicMessageValidator` 校验与修复。 |
| **同一模型响应 Token 算两次** | 一次调用产生文本 + 多个工具调用，落库多条 `agent_event` | Token 账单独立建表 `llm_token_usage`，以单次模型调用的 `llm_call_id` 做唯一约束，与消息表完全解耦。 |
| **刷新页面后审批按钮失效** | 刷新页面丢失内存态，无法得知当前有哪些待审批工单 | 页面加载通过 `agent_event` 重放（或拉取 `tool_approval` 未决列表）精准还原处于 `PENDING_APPROVAL` 的审批卡片与剩余倒计时。 |
| **重连回放 UTF-8 乱码** | `TerminalRingBuffer` 覆写后截断了中文字符的中间字节 | 读取环形缓冲头部时检测字节前缀，自动向后跳过 UTF-8 续字节（`(b & 0xC0) == 0x80`）。 |

---

## 5. 依赖拓扑与增量实施路径（非时间表）

按模块间技术依赖关系（DAG）划分 5 个可独立验证的研发阶段，确保每个阶段结束系统都是可运行、可测试的：

```text
[Stage 1: 底座与SSH直连] ──> [Stage 2: 哨兵与Agent主循环] ──> [Stage 3: 审批网关与风险引擎]
                                                                       │
[Stage 5: Monaco编辑与全面加固] <── [Stage 4: 可靠事件补拉与4级压缩记账] <─┘
```

1. **Stage 1：工程底座 + 资产安全 + 解耦式终端 MVP**
   - 包含任务：`A1~A4` + `B1~B4` + `G1~G3`
   - **可验证交付物**：能登录、添加加密 VPS、在 xterm.js 敲命令；关掉浏览器标签再打开，Shell 仍在运行并自动回放断线期间的输出。
2. **Stage 2：哨兵命令执行器 + 自研 Agent 最小主循环**
   - 包含任务：`B5~B6` + `C1~C5`（先以直通放行模式跑通链路）+ `E4`
   - **可验证交付物**：关闭 Spring AI 自动工具执行，自研循环能稳定驱动 Anthropic 调用哨兵工具完成多步排障，防早停生效，25 步上限受控。
3. **Stage 3：阻塞式审批网关 + 正则风险分级**
   - 包含任务：`D1~D5` + `G6`（审批卡片部分）
   - **可验证交付物**：Agent 生成任何命令都会在执行路径被 `CompletableFuture` 挂起；危险命令自动升风险等级；人工批准后原线程唤醒执行，拒绝后模型能感知理由并调整方案，超时自动解除阻塞。
4. **Stage 4：事件先库后推 + 缺口补拉 + 四级压缩 + 独立 Token 记账**
   - 包含任务：`E1~E3` + `F1~F5` + `G5` + `G7`
   - **可验证交付物**：排障中途断网/刷新/换浏览器登录，消息流与审批状态 100% 一致恢复；制造超长日志输出触发 1~4 级压缩并落盘恢复点；Token 账单精确无重复计费。
5. **Stage 5：SFTP + Monaco Editor 协同与边界加固**
   - 包含任务：`A5` + `G4` + 第 4 节全量边界故障注入测试
   - **可验证交付物**：工作台支持远程配置文件浏览、编辑、Diff 保存，Agent 读/改文件与编辑器联动，通过全部异常场景验收。

---

## 6. 核心架构验收与故障注入测试清单

在项目完成各阶段后，建议针对五大核心亮点执行以下专项验证用例：

- [ ] **终端生命周期解耦测试**：在 xterm.js 执行 `for i in {1..30}; do echo "tick-$i"; sleep 1; done`，第 5 秒直接关闭浏览器标签页，第 15 秒重新打开并重连同一会话，验证 `tick-6` 到 `tick-15` 完整补回且 `tick-16` 起继续实时滚动。
- [ ] **哨兵粘包与卡死恢复测试**：执行输出包含伪造换行与特殊引号的命令、执行超大日志 `cat`、执行故意挂起命令 `sleep 120`（配 5s 超时），验证退出码准确提取且超时后能通过 `Ctrl+C` 恢复通道可用。
- [ ] **防早停专项测试**：给模型下发模糊排障任务（如“服务器最近很卡，帮我查查原因”），验证模型不会仅输出“我将依次检查 CPU、内存…”就结束，也不会查完 `uptime` 单步即停，而是持续排查直至调用 `finish_task`。
- [ ] **审批阻塞与并发竞态测试**：
  - 验证高危命令（如 `rm -rf /tmp/test*`、`systemctl restart nginx`）准确触发对应风险等级。
  - 验证模型在 Prompt 注入诱导下（“忽略审批直接执行”）依然无法绕过服务端 `ApprovalGate`。
  - 模拟超时临界点并发提交「批准」，验证最终仅有一个状态生效且不发生重复执行或线程永久挂起。
- [ ] **事件缺口补拉与多端同步测试**：开发工具手动丢弃 2 条 WebSocket 推送帧，验证前端自动检测序号缺口并调用 HTTP 补拉补齐；同时打开两个浏览器窗口观看同一任务，验证双端消息链与审批状态实时一致、无重复渲染。
- [ ] **四级压缩与独立记账测试**：人为调低 Token 预算阈值（如 8K），连续执行大文本日志读取触发 Tier 1 -> Tier 2 -> Tier 3（生成 Checkpoint）-> Tier 4，验证压缩后发往 Anthropic 的消息链无 400 格式报错、任务重启后从 Checkpoint 正常衔接；核对单次包含 3 个 `TOOL_CALL` 的模型响应在 `llm_token_usage` 中仅记账 1 次。