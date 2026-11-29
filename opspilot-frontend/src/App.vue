<script setup lang="ts">
import {
  Activity,
  Sparkles,
  X,
  Boxes,
  ChevronRight,
  CircleUserRound,
  Eye,
  EyeOff,
  HardDrive,
  PanelLeft,
  PanelLeftClose,
  PanelRight,
  Plus,
  RefreshCw,
  Server,
  Settings,
  ShieldCheck,
  SquareTerminal,
  Terminal as TerminalIcon,
  Trash2,
} from "lucide-vue-next";
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import {
  authExpiredEvent,
  checkHost,
  closeSession,
  collectHost,
  deleteHost,
  describe,
  getAuth,
  getProfile,
  login,
  openSession,
  setAuth,
  type Host,
  type Snapshot,
  type Session,
  type UserProfile,
} from "./api";
import AccountSettingsDialog from "./AccountSettingsDialog.vue";
import HostDialog from "./HostDialog.vue";
import LoginLanding from "./LoginLanding.vue";
import AgentPane from "./AgentPane.vue";
import { useAgentStore } from "./agentStore";
import { defineAsyncComponent } from "vue";
const RemoteEditor = defineAsyncComponent(() => import("./RemoteEditor.vue"));
const fileMode = ref(false);
const splitMode = ref(false);
function readBool(key: string, fallback: boolean): boolean {
  try {
    const raw = localStorage.getItem(key);
    return raw === null ? fallback : raw === "true";
  } catch {
    return fallback;
  }
}
function readNumber(key: string, fallback: number, min: number, max: number): number {
  try {
    const value = Number(localStorage.getItem(key));
    return Number.isFinite(value) && value >= min && value <= max ? value : fallback;
  } catch {
    return fallback;
  }
}
function saveSetting(key: string, value: string) {
  try {
    localStorage.setItem(key, value);
  } catch {
    // Ignore storage write failures in restricted contexts.
  }
}
const showHosts = ref(readBool("opspilot.layout.showHosts", true));
const showInspector = ref(
  readBool(
    "opspilot.layout.showInspector",
    !window.matchMedia("(max-width: 870px)").matches,
  ),
);
const leftWidth = ref(readNumber("opspilot.layout.leftWidth", 248, 180, 420));
const rightWidth = ref(readNumber("opspilot.layout.rightWidth", 410, 320, 680));
const terminalRatio = ref(readNumber("opspilot.layout.terminalRatio", 52, 20, 80));
const dragging = ref<"left" | "right" | "split" | null>(null);
const workbenchEl = ref<HTMLElement>();
const workspaceContentEl = ref<HTMLElement>();
const inspectorView = ref<"agent" | "host">("agent");
const inspectorToggle = ref<HTMLButtonElement>();
function toggleHosts() {
  showHosts.value = !showHosts.value;
  saveSetting("opspilot.layout.showHosts", String(showHosts.value));
}
function toggleInspector() {
  showInspector.value = !showInspector.value;
  saveSetting("opspilot.layout.showInspector", String(showInspector.value));
}
function closeInspector() {
  showInspector.value = false;
  saveSetting("opspilot.layout.showInspector", "false");
  inspectorToggle.value?.focus();
}
function resetWidth(side: "left" | "right") {
  if (side === "left") {
    leftWidth.value = 248;
    saveSetting("opspilot.layout.leftWidth", "248");
  } else {
    rightWidth.value = 410;
    saveSetting("opspilot.layout.rightWidth", "410");
  }
}
function resetSplitRatio() {
  terminalRatio.value = 52;
  saveSetting("opspilot.layout.terminalRatio", "52");
}
let stopActiveResize: (() => void) | undefined;
function startSplitResize(event: PointerEvent) {
  event.preventDefault();
  stopActiveResize?.();
  const container = workspaceContentEl.value;
  if (!container) return;
  dragging.value = "split";
  document.body.classList.add("is-resizing-row");

  const onMove = (move: PointerEvent) => {
    const rect = container.getBoundingClientRect();
    if (rect.height <= 0) return;
    const minPercent = Math.min(45, (140 / rect.height) * 100);
    const maxPercent = Math.max(55, 100 - minPercent);
    const raw = ((move.clientY - rect.top) / rect.height) * 100;
    terminalRatio.value = Math.round(Math.max(minPercent, Math.min(maxPercent, raw)));
  };
  const onStop = () => {
    window.removeEventListener("pointermove", onMove);
    window.removeEventListener("pointerup", onStop);
    window.removeEventListener("pointercancel", onStop);
    document.body.classList.remove("is-resizing-row");
    dragging.value = null;
    stopActiveResize = undefined;
    saveSetting("opspilot.layout.terminalRatio", String(terminalRatio.value));
  };
  stopActiveResize = onStop;
  window.addEventListener("pointermove", onMove);
  window.addEventListener("pointerup", onStop);
  window.addEventListener("pointercancel", onStop);
}
function startResize(side: "left" | "right", event: PointerEvent) {
  event.preventDefault();
  stopActiveResize?.();
  const startX = event.clientX;
  const startWidth = side === "left" ? leftWidth.value : rightWidth.value;
  dragging.value = side;
  document.body.classList.add("is-resizing");

  const onMove = (move: PointerEvent) => {
    const totalWidth = workbenchEl.value?.clientWidth ?? window.innerWidth;
    if (side === "left") {
      const otherWidth =
        page.value === "workspace" && showInspector.value ? rightWidth.value : 0;
      const max = Math.min(420, Math.max(180, totalWidth - otherWidth - 260));
      leftWidth.value = Math.round(
        Math.max(180, Math.min(max, startWidth + (move.clientX - startX))),
      );
    } else {
      const otherWidth = showHosts.value ? leftWidth.value : 0;
      const max = Math.min(680, Math.max(320, totalWidth - otherWidth - 260));
      rightWidth.value = Math.round(
        Math.max(320, Math.min(max, startWidth - (move.clientX - startX))),
      );
    }
  };
  const onStop = () => {
    window.removeEventListener("pointermove", onMove);
    window.removeEventListener("pointerup", onStop);
    window.removeEventListener("pointercancel", onStop);
    document.body.classList.remove("is-resizing");
    dragging.value = null;
    stopActiveResize = undefined;
    saveSetting(
      side === "left" ? "opspilot.layout.leftWidth" : "opspilot.layout.rightWidth",
      String(side === "left" ? leftWidth.value : rightWidth.value),
    );
  };
  stopActiveResize = onStop;
  window.addEventListener("pointermove", onMove);
  window.addEventListener("pointerup", onStop);
  window.addEventListener("pointercancel", onStop);
}
function onLayoutKeydown(event: KeyboardEvent) {
  if (!auth.value) return;
  if (event.target instanceof HTMLElement && event.target.closest(".xterm")) return;
  if (!(event.metaKey || event.ctrlKey) || event.altKey) return;
  if (event.key.toLowerCase() !== "b") return;
  event.preventDefault();
  if (event.shiftKey) {
    if (page.value === "workspace") toggleInspector();
  } else {
    toggleHosts();
  }
}
const requestedFile = ref("");
import TerminalPane from "./TerminalPane.vue";
import { useWorkbench } from "./workbench";

const workbench = useWorkbench();
const auth = ref(getAuth());
const username = ref("");
const password = ref("");
const showPassword = ref(false);
const busy = ref("");
const issue = ref("");
const info = ref("");
const page = ref<"workspace" | "hosts">("workspace");
const dialog = ref<{ host?: Host }>();
const accountDialog = ref<"profile" | "llm" | null>(null);
const profile = ref<UserProfile | null>(null);
const settingsVersion = ref(0);
const host = computed(() => workbench.selectedHost);
const activeHostIds = computed(
  () => new Set(workbench.activeSessions.map((session) => session.hostId)),
);

function selectSession(session: Session) {
  workbench.selectSession(session);
  if (!splitMode.value) fileMode.value = false;
}

function openRemoteFile(path: string, hostId: number) {
  const target = workbench.hosts.find((item) => item.id === hostId);
  if (!target) {
    issue.value = "找不到任务对应的主机";
    return;
  }
  workbench.selectHost(target);
  requestedFile.value = path;
  fileMode.value = true;
}

function signOut() {
  password.value = "";
  showPassword.value = false;
  setAuth(null);
  auth.value = null;
  profile.value = null;
  accountDialog.value = null;
  issue.value = "";
  info.value = "";
  dialog.value = undefined;
  workbench.reset();
  useAgentStore().select("");
}

async function loadProfile() {
  if (!auth.value) return;
  try {
    profile.value = await getProfile();
  } catch {
    // Non-blocking: username from token remains available in topbar.
  }
}

async function action(id: string, run: () => Promise<void>) {
  if (busy.value) return;
  busy.value = id;
  issue.value = "";
  info.value = "";
  try {
    await run();
  } catch (error) {
    issue.value = describe(error);
  } finally {
    busy.value = "";
  }
}

async function signIn() {
  await action("login", async () => {
    const token = await login(username.value.trim(), password.value);
    password.value = "";
    showPassword.value = false;
    setAuth(token);
    auth.value = token;
    page.value = "workspace";
    await Promise.all([workbench.refresh(), loadProfile()]);
  });
}

function openTerminal(hostId: number) {
  return action("open", async () => {
    const session = await openSession(hostId);
    if (!auth.value) return;
    workbench.addSession(session);
    if (!splitMode.value) fileMode.value = false;
    page.value = "workspace";
    await workbench.refresh();
  });
}

function endTerminal(id: string) {
  if (!window.confirm("关闭此 SSH 会话？终端中的前台进程可能会中断。")) return;
  return action("close", async () => {
    await closeSession(id);
    workbench.endSession(id, "CLOSED");
    await workbench.refresh();
  });
}

function refresh() {
  return action("refresh", () => workbench.refresh());
}

function testConnection(id: number) {
  return action("check", async () => {
    await checkHost(id);
    info.value = "SSH 连接验证通过";
    await workbench.refresh();
  });
}

function sample(id: number) {
  return action("sample", async () => {
    await collectHost(id);
    await workbench.refresh();
  });
}

function removeHost(item: Host) {
  if (!window.confirm("删除主机 " + item.name + "？")) return;
  return action("delete", async () => {
    await deleteHost(item.id);
    await workbench.refresh();
  });
}

async function saved(item: Host) {
  dialog.value = undefined;
  await action("refresh", async () => {
    await workbench.refresh();
    if (workbench.linkedAgentHostIds.has(item.id) && item.agentHostId == null) {
      workbench.selectHost(workbench.parentHostFor(item.id) ?? item);
    } else {
      workbench.selectHost(item);
    }
  });
}

function editAgent(item: Host) {
  const agent = workbench.agentHostFor(item);
  if (agent) dialog.value = { host: agent };
}

function testAgent(item: Host) {
  const agent = workbench.agentHostFor(item);
  if (agent) return testConnection(agent.id);
}

function memory(snapshot: Snapshot) {
  return snapshot.memoryTotalMiB > 0
    ? Math.round(
        (1 - snapshot.memoryAvailableMiB / snapshot.memoryTotalMiB) * 100,
      )
    : 0;
}

function localTime(value: string) {
  return new Date(value).toLocaleString("zh-CN", { hour12: false });
}

function storageChanged(event: StorageEvent) {
  if (event.key === "opspilot.auth" && !getAuth()) signOut();
}

onMounted(() => {
  window.addEventListener(authExpiredEvent, signOut);
  window.addEventListener("storage", storageChanged);
  window.addEventListener("keydown", onLayoutKeydown);
  if (auth.value) {
    void refresh();
    void loadProfile();
  }
});

onBeforeUnmount(() => {
  stopActiveResize?.();
  window.removeEventListener(authExpiredEvent, signOut);
  window.removeEventListener("storage", storageChanged);
  window.removeEventListener("keydown", onLayoutKeydown);
});
</script>

<template>
  <LoginLanding v-if="!auth">
    <form id="login" class="login-card" aria-labelledby="login-form-title" :aria-busy="!!busy" @submit.prevent="signIn">
      <div class="login-card-header">
        <span class="login-form-eyebrow">WELCOME BACK</span>
        <h3 id="login-form-title">登录工作台</h3>
        <p class="login-form-description">连接你的基础设施。</p>
      </div>
      <label
        >账号
        <input
          id="login-username"
          name="username"
          v-model="username"
          placeholder="请输入账号"
          autocomplete="username"
          autocapitalize="none"
          :spellcheck="false"
          :disabled="!!busy"
          required
          maxlength="64"
      /></label>
      <div class="login-password-field">
        <label for="login-password">密码</label>
        <div class="login-password-control">
        <input
          id="login-password"
          name="password"
          :disabled="!!busy"
          v-model="password"
          placeholder="请输入密码"
          :type="showPassword ? 'text' : 'password'"
          autocomplete="current-password"
          required
          maxlength="72"
        />
        <button
          type="button"
          class="login-password-toggle"
          :aria-label="showPassword ? '隐藏密码' : '显示密码'"
          :aria-pressed="showPassword"
          aria-controls="login-password"
          @click="showPassword = !showPassword"
        >
          <EyeOff v-if="showPassword" :size="15" />
          <Eye v-else :size="15" />
          {{ showPassword ? "隐藏" : "显示" }}
        </button>
        </div>
      </div>
      <p v-if="issue" class="alert" role="alert">{{ issue }}</p>
      <button class="primary login-submit" :disabled="!!busy">
        {{ busy ? "登录中…" : "登录" }}
      </button>
      <p class="login-form-footnote"><ShieldCheck :size="14" /> 使用管理员分配的账号登录</p>
    </form>
  </LoginLanding>

  <div v-else class="app-shell">
    <header class="topbar">
      <div class="brand">
        <span class="brand-mark"><TerminalIcon :size="18" /></span> OpsPilot
      </div>
      <nav aria-label="主导航">
        <button
          :class="{ current: page === 'workspace' }"
          @click="page = 'workspace'"
        >
          工作台
        </button>
        <button :class="{ current: page === 'hosts' }" @click="page = 'hosts'">
          主机管理
        </button>
      </nav>
      <div class="grow"></div>
      <div class="panel-toggle-group" role="group" aria-label="面板开关">
        <button
          type="button"
          class="plain panel-toggle workspace-toolbar-toggle"
          aria-label="切换主机栏"
          title="切换主机栏（⌘ / Ctrl + B）"
          :aria-pressed="showHosts"
          @click="toggleHosts"
        >
          <PanelLeft :size="15" /><span>主机栏</span>
        </button>
        <button
          v-if="page === 'workspace'"
          type="button"
          class="plain panel-toggle workspace-toolbar-toggle"
          ref="inspectorToggle"
          aria-label="切换 Agent 栏"
          title="切换 Agent 栏（⌘ / Ctrl + Shift + B）"
          aria-controls="workspace-inspector"
          :aria-expanded="showInspector"
          :aria-pressed="showInspector"
          @click="toggleInspector"
        >
          <PanelRight :size="15" /><span>Agent 栏</span>
        </button>
      </div>
      <button
        type="button"
        class="plain workspace-toolbar-toggle"
        aria-label="设置"
        title="模型与系统设置"
        @click="accountDialog = 'llm'"
      >
        <Settings :size="15" /><span>设置</span>
      </button>
      <button
        type="button"
        class="plain account account-trigger"
        aria-label="个人主页"
        title="个人主页"
        @click="accountDialog = 'profile'"
      >
        <img
          v-if="profile?.avatarData"
          :src="profile.avatarData"
          alt=""
          class="account-avatar"
        />
        <CircleUserRound v-else :size="17" />
        <span class="account-name ellipsis">{{
          profile?.displayName || auth.username
        }}</span>
      </button>
    </header>

    <div
      v-if="issue || info"
      :class="issue ? 'alert' : 'success'"
      class="global-notice"
      role="status"
    >
      {{ issue || info }}
    </div>

    <div
      ref="workbenchEl"
      class="workbench"
      :style="{ '--left-width': leftWidth + 'px', '--right-width': rightWidth + 'px' }"
    >
      <aside class="sidebar" v-show="showHosts">
        <div class="panel-title">
          <Server :size="16" />
          <h2>主机</h2>
          <span class="grow"></span>
          <button
            class="icon-button"
            title="添加主机"
            aria-label="添加主机"
            @click="dialog = {}"
          >
            <Plus :size="18" />
          </button>
          <button
            type="button"
            class="icon-button"
            title="收起主机栏（⌘ / Ctrl + B）"
            aria-label="收起主机栏"
            @click="toggleHosts"
          >
            <PanelLeftClose :size="16" />
          </button>
        </div>
        <div class="sidebar-items">
          <p v-if="!workbench.primaryHosts.length" class="muted-copy">
            还没有添加主机
          </p>
          <button
            v-for="item in workbench.primaryHosts"
            :key="item.id"
            class="host-item"
            :class="{ selected: host?.id === item.id }"
            @click="workbench.selectHost(item)"
          >
            <span class="row">
              <span
                class="dot"
                :class="{ online: activeHostIds.has(item.id) }"
              ></span>
              <strong class="ellipsis">{{ item.name }}</strong>
            </span>
            <template v-if="item.snapshot">
              <span class="meter-row"
                ><span>CPU</span
                ><meter
                  min="0"
                  max="100"
                  :value="item.snapshot.cpuPercent"
                ></meter
                >{{ item.snapshot.cpuPercent }}%</span
              >
              <span class="meter-row"
                ><span>内存</span
                ><meter min="0" max="100" :value="memory(item.snapshot)"></meter
                >{{ memory(item.snapshot) }}%</span
              >
            </template>
            <span v-else class="host-address ellipsis"
              >{{ item.hostname }}:{{ item.port }}</span
            >
            <span
              v-if="workbench.agentHostFor(item)"
              class="host-agent-meta ellipsis"
              :title="'Agent 专用账号：' + workbench.agentHostFor(item)?.name + ' (' + workbench.agentHostFor(item)?.username + ')'"
            >
              <Sparkles :size="11" />
              <span class="ellipsis">Agent · {{ workbench.agentHostFor(item)?.username }}</span>
            </span>
          </button>
        </div>

        <div class="panel-title session-heading">
          <SquareTerminal :size="16" />
          <h2>SSH 会话</h2>
          <span class="grow"></span>
          <button
            class="icon-button"
            title="刷新主机和会话"
            aria-label="刷新主机和会话"
            :disabled="!!busy"
            @click="refresh"
          >
            <RefreshCw :size="15" />
          </button>
        </div>
        <div class="sidebar-items">
          <p v-if="!workbench.activeSessions.length" class="muted-copy">
            暂无活动会话
          </p>
          <button
            v-for="session in workbench.activeSessions"
            :key="session.id"
            class="session-item"
            :class="{
              selected:
                workbench.selectedSessionId === session.id &&
                page === 'workspace',
            }"
            @click="
              selectSession(session);
              page = 'workspace';
            "
          >
            <ChevronRight :size="15" /><span class="ellipsis">{{
              session.title
            }}</span>
            <span class="grow"></span><span class="dot online"></span>
          </button>
        </div>
      </aside>
      <div
        v-show="showHosts"
        class="panel-resizer"
        :class="{ active: dragging === 'left' }"
        role="separator"
        aria-orientation="vertical"
        aria-label="调整主机栏宽度"
        title="拖动调整宽度，双击恢复默认"
        @pointerdown="startResize('left', $event)"
        @dblclick="resetWidth('left')"
      ></div>

      <main v-if="page === 'hosts'" class="host-management">
        <div class="page-heading">
          <div>
            <h1>主机管理</h1>
            <p class="small">{{ workbench.primaryHosts.length }} 台主机</p>
          </div>
          <button class="primary" @click="dialog = {}">
            <Plus :size="16" />添加主机
          </button>
        </div>
        <div v-if="workbench.primaryHosts.length" class="host-table">
          <table>
            <thead>
              <tr>
                <th>主机</th>
                <th>地址</th>
                <th>SSH 用户</th>
                <th>Agent 账号</th>
                <th>上次连接</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in workbench.primaryHosts" :key="item.id">
                <td>
                  <strong>{{ item.name }}</strong>
                </td>
                <td class="mono">{{ item.hostname }}:{{ item.port }}</td>
                <td>{{ item.username }}</td>
                <td>
                  <div v-if="workbench.agentHostFor(item)" class="agent-cell">
                    <span class="agent-pill">
                      <Sparkles :size="12" />
                      <span>{{ workbench.agentHostFor(item)?.username }}</span>
                      <small>{{ workbench.agentHostFor(item)?.name }}</small>
                    </span>
                    <button
                      type="button"
                      class="plain compact-link"
                      :disabled="!!busy"
                      @click="testAgent(item)"
                    >
                      测试
                    </button>
                    <button
                      type="button"
                      class="plain compact-link"
                      :disabled="!!busy"
                      @click="editAgent(item)"
                    >
                      编辑
                    </button>
                  </div>
                  <span v-else class="small">未配置</span>
                </td>
                <td>
                  {{ item.lastSeenAt ? localTime(item.lastSeenAt) : "—" }}
                </td>
                <td>
                  <div class="row action-list">
                    <button :disabled="!!busy" @click="testConnection(item.id)">
                      测试连接
                    </button>
                    <button :disabled="!!busy" @click="dialog = { host: item }">
                      编辑
                    </button>
                    <button
                      class="icon-button danger"
                      :disabled="!!busy || activeHostIds.has(item.id)"
                      :aria-label="'删除 ' + item.name"
                      title="删除主机"
                      @click="removeHost(item)"
                    >
                      <Trash2 :size="15" />
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty-table">
          添加一台主机后即可测试连接和启动 SSH 终端。
        </div>
      </main>

      <main v-show="page === 'workspace'" class="workspace">
        <div class="workspace-bar">
          <div class="terminal-tabs" aria-label="终端标签页">
            <button
              v-for="session in workbench.activeSessions"
              :key="session.id"
              :class="{ current: workbench.selectedSessionId === session.id }"
              @click="selectSession(session)"
            >
              <SquareTerminal :size="15" /><span>{{ session.title }}</span>
            </button>
            <span v-if="!workbench.activeSessions.length" class="static-tab"
              ><SquareTerminal :size="16" /> 终端</span
            >
          </div>
          <span class="grow"></span>
          <button
            class="plain"
            :disabled="!host"
            @click="
              splitMode = false;
              fileMode = !fileMode;
            "
          >
            {{ fileMode ? "终端" : "SFTP" }}
          </button>
          <button
            class="plain"
            :disabled="!host"
            :aria-pressed="splitMode"
            @click="
              splitMode = !splitMode;
              if (splitMode) fileMode = true;
            "
          >
            上下分屏
          </button>
          <button
            class="plain new-session"
            :disabled="!host || !!busy"
            @click="host && openTerminal(host.id)"
          >
            <Plus :size="16" />{{ busy === "open" ? "连接中…" : "新建会话" }}
          </button>
        </div>

        <section
          ref="workspaceContentEl"
          class="workspace-content"
          :class="{ split: splitMode }"
          :style="splitMode ? { '--terminal-ratio': terminalRatio + '%' } : undefined"
        >
          <section class="terminal-area" v-show="!fileMode || splitMode">
            <TerminalPane
              v-for="session in workbench.mountedSessions"
              v-show="
                (!fileMode || splitMode) &&
                workbench.selectedSessionId === session.id
              "
              :key="session.id"
              :session="session"
              :visible="
                (!fileMode || splitMode) &&
                page === 'workspace' &&
                workbench.selectedSessionId === session.id
              "
              @ended="(status) => workbench.endSession(session.id, status)"
              @close="endTerminal(session.id)"
            />

            <div
              v-if="(!fileMode || splitMode) && !workbench.selectedSessionId"
              class="terminal-empty"
            >
              <div class="empty-icon"><TerminalIcon :size="32" /></div>
              <h1>{{ host ? host.name : "开始使用 SSH 工作台" }}</h1>
              <p>
                {{
                  host
                    ? host.username + "@" + host.hostname + ":" + host.port
                    : "添加主机后，在这里启动人工终端。"
                }}
              </p>
              <button
                v-if="host"
                class="primary"
                :disabled="!!busy"
                @click="openTerminal(host.id)"
              >
                <SquareTerminal :size="17" />{{
                  busy === "open" ? "连接中…" : "打开 SSH 终端"
                }}
              </button>
              <button v-else class="primary" @click="dialog = {}">
                <Plus :size="17" />添加主机
              </button>
            </div>
          </section>
          <div
            v-if="splitMode && host"
            class="panel-resizer-h"
            :class="{ active: dragging === 'split' }"
            role="separator"
            aria-orientation="horizontal"
            aria-label="调整终端与 SFTP 高度比例"
            title="上下拖动调整高度，双击恢复均分"
            @pointerdown="startSplitResize($event)"
            @dblclick="resetSplitRatio"
          ></div>
          <section v-if="fileMode && host" class="editor-area">
            <RemoteEditor
              v-if="fileMode && host"
              :host-id="host.id"
              :requested-path="requestedFile"
              :closable="splitMode || fileMode"
              @close="
                splitMode = false;
                fileMode = false;
              "
            />
          </section>
        </section>
      </main>
      <div
        v-if="page === 'workspace'"
        v-show="showInspector"
        class="panel-resizer"
        :class="{ active: dragging === 'right' }"
        role="separator"
        aria-orientation="vertical"
        aria-label="调整 Agent 栏宽度"
        title="拖动调整宽度，双击恢复默认"
        @pointerdown="startResize('right', $event)"
        @dblclick="resetWidth('right')"
      ></div>

      <aside
        v-if="page === 'workspace'"
        v-show="showInspector"
        id="workspace-inspector"
        class="inspector"
        aria-label="工作台侧栏"
      >
        <div class="inspector-nav">
          <div class="inspector-switch" role="group" aria-label="侧栏视图">
            <button type="button" :aria-pressed="inspectorView === 'agent'" @click="inspectorView = 'agent'">
              <Sparkles :size="15" /> Agent
            </button>
            <button type="button" :aria-pressed="inspectorView === 'host'" @click="inspectorView = 'host'">
              <Activity :size="15" /> 主机状态
            </button>
          </div>
          <button type="button" class="icon-button" aria-label="关闭侧栏" title="关闭侧栏" @click="closeInspector">
            <X :size="17" />
          </button>
        </div>
        <AgentPane
          v-show="inspectorView === 'agent'"
          :host-id="host?.id"
          :host-name="host?.name"
          :settings-version="settingsVersion"
          @open-file="openRemoteFile"
        />
        <section v-show="inspectorView === 'host'" class="inspector-host-view" aria-label="主机状态">
          <div v-if="host" class="inspector-body">
            <div class="inspector-host">
              <span class="server-mark"><Server :size="19" /></span>
              <div>
                <h3>{{ host.name }}</h3>
                <p class="small mono">{{ host.hostname }}:{{ host.port }}</p>
              </div>
            </div>
            <dl class="host-details">
              <div>
                <dt>SSH 用户</dt>
                <dd>{{ host.username }}</dd>
              </div>
              <div>
                <dt>认证方式</dt>
                <dd>
                  {{ host.authType === "PRIVATE_KEY" ? "SSH 私钥" : "密码" }}
                </dd>
              </div>
              <div v-if="host.lastSeenAt">
                <dt>上次连接</dt>
                <dd>{{ localTime(host.lastSeenAt) }}</dd>
              </div>
              <div>
                <dt>Agent 账号</dt>
                <dd class="agent-detail-value">
                  <template v-if="workbench.agentHostFor(host)">
                    <span>{{ workbench.agentHostFor(host)?.username }}</span>
                    <button
                      type="button"
                      class="plain compact-link"
                      :disabled="!!busy"
                      @click="editAgent(host)"
                    >
                      编辑
                    </button>
                  </template>
                  <span v-else class="small">未配置</span>
                </dd>
              </div>
            </dl>
            <div class="row sample-heading">
              <h3>系统指标</h3>
              <span class="grow"></span>
              <button class="plain" :disabled="!!busy" @click="sample(host.id)">
                <RefreshCw :size="14" />
                {{ busy === "sample" ? "采集中…" : "采集指标" }}
              </button>
            </div>
            <template v-if="host.snapshot">
              <div class="metric">
                <Activity :size="16" /><span>CPU</span
                ><strong>{{ host.snapshot.cpuPercent }}%</strong>
                <meter
                  min="0"
                  max="100"
                  :value="host.snapshot.cpuPercent"
                ></meter>
              </div>
              <div class="metric">
                <Boxes :size="16" /><span>内存</span
                ><strong>{{ memory(host.snapshot) }}%</strong>
                <meter min="0" max="100" :value="memory(host.snapshot)"></meter>
              </div>
              <div class="metric">
                <HardDrive :size="16" /><span>根分区</span
                ><strong>{{ host.snapshot.diskPercent }}%</strong>
                <meter
                  min="0"
                  max="100"
                  :value="host.snapshot.diskPercent"
                ></meter>
              </div>
              <p class="small os-line">{{ host.snapshot.os }}</p>
              <p class="small">
                采样时间 {{ localTime(host.snapshot.sampledAt) }}
              </p>
            </template>
            <p v-else class="muted-copy">尚未采集指标</p>
          </div>
          <p v-else class="muted-copy inspector-hint">
            选择主机以查看连接和系统指标。
          </p>
        </section>
      </aside>
    </div>

    <footer class="statusbar">
      <span
        ><span class="dot online"></span
        >{{ workbench.activeSessions.length }} 个活动会话</span
      >
      <span v-if="host" class="ellipsis mono"
        >{{ host.username }}@{{ host.hostname }}</span
      >
    </footer>
    <HostDialog
      v-if="dialog"
      :host="dialog.host"
      @cancel="dialog = undefined"
      @saved="saved"
    />
    <AccountSettingsDialog
      v-if="accountDialog"
      :initial-tab="accountDialog"
      :profile="profile"
      :username="auth.username"
      @close="accountDialog = null"
      @sign-out="signOut"
      @profile-updated="(next) => (profile = next)"
      @llm-updated="settingsVersion++"
    />
  </div>
</template>
