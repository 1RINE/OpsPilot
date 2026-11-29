# OpsPilot 实施与验收记录

更新于 2026 年 11 月 24 日。

## 当前状态

修订版的五阶段功能已经实现，并完成下述本地验收。真实 Anthropic 服务联调仍等待有效 API 密钥。本地模型协议测试使用 HTTP 模拟响应，SSH 和 SFTP 使用真实 OpenSSH 容器，数据持久化使用真实 MySQL。

## 实现范围

| 修订版任务 | 已实现内容 | 主要代码 |
| --- | --- | --- |
| A1–A3 | Spring Boot、MyBatis-Plus、Flyway、JWT、一次性 WS Ticket、AES-GCM 凭据加密 | backend 的 auth、config、common 和 db/migration |
| A4–A5 | 主机管理、连接与指纹验证、Linux 指标、SFTP、原文件摘要校验、原子替换与权限保留 | HostService、SshConnector、HostTelemetry、RemoteFiles |
| B1–B4 | 独立 PTY 生命周期、固定容量回放、UTF-8 边界、多端观察与接管、尺寸同步、空闲清理 | SshSessions、ManagedTerminal、TerminalRingBuffer |
| B5–B6 | 固定探针、独立低权限账号、输出限量、非零退出与未知结果处理 | ProbeExecutor、ProbeExecutorTest |
| C1–C2 | Spring AI Anthropic、关闭自动执行、原生工具定义与严格参数验证、429 有界退避 | DiagnosticModel、ToolRegistry |
| C3–C5 | 防早停纠偏、证据结束判定、最多 25 步、取消、持久化多工具队列、完整配置快照 | AgentService、TaskConfiguration |
| D1–D5 | 风险分级、数据库时钟审批 CAS、冻结身份与参数、单次领取、待办接口、崩溃恢复与人工核对 | RiskPolicyEngine、AgentService、AgentController |
| E1–E4 | 事务提交后逐事件推送、心跳与订阅、序号分页补拉、原生消息组重建和配对验证 | AgentStore、AgentPush、MessageReconstructor、AnthropicMessageValidator |
| F1–F4 | Token 估算与校准、头尾截断、完整旧组去重、摘要恢复点、强压与预算硬限制 | TokenEstimator、ContextAssembler |
| F5 | 请求前建立独立账单、响应更新实际用量、缓存细项、摘要独立记账、未知用量保留 | DiagnosticModel、AgentController |
| G1–G3 | Vue、Pinia、Tailwind、鉴权续签、主机表单、真实 xterm 终端与重连 | api、workbench、HostDialog、TerminalPane |
| G4 | Monaco、目录浏览、语法识别、Diff、文件冲突处理、Agent 文件路径跳转 | RemoteEditor、FileApprovalReview |
| G5–G7 | Pinia 乱序缓冲和去重、缺口补拉、在线对账、任务历史、Markdown、分级审批、配置抽屉与账单 | agentStore、agentEvents、AgentPane、TaskOptions |

工作区支持终端与文件 Tab、上下分屏、面板尺寸调整和侧栏折叠。Agent 操作使用主机资产中关联的独立非 root SSH 账号。只读策略保留逐次审批，同时禁用写文件工具。模型白名单通过 OPSPILOT_ALLOWED_MODELS 配置。

## 已完成的验证

- 后端 25 项测试全部通过，包含真实 MySQL 的 11 项集成测试。
- 前端 5 项事件顺序与状态恢复测试全部通过，生产构建通过。
- 模拟 Anthropic 原生协议到真实 SSH 的完整诊断通过。一个响应提出三个探针，依次产生三次审批，结果按原调用 ID 成组恢复，最后以证据事件结束。
- 429 重试、开场白纠偏、未知用量、缓存用量和多工具单次记账通过本地 HTTP 协议测试。
- 在 8K 预算下触发摘要与四级强压，保留完整调用与结果组，通过原生请求组装及分用途记账检查。
- 浏览器双窗口同时观察任务，通过丢弃两个 WS 帧及完成事件帧验证补拉、去重与最终状态恢复。
- 在第 5 个 tick 关闭全部标签页，10 秒后重开，补回第 6–15 个 tick，并持续收到第 16–30 个 tick，完整 30 条输出各出现一次。
- 后端重启后旧 PTY 标为 DISCONNECTED，旧会话不能换取连接 Ticket，任务历史保留。
- 远端收到探针后强制终止后端。重启后执行标为 UNKNOWN，任务标为 NEEDS_RECONCILIATION，远端接收次数保持为 1。
- 真实 SFTP 的文件读取、原子写入和过期摘要拒绝通过。Agent 文件写入已验证完整 Diff 审阅、独立账号执行、完成证据和文件路径跳转。
- 浏览器分屏、连接保持、页面切换后的任务选择恢复通过。

## 仍待外部条件的验收

真实 Anthropic 的认证、实际模型行为、真实用量与服务端限流需要有效 OPSPILOT_ANTHROPIC_KEY。当前本机预览已经恢复为正常配置，协议模拟器已停止。开发库中的测试任务与模拟账单不代表实际 Anthropic 消费。

## 复验

在项目根目录启动开发数据库并加载本机 .env 后运行：

```sh
set -a
. ./.env
set +a
OPSPILOT_INTEGRATION=true mvn -f opspilot-backend/pom.xml test
npm --prefix opspilot-frontend run test
npm --prefix opspilot-frontend run build
```

集成测试以测试主机隔离数据并清理本轮记录。开发实例采用单后端进程，PTY 与字节缓存保存在该进程中。

## 2026-11-25 交互修订

- Agent 默认直接接收自然语言问题，初始探针可选；新增受任务状态和所有权校验的补充消息接口，后续问题进入已有模型上下文。
- 统一主机配置、任务配置、采集起点和对话历史的深色下拉菜单，支持方向键、回车、Escape、点击外部关闭和弹层越界处理。
- 新增 3 个 Agent MySQL 集成回归用例，后端 28 个测试、前端 5 个测试和生产构建通过。浏览器验证自由问题保存、未配置模型提示、模态框内菜单和快捷键选择；多轮界面使用隔离测试响应验证，真实模型联调仍待密钥。
