<script setup lang="ts">
import {
  computed,
  ref,
  defineAsyncComponent,
  onMounted,
  nextTick,
  onBeforeUnmount,
  watch,
} from "vue";
import { marked } from "marked";
import DOMPurify from "dompurify";
import { api, describe } from "./api";
import { useAgentStore } from "./agentStore";
import AppSelect from "./AppSelect.vue";
import {
  ArrowDown, ChevronRight, Clock3, HardDrive, Plus, Search,
  Send, Server, ShieldCheck, Sparkles, X,
} from "lucide-vue-next";
import TaskOptions, { type TaskOptions as Options } from "./TaskOptions.vue";

const emit = defineEmits<{ openFile: [path: string, hostId: number] }>();
const props = defineProps<{ hostId?: number; hostName?: string; settingsVersion?: number }>();
const FileApprovalReview = defineAsyncComponent(
  () => import("./FileApprovalReview.vue"),
);
const review = ref<any>();
const reviewed = ref(new Set<string>());
const now = ref(Date.now());

const observation = ref("");

const permissionPolicyOptions: {
  value: "DEFAULT" | "TRUSTED";
  label: string;
  description: string;
}[] = [
  { value: "DEFAULT", label: "默认模式", description: "只读自动执行，修改与危险操作需审批" },
  { value: "TRUSTED", label: "完全访问", description: "仅危险命令需审批，其余自动执行" },
];
function savedApprovalPolicy(): "DEFAULT" | "TRUSTED" {
  try {
    return localStorage.getItem("opspilot.approvalPolicy") === "TRUSTED" ? "TRUSTED" : "DEFAULT";
  } catch {
    return "DEFAULT";
  }
}
const suggestions = [
  { label: "排查服务 502", text: "网站偶尔返回 502，帮我分析原因。", icon: Server },
  { label: "查看磁盘占用", text: "磁盘快满了，帮我看看从哪里排查。", icon: HardDrive },
];

const capabilities = ref<{
  models: string[];
  defaultModel: string;
  defaultBudget: number;
  modelAvailable: boolean;
}>();
const taskOptions = ref<Options>({
  model: "",
  temperature: 0,
  maxTokens: 2048,
  maxSteps: 25,
  contextBudget: 16000,
  approvalPolicy: savedApprovalPolicy(),
});
const tasks = ref<Conversation[]>([]);
const agent = useAgentStore();
const selected = ref(agent.taskId);
const detail = computed(() => agent.detail);
const events = computed(() => agent.ordered.events);
type Conversation = {
  id: string;
  host_id: number | string;
  title: string;
  status: string;
};
const historyOpen = ref(false);
const historyQuery = ref("");
const historySearch = ref<HTMLInputElement>();
const historyButton = ref<HTMLButtonElement>();
const thread = ref<HTMLElement>();
const composer = ref<HTMLTextAreaElement>();
const followLatest = ref(true);
const showLatest = ref(false);
const drafts = ref<Record<string, string>>({});
function insertSuggestion(text: string) {
  draft.value = draft.value.trim() ? `${draft.value.trimEnd()}
${text}`.slice(0, 4000) : text;
  composer.value?.focus();
}
const draftKey = computed(() => selected.value || `host:${props.hostId ?? "none"}`);
const draft = computed({
  get: () => drafts.value[draftKey.value] ?? "",
  set: (value: string) => { drafts.value[draftKey.value] = value; },
});
const history = computed(() => {
  const query = historyQuery.value.trim().toLowerCase();
  return tasks.value.filter(task =>
    Number(task.host_id) === props.hostId && task.title.toLowerCase().includes(query),
  );
});
const pending = computed(() =>
  detail.value?.approvals.filter((item: any) => item.status === "PENDING_APPROVAL") ?? [],
);
const activeApproval = computed(() => pending.value[0]);
const rawTaskPolicy = computed(() => {
  if (!detail.value) return taskOptions.value.approvalPolicy;
  try {
    const parsed = JSON.parse(detail.value.task.config_snapshot_json || "{}");
    return typeof parsed.approvalPolicy === "string" ? parsed.approvalPolicy : "DEFAULT";
  } catch {
    return "DEFAULT";
  }
});
const currentPolicy = computed<"DEFAULT" | "TRUSTED">(() =>
  rawTaskPolicy.value === "TRUSTED" ? "TRUSTED" : "DEFAULT",
);
const policyModel = computed<"DEFAULT" | "TRUSTED">({
  get: () => currentPolicy.value,
  set: (next) => {
    void changePolicy(next);
  },
});
function parsedApprovalArgs(approval: any): Record<string, any> {
  if (!approval?.args_json) return {};
  try {
    return JSON.parse(approval.args_json);
  } catch {
    return {};
  }
}
function approvalSummary(approval: any): string {
  const args = parsedApprovalArgs(approval);
  if (approval.probe_id === "write_remote_file") {
    return `修改文件 ${args.path || ""}`.trim();
  }
  if (approval.probe_id === "read_remote_file") {
    return `读取文件 ${args.path || ""}`.trim();
  }
  return `执行 ${toolLabel(approval.probe_id)}`;
}
function remainingLabel(expireAt: string): string {
  const seconds = Math.max(0, Math.floor((Date.parse(expireAt) - now.value) / 1000));
  if (seconds <= 0) return "已过期";
  const mins = Math.floor(seconds / 60);
  const secs = String(seconds % 60).padStart(2, "0");
  return `${mins}:${secs} 后过期`;
}
const replyHint = computed(() => {
  if (!props.hostId) return "请先选择主机。";
  if (!selected.value) return "";
  if (!detail.value) return "正在载入对话…";
  if (!capabilities.value?.modelAvailable) return "配置模型后可继续追问。";
  const task = detail.value.task;
  if (Number(task.current_step) >= Number(task.max_steps)) return "已达到此任务步数上限，请新建对话。";
  if (task.status === "RUNNING") return "Agent 正在分析…";
  if (task.status === "NEEDS_RECONCILIATION") return "记录人工核对结果后即可继续。";
  if (!["WAITING_USER", "WAITING_APPROVAL", "COMPLETED", "INSUFFICIENT_EVIDENCE"].includes(task.status)) return "此任务已结束，请新建对话。";
  return "";
});
const canSend = computed(() => !!props.hostId && !!capabilities.value &&
  !busy.value && !!draft.value.trim() && (!selected.value || (!!detail.value && !replyHint.value)));
const sendLabel = computed(() =>
  activeApproval.value
    ? "拒绝并继续"
    : !selected.value && capabilities.value?.modelAvailable === false
      ? "保存问题"
      : "发送",
);
const toolLabels: Record<string, string> = {
  run_probe: "采集系统信息",
  read_remote_file: "读取远端文件",
  write_remote_file: "修改远端文件",
  get_host_snapshot: "获取主机指标",
  finish_task: "分析结果",
  ask_user: "Agent",
  disk_usage: "磁盘占用",
  memory: "内存",
  load: "系统负载",
  processes: "进程",
};
function toolLabel(name: string) {
  return toolLabels[name] ?? name;
}

const usage = ref<any[]>([]);
const visibleUsage = computed(() => selected.value
  ? usage.value.filter(item => item.task_id === selected.value)
  : usage.value,
);
const error = ref("");
const busy = ref(false);
const visibleEvents = computed(() =>
  events.value.filter(
    (event) =>
      ![
        "TOOL_RESULT",
        "TASK_STATUS_CHANGED",
        "APPROVAL_REQUIRED",
        "APPROVAL_RESOLVED",
      ].includes(event.event_type) &&
      !(
        event.event_type === "SYSTEM_NOTICE" &&
        event.payload?.kind === "MODEL_CORRECTION"
      ),
  ),
);
const hasDiagnosticProgress = computed(() =>
  events.value.some(
    (event) =>
      event.event_type === "TOOL_CALL" &&
      !["ask_user", "finish_task"].includes(event.payload?.tool),
  ),
);
const headerStatus = computed(() => {
  const task = detail.value?.task;
  if (!task) return null;
  const steps = `${task.current_step}/${task.max_steps} 步`;
  switch (task.status) {
    case "RUNNING":
      return {
        tone: "running",
        text: hasDiagnosticProgress.value ? `分析中 · ${steps}` : "思考中…",
      };
    case "WAITING_APPROVAL":
      return { tone: "waiting_approval", text: `待审批 · ${steps}` };
    case "NEEDS_RECONCILIATION":
      return { tone: "needs_reconciliation", text: "待核对" };
    case "COMPLETED":
      return {
        tone: "completed",
        text: hasDiagnosticProgress.value ? `已完成 · ${steps}` : "已完成",
      };
    case "INSUFFICIENT_EVIDENCE":
      return { tone: "waiting_approval", text: "证据不足" };
    case "MAX_STEPS_REACHED":
      return { tone: "failed", text: `达到步数上限 · ${steps}` };
    case "FAILED":
      return { tone: "failed", text: "失败" };
    case "CANCELLED":
      return { tone: "cancelled", text: "已取消" };
    case "WAITING_USER":
      if (capabilities.value?.modelAvailable === false) {
        return { tone: "idle", text: "未配置模型" };
      }
      if (visibleEvents.value.at(-1)?.event_type === "ERROR") {
        return { tone: "failed", text: "请求异常" };
      }
      return null;
    default:
      return { tone: "idle", text: statusLabel(task.status) };
  }
});
function thinkingMeta(text: unknown) {
  const value = typeof text === "string" ? text.trim() : "";
  return value ? `${value.length} 字` : "";
}
function markdown(text: string) {
  return DOMPurify.sanitize(marked.parse(text, { async: false }));
}
function resultFor(call: string | null) {
  return events.value.find(
    (event) =>
      event.event_type === "TOOL_RESULT" && event.tool_call_id === call,
  )?.payload;
}
function statusLabel(value: string) {
  const labels: Record<string, string> = {
    RUNNING: "运行中",
    WAITING_APPROVAL: "待审批",
    WAITING_USER: "对话中",
    COMPLETED: "已完成",
    FAILED: "失败",
    CANCELLED: "已取消",
    NEEDS_RECONCILIATION: "待核对",
    INSUFFICIENT_EVIDENCE: "证据不足",
    MAX_STEPS_REACHED: "达到步数上限",
  };
  return labels[value] ?? value;
}
function eventLabel(value: string) {
  return (
    (
      {
        USER_MESSAGE: "用户",
        ASSISTANT_THINKING: "思考过程",
        ASSISTANT_TEXT: "Agent",
        TOOL_CALL: "工具调用",
        CONTEXT_COMPRESSED: "上下文已压缩",
        ERROR: "任务提示",
        SYSTEM_NOTICE: "核对记录",
      } as Record<string, string>
    )[value] ?? value
  );
}
let timer: number;
let generation = 0;
let polling = false;
let socket: WebSocket | undefined;
let reconnect: number | undefined;

async function request(path: string, data?: unknown) {
  const result = await api({
    url: path,
    method: data === undefined ? "GET" : "POST",
    data,
  });
  return result.data.data;
}

async function loadCapabilities(force = false) {
  if (capabilities.value && !force) return;
  const previousDefault = capabilities.value?.defaultModel;
  const next = await request("/task-options");
  capabilities.value = next;
  if (
    !taskOptions.value.model ||
    !next.models.includes(taskOptions.value.model) ||
    (force && taskOptions.value.model === previousDefault)
  ) {
    taskOptions.value.model = next.defaultModel;
  }
  if (!force) {
    taskOptions.value.contextBudget = next.defaultBudget;
  }
}

async function refresh() {
  if (polling) return;
  polling = true;
  const version = generation;
  const id = selected.value;
  try {
    now.value = Date.now();
    await loadCapabilities();
    const list = await request("/tasks");
    const billing = await request("/usage");
    if (version !== generation) return;
    tasks.value = list;
    if (id && list.some((task: any) => task.id === id && Number(task.host_id) !== props.hostId)) {
      selected.value = "";
      return;
    }
    usage.value = billing;
    if (!id) return;
    await agent.sync();
  } catch (problem) {
    error.value = describe(problem);
  } finally {
    polling = false;
  }
}

async function act(run: () => Promise<void>) {
  if (busy.value) return;
  const actionHost = props.hostId;
  busy.value = true;
  error.value = "";
  try {
    await run();
    await refresh();
  } catch (problem) {
    if (actionHost === props.hostId) error.value = describe(problem);
  } finally {
    busy.value = false;
  }
}

async function changePolicy(nextPolicy: "DEFAULT" | "TRUSTED") {
  taskOptions.value.approvalPolicy = nextPolicy;
  try {
    localStorage.setItem("opspilot.approvalPolicy", nextPolicy);
  } catch {
    // Ignore storage write errors in restricted contexts.
  }
  if (
    selected.value &&
    detail.value &&
    !["CANCELLED", "FAILED"].includes(detail.value.task.status)
  ) {
    await act(async () => {
      await api.put(`/tasks/${selected.value}/policy`, { approvalPolicy: nextPolicy });
    });
  }
}

async function approve(approval: any) {
  if (
    approval.risk === "CRITICAL" &&
    !window.confirm("这是极高风险操作。请再次确认目标主机与完整参数后批准。")
  )
    return;
  await act(async () => {
    await request("/approvals/" + approval.id + "/approve", {});
  });
}
async function send() {
  if (!canSend.value) return;
  const hostId = props.hostId;
  const taskId = selected.value;
  const approvalId = activeApproval.value?.id;
  const key = draftKey.value;
  const message = draft.value.trim();
  await act(async () => {
    if (approvalId) {
      await request(`/approvals/${approvalId}/reject`, {
        reason: message,
        continueAfterReject: true,
      });
    } else if (taskId) {
      await request(`/tasks/${taskId}/messages`, { text: message });
    } else {
      const task = await request("/tasks", {
        hostId,
        goal: message,
        probeId: null,
        options: taskOptions.value,
      });
      if (hostId === props.hostId && !selected.value) {
        selected.value = task.id;
      }
    }
    delete drafts.value[key];
    if (hostId === props.hostId) {
      followLatest.value = true;
      void scrollLatest();
    }
  });
}

async function toggleHistory() {
  if (historyOpen.value) {
    historyOpen.value = false;
    historyButton.value?.focus();
    return;
  }
  historyQuery.value = "";
  historyOpen.value = true;
  await nextTick();
  historySearch.value?.focus();
}

async function selectConversation(id: string) {
  if (busy.value) return;
  selected.value = id;
  historyOpen.value = false;
  error.value = "";
  if (!id) {
    await nextTick();
    composer.value?.focus();
  } else {
    historyButton.value?.focus();
    void scrollLatest();
  }
}
watch(() => props.hostId, () => {
  selected.value = "";
  historyOpen.value = false;
  error.value = "";
});

async function scrollLatest() {
  await nextTick();
  if (!thread.value) return;
  thread.value.scrollTop = thread.value.scrollHeight;
  followLatest.value = true;
  showLatest.value = false;
}
function onThreadScroll() {
  const element = thread.value;
  if (!element) return;
  followLatest.value = element.scrollHeight - element.scrollTop - element.clientHeight < 72;
  if (followLatest.value) showLatest.value = false;
}
watch(
  [
    () => events.value.length,
    () => pending.value.length,
    () => detail.value?.task?.status,
    () => agent.streaming?.text.length ?? 0,
    () => agent.streaming?.thinking.length ?? 0,
  ],
  () => {
    if (followLatest.value) void scrollLatest();
    else showLatest.value = true;
  },
);

async function connect() {
  socket?.close();
  const id = selected.value;
  const version = generation;
  if (!id) return;
  try {
    const { ticket } = await request("/tasks/" + id + "/ws-ticket", {});
    if (version !== generation) return;
    const url = new URL("/ws/agent", window.location.href);
    url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
    url.searchParams.set("task", id);
    const next = new WebSocket(url, ["opspilot.agent", "ticket." + ticket]);
    socket = next;
    next.onmessage = ({ data }) => {
      if (version !== generation) return;
      try {
        const frame = JSON.parse(data);
        agent.receive(frame);
        if (!["stream_delta", "stream_snapshot", "stream_end"].includes(frame.type)) {
          void refresh();
        }
      } catch (problem) {
        error.value = describe(problem);
      }
    };
    next.onopen = () => void refresh();
    next.onclose = () => {
      if (version === generation) reconnect = window.setTimeout(connect, 3000);
    };
  } catch {
    if (version === generation) reconnect = window.setTimeout(connect, 5000);
  }
}
watch(selected, () => {
  review.value = undefined;
  observation.value = "";
  followLatest.value = true;
  showLatest.value = false;
  generation++;
  window.clearTimeout(reconnect);
  agent.select(selected.value);
  void refresh();
  void connect();
});
watch(
  () => props.settingsVersion,
  () => {
    void loadCapabilities(true).catch((problem) => {
      error.value = describe(problem);
    });
  },
);
onMounted(() => {
  void refresh();
  if (selected.value) void connect();
  timer = window.setInterval(refresh, 2000);
});
onBeforeUnmount(() => {
  generation++;
  window.clearTimeout(reconnect);
  socket?.close();
  window.clearInterval(timer);
});
</script>

<template>
  <section class="agent-pane" aria-label="OpsPilot Agent">
    <header class="agent-heading">
      <div class="agent-context">
        <Server :size="15" />
        <div class="agent-context-text">
          <span class="agent-context-name" :title="hostName">{{ hostName || "未选择主机" }}</span>
          <span v-if="headerStatus" class="agent-status" role="status">
            <span :class="['agent-status-dot', headerStatus.tone]"></span>
            {{ headerStatus.text }}
          </span>
        </div>
      </div>
      <div class="agent-header-actions">
        <button ref="historyButton" type="button" class="icon-button" aria-label="对话历史" title="对话历史"
          :aria-expanded="historyOpen" :disabled="!hostId" @click="toggleHistory"><Clock3 :size="17" /></button>
        <button type="button" class="agent-new" :disabled="!hostId || busy" @click="selectConversation('')">
          <Plus :size="15" /> 新对话
        </button>
      </div>
    </header>

    <section v-if="historyOpen" class="agent-history" aria-label="对话历史" @keydown.esc.stop="toggleHistory">
      <div class="agent-history-title">
        <h2>对话历史</h2>
        <button type="button" class="icon-button" aria-label="返回对话" title="返回对话" @click="toggleHistory"><X :size="17" /></button>
      </div>
      <label class="agent-search"><Search :size="15" />
        <input ref="historySearch" v-model="historyQuery" type="search" aria-label="搜索对话" placeholder="搜索当前主机的对话" />
      </label>
      <p v-if="!history.length" class="agent-muted">{{ historyQuery ? "没有匹配的对话" : "这台主机还没有对话" }}</p>
      <button v-for="task in history" :key="task.id" type="button" class="history-entry"
        :aria-current="task.id === selected ? 'true' : undefined" :disabled="busy" @click="selectConversation(task.id)">
        <span><strong>{{ task.title }}</strong><small>{{ statusLabel(task.status) }}</small></span>
        <ChevronRight :size="15" />
      </button>
    </section>

    <div v-show="!historyOpen" ref="thread" class="agent-thread" @scroll.passive="onThreadScroll">
      <div v-if="!selected" class="agent-welcome">
        <span class="agent-welcome-icon"><Sparkles :size="26" :stroke-width="1.6" /></span>
        <h2>{{ hostId ? "想排查什么？" : "先选择一台主机" }}</h2>
        <p>{{ hostId ? "描述故障或粘贴日志，从一个问题开始。" : "选择主机后，可以提问或查看历史对话。" }}</p>
        <div v-if="hostId" class="agent-suggestions">
          <button v-for="item in suggestions" :key="item.label" type="button" :disabled="busy"
            @click="insertSuggestion(item.text)">
            <component :is="item.icon" :size="15" />
            {{ item.label }}
          </button>
        </div>
      </div>
      <p v-else-if="!detail" class="agent-muted" role="status">正在载入对话…</p>
    <template v-if="detail">
      <h2 class="agent-thread-title">{{ detail.task.title }}</h2>
      <form
        v-if="detail.task.status === 'NEEDS_RECONCILIATION'"
        @submit.prevent="
          act(async () => {
            await request('/tasks/' + selected + '/reconcile', {
              reason: observation,
            });
          })
        "
      >
        <label
          >人工核对事实<textarea
            v-model="observation"
            required
            maxlength="1000"
          ></textarea>
        </label>
        <button :disabled="busy">记录核对结果</button>
      </form>
      <template v-for="event in visibleEvents" :key="event.seq_no">
        <details v-if="event.event_type === 'ASSISTANT_THINKING'" class="thinking-card">
          <summary class="thinking-summary">
            <ChevronRight :size="13" class="thinking-chevron" />
            <span>思考过程</span>
            <span v-if="thinkingMeta(event.payload.text)" class="thinking-meta">{{
              thinkingMeta(event.payload.text)
            }}</span>
          </summary>
          <div class="thinking-body">{{ event.payload.text }}</div>
        </details>
        <article
          v-else
          class="event-card"
          :class="{
            'user-event': event.event_type === 'USER_MESSAGE',
            'tool-event': event.event_type === 'TOOL_CALL' && !['ask_user', 'finish_task'].includes(event.payload.tool),
          }"
        >
          <span v-if="event.event_type !== 'USER_MESSAGE' && (event.event_type !== 'TOOL_CALL' || ['ask_user', 'finish_task'].includes(event.payload.tool))" class="event-author">
            {{ event.event_type === "TOOL_CALL" ? toolLabel(event.payload.tool) : eventLabel(event.event_type) }}
          </span>
          <p v-if="event.event_type === 'USER_MESSAGE'" class="agent-user-text">{{ event.payload.text }}</p>
          <div v-else-if="event.event_type === 'TOOL_CALL' && ['ask_user', 'finish_task'].includes(event.payload.tool) && resultFor(event.tool_call_id)?.text"
            class="agent-message" v-html="markdown(resultFor(event.tool_call_id)?.text)"></div>
          <details v-else-if="event.event_type === 'TOOL_CALL'">
            <summary>
              {{ toolLabel(event.payload.tool) }} ·
              {{ resultFor(event.tool_call_id)?.status ?? "等待结果" }}
            </summary>
            <pre>{{ JSON.stringify(event.payload, null, 2) }}</pre>
            <button
              v-if="resultFor(event.tool_call_id)?.path"
              @click="
                emit(
                  'openFile',
                  resultFor(event.tool_call_id)?.path,
                  detail.task.host_id,
                )
              "
            >
              打开 {{ resultFor(event.tool_call_id)?.path }}
            </button>
            <pre v-if="resultFor(event.tool_call_id)">{{
              JSON.stringify(resultFor(event.tool_call_id), null, 2)
            }}</pre>
          </details>
          <div
            v-else-if="event.payload.text || event.payload.message"
            class="agent-message"
            v-html="markdown(event.payload.text ?? event.payload.message)"
          ></div>
          <pre v-else>{{ JSON.stringify(event.payload, null, 2) }}</pre>
        </article>
      </template>
      <FileApprovalReview
        v-if="review"
        :host-id="detail.task.host_id"
        :arguments="review.args_json"
        @cancel="review = undefined"
        @reviewed="
          reviewed.add(review.id);
          review = undefined;
        "
      />
      <template v-if="agent.streaming">
        <details
          v-if="agent.streaming.thinking"
          class="thinking-card streaming-thinking"
        >
          <summary class="thinking-summary">
            <span v-if="!agent.streaming.text" class="thinking-pulse"></span>
            <ChevronRight :size="13" class="thinking-chevron" />
            <span>{{ agent.streaming.text ? "思考过程" : "思考中…" }}</span>
            <span class="thinking-meta">{{ thinkingMeta(agent.streaming.thinking) }}</span>
          </summary>
          <div class="thinking-body">{{ agent.streaming.thinking }}</div>
        </details>
        <article v-if="agent.streaming.text" class="event-card">
          <span class="event-author">Agent</span>
          <div
            class="agent-message streaming-message"
            v-html="markdown(agent.streaming.text)"
          ></div>
        </article>
        <div
          v-else-if="agent.streaming.tool"
          class="thinking-live"
          role="status"
        >
          <span class="thinking-pulse"></span>
          <span>正在准备 {{ toolLabel(agent.streaming.tool) }}…</span>
        </div>
        <div
          v-else-if="!agent.streaming.thinking"
          class="thinking-live"
          role="status"
        >
          <span class="thinking-pulse"></span>
          <span>思考中…</span>
        </div>
      </template>
      <div
        v-else-if="detail.task.status === 'RUNNING' && !pending.length"
        class="thinking-live"
        role="status"
      >
        <span class="thinking-pulse"></span>
        <span>思考中…</span>
      </div>
    </template>
    </div>

    <footer v-show="!historyOpen" class="agent-footer">
      <button v-if="showLatest" type="button" class="agent-jump" @click="scrollLatest"><ArrowDown :size="14" /> 最新消息</button>
      <section
        v-if="activeApproval"
        class="approval-dock"
        :class="activeApproval.risk.toLowerCase()"
        aria-label="待审批操作"
      >
        <div class="approval-dock-head">
          <span class="badge">{{ activeApproval.risk }}</span>
          <strong class="approval-dock-title ellipsis">{{ approvalSummary(activeApproval) }}</strong>
          <span v-if="pending.length > 1" class="approval-dock-queue">还有 {{ pending.length - 1 }} 项</span>
        </div>
        <p class="approval-dock-meta">
          <span>{{ activeApproval.execution_username ? activeApproval.execution_username + '@' : '' }}{{ activeApproval.hostname }}{{ activeApproval.target_port ? ':' + activeApproval.target_port : '' }}</span>
          <span>{{ remainingLabel(activeApproval.expire_at) }}</span>
        </p>
        <details class="approval-dock-details">
          <summary>查看参数与主机指纹</summary>
          <pre>{{ activeApproval.args_json || activeApproval.command }}</pre>
          <code v-if="activeApproval.host_fingerprint" class="approval-dock-fp">{{ activeApproval.host_fingerprint }}</code>
        </details>
        <div class="approval-dock-actions">
          <button
            v-if="activeApproval.probe_id === 'write_remote_file'"
            type="button"
            :disabled="busy"
            @click="review = activeApproval"
          >
            审阅 Diff
          </button>
          <button
            type="button"
            class="primary"
            :disabled="
              busy ||
              (activeApproval.probe_id === 'write_remote_file' &&
                !reviewed.has(activeApproval.id))
            "
            @click="approve(activeApproval)"
          >
            批准执行
          </button>
          <button
            type="button"
            :disabled="busy"
            @click="
              act(async () => {
                await request('/approvals/' + activeApproval.id + '/reject', {
                  reason: '',
                  continueAfterReject: false,
                });
              })
            "
          >
            拒绝
          </button>
        </div>
      </section>
      <p v-if="error" class="alert" role="alert">{{ error }}</p>
      <form class="agent-compose" aria-label="发送消息" @submit.prevent="send">
        <textarea ref="composer" v-model="draft" :aria-label="selected ? '继续对话' : '你的问题'"
          :placeholder="activeApproval ? '输入指示：拒绝本次操作并让 Agent 按你的要求继续当前对话…' : (selected ? '补充日志或继续追问…' : '输入问题，或粘贴日志…')"
          :disabled="!hostId || busy" rows="3" maxlength="4000"
          @keydown.ctrl.enter.prevent="send" @keydown.meta.enter.prevent="send"></textarea>
        <div class="agent-compose-bar">
          <div class="agent-compose-tools">
            <AppSelect
              v-model="policyModel"
              label="权限模式"
              class="policy-select"
              :options="permissionPolicyOptions"
              :disabled="!hostId || busy || (!!detail && ['CANCELLED', 'FAILED'].includes(detail.task.status))"
            />
            <TaskOptions v-if="!selected && capabilities" compact v-model="taskOptions" :capabilities="capabilities" />
            <details :key="selected" class="agent-meta">
              <summary>{{ selected ? "对话详情" : "用量" }}</summary>
              <div class="agent-meta-content">
                <template v-if="detail">
                  <p class="agent-muted">
                    状态：{{ statusLabel(detail.task.status) }} · 步数 {{ detail.task.current_step }}/{{ detail.task.max_steps }}
                  </p>
                  <div class="agent-task-actions">
                    <button v-if="['RUNNING', 'WAITING_APPROVAL', 'WAITING_USER'].includes(detail.task.status)"
                      type="button" :disabled="busy" @click="act(() => request('/tasks/' + selected + '/cancel', {}))">停止任务</button>
                    <button v-if="detail.task.status === 'WAITING_USER' && capabilities?.modelAvailable"
                      type="button" :disabled="busy" @click="act(() => request('/tasks/' + selected + '/resume', {}))">继续分析</button>
                  </div>
                  <details><summary>任务配置快照</summary><pre>{{ detail.task.config_snapshot_json }}</pre></details>
                </template>
                <p class="agent-muted">Token 用量</p>
                <p v-if="!visibleUsage.length" class="agent-muted">暂无模型账单</p>
                <p v-for="item in visibleUsage" :key="item.task_id + item.call_purpose" class="agent-muted">
                  {{ item.model_name }} · {{ item.call_purpose }} · {{ item.calls }} 次<br />
                  输入 {{ item.input_tokens ?? "未知" }} / 输出 {{ item.output_tokens ?? "未知" }}<br />
                  缓存写入 {{ item.cache_creation_tokens ?? "未知" }} / 读取 {{ item.cache_read_tokens ?? "未知" }}
                  <span v-if="item.unknown_calls"> · {{ item.unknown_calls }} 次用量未知</span>
                </p>
              </div>
            </details>
          </div>
          <button type="submit" class="agent-send" :disabled="!canSend" :title="sendLabel + '（Ctrl / ⌘ + Enter）'">
            <Send :size="15" /> {{ busy ? "处理中" : sendLabel }}
          </button>
        </div>
      </form>
      <p class="agent-footer-note" role="status">
        <template v-if="replyHint">{{ replyHint }}</template>
        <template v-else-if="activeApproval"><ShieldCheck :size="14" /> 可批准/拒绝上方操作，或直接输入指示继续当前对话</template>
        <template v-else-if="capabilities?.modelAvailable === false">模型未配置 · 可先保存问题</template>
        <template v-else-if="currentPolicy === 'TRUSTED'"><ShieldCheck :size="14" /> 完全访问 · 仅危险命令需审批</template>
        <template v-else><ShieldCheck :size="14" /> 默认模式 · 只读自动执行，修改与危险操作需审批</template>
      </p>
    </footer>
  </section>
</template>

<style scoped>
.agent-pane {
  --agent-accent: #c7bbff;
  flex: 1;
  min-height: 0;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: #121925;
}
.agent-heading {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 58px;
  padding: 10px 14px;
  border-bottom: 1px solid #263143;
}
.agent-context, .agent-header-actions, .agent-compose-tools, .agent-task-actions {
  display: flex;
  align-items: center;
  gap: 7px;
}
.agent-context { min-width: 0; color: #a7b8cd; }
.agent-context-text { min-width: 0; }
.agent-context-name {
  display: block;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  font-size: 13px;
  font-weight: 650;
  color: #e4eaf6;
}
.agent-status { display: flex; align-items: center; gap: 5px; color: #a5b3c8; font-size: 11px; }
.agent-status-dot { width: 6px; height: 6px; border-radius: 50%; background: #8b97ab; }
.agent-status-dot.running { background: #b6a5ff; }
.agent-status-dot.waiting_approval, .agent-status-dot.needs_reconciliation { background: #f0c17f; }
.agent-status-dot.completed { background: #83d9b0; }
.agent-status-dot.failed { background: #f07786; }
.agent-header-actions { flex: none; }
.agent-new { color: #e5deff; font-size: 12px; background: #292741; border-color: #464063; }
.agent-new:hover:not(:disabled) { background: #383357; }
.agent-thread, .agent-history {
  flex: 1 1 0;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
  padding: 16px 13px 16px 16px;
}
.agent-thread-title { margin-bottom: 15px; font-size: 15px; line-height: 1.5; overflow-wrap: anywhere; }
.agent-welcome {
  display: grid;
  justify-items: center;
  align-content: center;
  min-height: 100%;
  gap: 9px;
  padding-block: 18px;
  text-align: center;
}
.agent-welcome-icon {
  display: grid;
  place-items: center;
  width: 56px;
  height: 56px;
  margin-bottom: 7px;
  background: #28253d;
  border: 1px solid #474165;
  border-radius: 16px;
  color: var(--agent-accent);
}
.agent-welcome h2 { font-size: 21px; letter-spacing: -.02em; }
.agent-welcome p, .agent-muted { color: #a5b3c7; font-size: 13px; line-height: 1.65; }
.agent-suggestions { display: flex; justify-content: center; flex-wrap: wrap; gap: 7px; margin-top: 10px; }
.agent-suggestions button { font-size: 12px; background: #192335; border-color: #334057; color: #d6dfef; }
.agent-suggestions button svg { color: #a89bd7; }
.agent-history-title { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; }
.agent-history-title h2 { font-size: 16px; }
.agent-search { position: relative; display: block; margin-bottom: 12px; }
.agent-search svg { position: absolute; left: 11px; top: 11px; color: #a5b3c7; }
.agent-search input:not([type=file]) { padding-left: 34px; }
.history-entry {
  width: 100%;
  justify-content: space-between;
  text-align: left;
  padding: 10px;
  margin-bottom: 6px;
  background: #192335;
}
.history-entry[aria-current=true] { border-color: #7469a3; background: #292640; }
.history-entry > span { min-width: 0; }
.history-entry strong, .history-entry small { display: block; }
.history-entry strong { overflow: hidden; text-overflow: ellipsis; font-size: 13px; }
.history-entry small { color: #a5b3c7; font-size: 11px; margin-top: 3px; }
.event-card, .approval-card {
  display: grid;
  gap: 6px;
  margin-bottom: 14px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.event-card { color: #e0e6f3; }
.event-author { color: #b9acd9; font-size: 12px; font-weight: 650; }
.agent-message, .agent-user-text { font-size: 13px; line-height: 1.7; }
.agent-message :deep(p + p) { margin-top: 8px; }
.agent-message :deep(ul), .agent-message :deep(ol) { padding-left: 20px; }
.agent-message :deep(ul) { list-style: disc; }
.agent-message :deep(ol) { list-style: decimal; }
.agent-message :deep(pre) { padding: 8px; background: #0f1521; border-radius: 6px; white-space: pre-wrap; }
.agent-user-text { white-space: pre-wrap; }
.user-event {
  width: fit-content;
  max-width: 94%;
  margin-left: auto;
  padding: 8px 13px;
  border: 1px solid #373354;
  border-radius: 10px;
  background: #242238;
}
.tool-event { padding: 8px 10px; border: 1px solid #2d3a50; background: #151e2d; border-radius: 8px; color: #bcc9dd; font-size: 12px; }
.thinking-card {
  margin-bottom: 10px;
  color: #8c9bb3;
  font-size: 12px;
}
.thinking-summary {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 6px 3px 2px;
  border-radius: 6px;
  color: #8c9bb3;
  font-size: 12px;
  font-weight: 500;
  user-select: none;
  list-style: none;
}
.thinking-summary::-webkit-details-marker { display: none; }
.thinking-summary:hover { color: #b9c5d9; background: #192335; }
.thinking-chevron {
  color: #7787a1;
  transition: transform 0.15s ease;
  flex: none;
}
.thinking-card[open] .thinking-chevron { transform: rotate(90deg); }
.thinking-meta { color: #677792; font-size: 11px; font-weight: 400; }
.thinking-body {
  margin: 6px 0 4px 6px;
  padding: 4px 0 4px 12px;
  border-left: 2px solid #2f3b52;
  color: #8c9bb3;
  font-size: 12px;
  line-height: 1.65;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 280px;
  overflow-y: auto;
}
.thinking-live {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  margin: 2px 0 12px;
  color: #9ba8c0;
  font-size: 12px;
}
.thinking-pulse {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #b6a5ff;
  animation: thinking-pulse 1.4s ease-in-out infinite;
}
@keyframes thinking-pulse {
  0%, 100% { opacity: 0.35; transform: scale(0.85); }
  50% { opacity: 1; transform: scale(1.1); }
}
.streaming-message :deep(> *:last-child)::after,
.streaming-message:empty::after {
  content: "";
  display: inline-block;
  width: 6px;
  height: 1em;
  margin-left: 3px;
  vertical-align: -2px;
  border-radius: 1px;
  background: var(--agent-accent);
  animation: stream-blink 0.9s steps(2, start) infinite;
}
@keyframes stream-blink {
  0%, 100% { opacity: 0.9; }
  50% { opacity: 0.15; }
}
.agent-pane summary { cursor: pointer; }
.approval-dock {
  display: grid;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid #495d75;
  border-radius: 10px;
  background: #172231;
}
.approval-dock.medium, .approval-dock.high { border-color: #a87d4c; }
.approval-dock.critical { border-color: #f07786; background: #2d1c26; }
.approval-dock-head {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}
.approval-dock-title { font-size: 13px; color: #eef3fb; min-width: 0; flex: 1; }
.approval-dock-queue { color: #f0c17f; font-size: 11px; white-space: nowrap; }
.approval-dock-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  color: #96a7be;
  font-size: 11.5px;
}
.approval-dock-details summary {
  color: #9fb0c7;
  font-size: 11.5px;
  user-select: none;
}
.approval-dock-details pre {
  margin-top: 6px;
  padding: 7px 8px;
  border-radius: 6px;
  background: #0f1622;
  max-height: 120px;
}
.approval-dock-fp {
  display: block;
  margin-top: 5px;
  font-size: 11px;
  color: #8fa1ba;
  word-break: break-all;
}
.approval-dock-actions {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.approval-dock-actions button { min-height: 30px; padding: 4px 11px; font-size: 12px; }
.agent-thread form { display: grid; gap: 8px; margin-bottom: 12px; }
pre {
  font: 12px/1.6 Menlo, monospace;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 220px;
  overflow: auto;
}
.agent-footer {
  position: relative;
  flex: none;
  display: grid;
  gap: 8px;
  padding: 10px 13px 12px;
  border-top: 1px solid #283344;
  background: #141c29;
}
.agent-compose { border: 1px solid #3b455d; border-radius: 12px; background: #101824; min-width: 0; }
.agent-compose:focus-within { border-color: #8d7db9; }
.agent-compose textarea {
  display: block;
  width: 100%;
  min-height: 74px;
  max-height: 150px;
  resize: vertical;
  padding: 10px 11px 4px;
  border: 0;
  outline: none;
  background: transparent;
  color: #e9eef9;
  font-size: 14px;
  line-height: 1.6;
}
.agent-compose textarea::placeholder { color: #9aa8be; }
.agent-compose-bar { display: flex; align-items: center; justify-content: space-between; gap: 5px; padding: 5px 7px 7px; }
.agent-compose-tools { gap: 4px; min-width: 0; }
.agent-compose-tools :deep(.app-select) { width: auto; min-width: 98px; max-width: 142px; }
.agent-compose-tools :deep(.select-trigger) {
  min-height: 32px;
  gap: 3px;
  padding: 4px 7px;
  font-size: 12px;
}
.agent-meta > summary {
  list-style: none;
  cursor: pointer;
  color: #b6c0d2;
  font-size: 12px;
  padding: 6px 4px;
  white-space: nowrap;
  border-radius: 4px;
}
.agent-meta > summary:hover, .agent-meta[open] > summary { background: #25304a; }
.agent-meta-content {
  position: absolute;
  z-index: 2;
  inset: auto 13px calc(100% + 6px);
  max-height: min(320px, 42vh);
  overflow: auto;
  display: grid;
  gap: 8px;
  padding: 12px;
  border: 1px solid #495571;
  border-radius: 9px;
  background: #1b2638;
  box-shadow: 0 10px 30px #090e17ae;
}
.agent-task-actions { flex-wrap: wrap; }
.agent-send { color: #201a32; background: #c7bbff; border-color: #dacfff; font-size: 12px; font-weight: 700; }
.agent-send:hover:not(:disabled) { background: #ded4ff; }
.agent-footer-note { display: flex; align-items: center; gap: 5px; color: #a5b3c7; font-size: 11px; line-height: 1.4; }
.agent-jump { position: absolute; z-index: 1; right: 14px; bottom: calc(100% + 8px); font-size: 12px; box-shadow: 0 3px 15px #090e17ae; }
@media (max-height: 560px) {
  .agent-compose textarea { height: 56px; min-height: 56px; }
}
</style>
