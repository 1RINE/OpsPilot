<script setup lang="ts">
import { FitAddon } from "@xterm/addon-fit";
import { WebLinksAddon } from "@xterm/addon-web-links";
import { Terminal } from "@xterm/xterm";
import { Radio, RotateCw, SquareTerminal, X } from "lucide-vue-next";
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import axios from "axios";
import { describe, getTicket, type Session } from "./api";
import "@xterm/xterm/css/xterm.css";

const props = defineProps<{ session: Session; visible: boolean }>();
const emit = defineEmits<{
  ended: [status: "CLOSED" | "DISCONNECTED"];
  close: [];
}>();

const viewport = ref<HTMLElement>();
const state = ref<"connecting" | "connected" | "disconnected">("connecting");
const controlling = ref(false);
const notice = ref("");
let socket: WebSocket | undefined;
let terminal: Terminal;
let fit: FitAddon;
let observer: ResizeObserver;
let stopped = false;
let version = 0;
let offset = 0;
let retries = 0;
let timer: number | undefined;
let fitting: number | undefined;

const statusText = {
  connecting: "连接中",
  connected: "已连接",
  disconnected: "连接断开",
};

function send(message: object) {
  if (socket?.readyState === WebSocket.OPEN)
    socket.send(JSON.stringify(message));
}

function sendSize() {
  if (controlling.value) {
    send({ type: "resize", cols: terminal.cols, rows: terminal.rows });
  }
}

function adjustSize() {
  window.clearTimeout(fitting);
  fitting = window.setTimeout(() => {
    if (!props.visible || !viewport.value?.clientWidth) return;
    fit.fit();
  }, 100);
}

function reconnectLater() {
  state.value = "disconnected";
  controlling.value = false;
  window.clearTimeout(timer);
  timer = window.setTimeout(connect, Math.min(1000 * 2 ** retries++, 15000));
}

async function connect() {
  if (stopped) return;
  window.clearTimeout(timer);
  const attempt = ++version;
  socket?.close();
  socket = undefined;
  state.value = "connecting";
  controlling.value = false;
  try {
    const { ticket } = await getTicket(props.session.id);
    if (stopped || version !== attempt) return;
    const url = new URL("/ws/terminal", window.location.href);
    url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
    url.searchParams.set("session", props.session.id);
    url.searchParams.set("offset", String(offset));
    const next = new WebSocket(url, ["opspilot.terminal", "ticket." + ticket]);
    socket = next;
    next.onopen = () => {
      if (version !== attempt) return;
      retries = 0;
      state.value = "connected";
    };
    next.onmessage = ({ data }) => {
      if (stopped || version !== attempt) return;
      const message = JSON.parse(data);
      switch (message.type) {
        case "truncated":
          terminal.reset();
          offset = message.offset;
          notice.value = "较早的输出已超出回放缓存";
          break;
        case "output": {
          if (message.offset !== offset) {
            next.close();
            return;
          }
          const bytes = Uint8Array.from(atob(message.data), (character) =>
            character.charCodeAt(0),
          );
          terminal.write(bytes);
          offset += bytes.length;
          break;
        }
        case "control":
          controlling.value = message.controlling;
          if (props.visible) {
            adjustSize();
            sendSize();
          }
          break;
        case "notice":
          notice.value = message.message;
          break;
        case "ended":
          stopped = true;
          emit(
            "ended",
            message.status === "CLOSED" ? "CLOSED" : "DISCONNECTED",
          );
          break;
      }
    };
    next.onclose = () => {
      if (!stopped && version === attempt) reconnectLater();
    };
  } catch (error) {
    if (stopped || version !== attempt) return;
    if (axios.isAxiosError(error) && error.response?.status === 404) {
      emit("ended", "DISCONNECTED");
      return;
    }
    notice.value = describe(error);
    reconnectLater();
  }
}

onMounted(async () => {
  terminal = new Terminal({
    cursorBlink: true,
    fontFamily: '"SF Mono", Menlo, Consolas, monospace',
    fontSize: 14,
    lineHeight: 1.25,
    scrollback: 5000,
    theme: {
      background: "#0b1018",
      foreground: "#dee7f2",
      cursor: "#5fcbf3",
      selectionBackground: "#20435c",
      green: "#73dba2",
      brightGreen: "#a7efbf",
      blue: "#70b7eb",
    },
  });
  fit = new FitAddon();
  terminal.loadAddon(fit);
  terminal.loadAddon(new WebLinksAddon());
  terminal.open(viewport.value!);
  terminal.onResize(sendSize);
  terminal.onData((data) => {
    if (controlling.value) {
      // Bound each message while keeping Unicode code points intact.
      const characters = Array.from(data);
      for (let index = 0; index < characters.length; index += 2048) {
        send({
          type: "input",
          data: characters.slice(index, index + 2048).join(""),
        });
      }
    }
  });
  observer = new ResizeObserver(adjustSize);
  observer.observe(viewport.value!);
  await nextTick();
  adjustSize();
  window.addEventListener("online", connect);
  void connect();
});

watch(
  () => props.visible,
  async (visible) => {
    if (!visible) return;
    await nextTick();
    adjustSize();
    if (controlling.value) terminal.focus();
  },
);

onBeforeUnmount(() => {
  stopped = true;
  window.clearTimeout(timer);
  window.clearTimeout(fitting);
  window.removeEventListener("online", connect);
  socket?.close();
  observer?.disconnect();
  terminal?.dispose();
});
</script>

<template>
  <section class="terminal-pane">
    <div class="panel-title terminal-title">
      <SquareTerminal :size="16" />
      <strong>人工终端</strong>
      <span class="badge" :class="state === 'connected' ? 'good' : 'muted'">
        <span class="dot"></span>{{ statusText[state] }}
      </span>
      <span v-if="state === 'connected'" class="small">{{
        controlling ? "控制端" : "观察端"
      }}</span>
      <span class="grow"></span>
      <button
        v-if="state === 'connected' && !controlling"
        class="plain"
        @click="send({ type: 'takeControl' })"
      >
        <Radio :size="14" />接管输入
      </button>
      <button v-if="state === 'disconnected'" class="plain" @click="connect">
        <RotateCw :size="14" />重连
      </button>
      <button
        class="icon-button"
        aria-label="关闭 SSH 会话"
        title="关闭 SSH 会话"
        @click="emit('close')"
      >
        <X :size="17" />
      </button>
    </div>
    <div v-if="notice" class="terminal-notice" role="status">{{ notice }}</div>
    <div class="terminal-body">
      <div ref="viewport" class="terminal-viewport"></div>
    </div>
  </section>
</template>
