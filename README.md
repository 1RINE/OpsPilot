# OpsPilot

OpsPilot 是一个 SSH 运维工作台。当前已接通 [修订方案](opspilot-revised.md) 的主机管理、人工终端、受控 Agent 诊断、持久化审批、事件恢复、上下文压缩、Token 记账与远程文件编辑。真实 Anthropic 服务联调需要配置本机 API 密钥。

## 本地启动

需要 Java 21、Maven、Node.js 22.12+（或 24）、Docker Compose 和 OpenSSL。

在项目根目录首次生成本地配置。保留已有配置和主密钥，否则已保存的 SSH 凭据将无法解密。

```sh
if [ ! -e .env ]; then
  (umask 077
   printf 'OPSPILOT_DB_PASSWORD=%s\n' "$(openssl rand -hex 24)"
   printf 'OPSPILOT_CREDENTIALS_KEY=%s\n' "$(openssl rand -base64 32)"
   printf 'OPSPILOT_JWT_KEY=%s\n' "$(openssl rand -base64 32)"
   printf 'OPSPILOT_BOOTSTRAP_USER=admin\n'
   printf 'OPSPILOT_BOOTSTRAP_PASSWORD=%s\n' "$(openssl rand -hex 16)") > .env
fi
docker compose up -d --wait mysql
set -a
. ./.env
set +a
mvn -f opspilot-backend/pom.xml spring-boot:run
```

使用 IntelliJ IDEA 打开 `opspilot-backend` 时，选择随项目提供的 `OpsPilot-local (.env)` 运行配置，使用 Java 21 启动。该配置引用上一级目录的 `.env`；修改 `.env` 后重新运行即可。直接新建主类运行配置不会自动加载 `.env`，可能会连接错误的数据库端口。

在另一个终端启动前端：

```sh
cd opspilot-frontend
npm ci
npm run dev
```

打开 [本地工作台](http://127.0.0.1:15173)，使用 `.env` 中的初始账号和密码登录。启动时仅在数据库没有用户时创建初始账号。前端和后端默认监听本机地址，Vite 将 API 和 WebSocket 请求代理到后端。前端固定使用 15173 端口，并读取根目录 `.env` 的 `OPSPILOT_PORT`；也可通过 `OPSPILOT_BACKEND_URL` 指定后端地址。

## 使用 SSH 终端

1. 添加主机并填写已通过可信渠道核对的 OpenSSH SHA256 主机指纹。支持密码或私钥认证。
2. 通过「主机管理」测试连接，或在工作台打开 SSH 终端。需要指标时点击「采集指标」。
3. 关闭浏览器标签页后再次打开工作台，从左侧选择原会话。Shell 由后端保持，工作台回放最近 512 KiB 的终端输出。当前标签页内发生网络重连时，只补发离线期间缺失的字节。
4. 在另一个标签页打开同一会话时可以观察输出，点击「接管输入」后获得控制。点击终端的关闭按钮会结束对应 SSH 会话。

当前单实例保存 PTY 和回放缓冲。无浏览器挂载的会话默认保留 30 分钟，可通过 `OPSPILOT_TERMINAL_IDLE_MINUTES` 调整。后端重启后，需要建立新的 SSH 会话。指标采样面向提供 `/proc`、`free`、`df` 和 `nproc` 的 Linux 主机。

## 检查

```sh
mvn -f opspilot-backend/pom.xml test
npm --prefix opspilot-frontend run test
npm --prefix opspilot-frontend run build
```

## Agent、审批与远程文件

先添加同一目标主机上的独立低权限 SSH 账号资产，再编辑人工终端主机，将该资产关联为「Agent 专用 SSH 账号」。Agent 账号必须与人工账号不同，且不能命名为 root。所有 Agent 探针与文件工具使用关联账号的加密凭据。

工作台右侧可直接输入自然语言问题开始对话，支持粘贴多行日志。默认由 Agent 根据问题选择工具，也可在「采集起点」选择初始探针。等待用户输入或任务完成后，可以在原对话中补充信息、回答问题和继续追问；分析中和待审批时禁止插入消息，以保持工具调用与结果成对。切换主机时显示对应主机的对话历史。未配置模型时会保存问题并明确提示配置要求，不会伪造 AI 回答。每次远端读取或修改均生成持久化审批。批准与过期检查使用数据库时间及条件更新。任务执行记录从 READY 领取为 DISPATCHING 后发送一次，重启遗留的 DISPATCHING 转为 UNKNOWN，任务等待人工核对。拒绝、过期和取消会阻止后续派发。

配置以下环境变量并重新启动后端后，自然语言问题和现场证据将交给 Spring AI Anthropic 分析：

- `OPSPILOT_ANTHROPIC_KEY` 为本机配置的 API 密钥。
- `OPSPILOT_MODEL` 为模型名称，默认 `claude-sonnet-4-5`。
- `OPSPILOT_ANTHROPIC_BASE_URL` 可选，默认 Anthropic 官方地址。

任务配置抽屉支持选择模型、审批策略、Temperature、输出上限、步数和上下文预算。模型白名单可通过 `OPSPILOT_ALLOWED_MODELS` 配置，逗号分隔。全部配置、工具定义、System Prompt、风险规则和目标画像在任务创建时冻结。

模型通过原生工具调用请求下一步。同一模型响应可包含多个工具调用，按原顺序逐次审批和执行，最多 25 步。完成必须引用已落库的成功工具证据。模型自动执行工具已关闭，所有操作由服务端审批后派发。

Agent 文件写入需要先在审批卡片打开完整 Monaco Diff 审阅，确认原文件摘要匹配后再批准。Agent 文件工具允许读取和修改 `/etc/nginx/`、`/var/log/nginx/` 内规范路径，拒绝敏感凭据命名和符号链接。写入审批包含完整新内容及原文件 SHA256 摘要，文件发生变化时需要重新读取和审批。人工文件编辑通过工作区「远程文件」打开，使用 Monaco 编辑器，审阅 Diff 后确认保存。支持 2 MiB 以内 UTF-8 文本，保存会保留文件权限和属主。

工作区支持终端、文件编辑器和上下分屏，支持拖动面板尺寸及折叠侧栏。

Agent 事件先落库后发送 WebSocket 事件和水位通知。页面按连续序号补拉事件，每两秒对账，刷新后从数据库恢复。上下文按输出截断、低价值事件剔除、摘要恢复点与二次压缩处理，仍超限会挂起任务。模型调用和摘要调用分别记账，按调用 ID 唯一约束去重。429 响应按有界退避重试，未确认的网络失败保留未知账单。通过 Anthropic 原始响应提取缓存细项，响应未提供的用量展示为未知。

本次已在本机生成仅当前用户可读的 `.env`，开发配置使用 MySQL 13307 和后端 18080 端口。若使用这些配置启动前端，需要指定后端：

```sh
OPSPILOT_BACKEND_URL=http://127.0.0.1:18080 npm --prefix opspilot-frontend run dev
```

有本地数据库配置时，可运行审批并发、任务恢复和模型编排集成测试：

```sh
set -a
. ./.env
set +a
OPSPILOT_INTEGRATION=true mvn -f opspilot-backend/pom.xml test
```

集成测试会写入测试主机和任务，请使用开发数据库。原生 Anthropic 工具响应使用本地 HTTP 测试服务器验证，生产 API 调用仍需有效密钥。

## 验收记录

代码实现与本地验收进度见 [实施与验收记录](docs/implementation-status.md)。真实 Anthropic 服务仍需有效密钥完成外部联调。本地协议模拟器已停止，当前运行的预览使用正常配置，开发数据库保留了带有测试标题的模拟任务和账单。
