import { defineStore } from "pinia";
import { ref, shallowRef } from "vue";
import { api } from "./api";
import { OrderedEvents, type AgentEvent } from "./agentEvents";

export interface StreamState {
  callId: string;
  thinking: string;
  text: string;
  tool: string;
}

export const useAgentStore = defineStore("agent", () => {
  const taskId = ref("");
  const detail = shallowRef<any>();
  const ordered = ref(new OrderedEvents());
  const streaming = ref<StreamState | null>(null);
  let revision = 0;
  let loading: Promise<void> | undefined;
  let targetSeq = 0;

  function clearStreamIfCommitted() {
    const activeCallId = streaming.value?.callId;
    if (!activeCallId) return;
    if (
      ordered.value.events.some(
        (event) => event.payload?.llmCallId === activeCallId,
      )
    ) {
      streaming.value = null;
    }
  }

  function select(id: string) {
    revision++;
    taskId.value = id;
    detail.value = undefined;
    ordered.value = new OrderedEvents();
    streaming.value = null;
    targetSeq = 0;
    loading = undefined;
  }

  function receive(frame: {
    type?: string;
    lastSeq?: number;
    events?: AgentEvent[];
    callId?: string;
    kind?: string;
    delta?: string;
    tool?: string;
    thinking?: string;
    text?: string;
  }) {
    if (frame.type === "stream_snapshot") {
      if (!frame.callId) return;
      streaming.value = {
        callId: frame.callId,
        thinking: frame.thinking ?? "",
        text: frame.text ?? "",
        tool: frame.tool ?? "",
      };
      return;
    }
    if (frame.type === "stream_delta") {
      if (!frame.callId) return;
      const current =
        streaming.value && streaming.value.callId === frame.callId
          ? streaming.value
          : { callId: frame.callId, thinking: "", text: "", tool: "" };
      if (frame.kind === "thinking" && frame.delta) {
        current.thinking += frame.delta;
      } else if (frame.kind === "text" && frame.delta) {
        current.text += frame.delta;
      }
      if (frame.tool) {
        current.tool = frame.tool;
      }
      streaming.value = { ...current };
      return;
    }
    if (frame.type === "stream_end") {
      if (!frame.callId || streaming.value?.callId === frame.callId) {
        streaming.value = null;
      }
      return;
    }
    targetSeq = Math.max(targetSeq, frame.lastSeq ?? 0);
    for (const event of frame.events ?? []) ordered.value.accept(event);
    clearStreamIfCommitted();
  }

  async function reconcile(version: number, id: string) {
    const snapshot = (await api.get("/tasks/" + id)).data.data;
    if (revision !== version) return;
    detail.value = snapshot;
    targetSeq = Math.max(targetSeq, snapshot.task.last_seq_no);
    while (ordered.value.confirmedSeq < targetSeq) {
      const before = ordered.value.confirmedSeq;
      const events: AgentEvent[] = (
        await api.get("/tasks/" + id + "/events", {
          params: { afterSeq: before, limit: 200 },
        })
      ).data.data;
      if (revision !== version) return;
      for (const event of events) ordered.value.accept(event);
      if (ordered.value.confirmedSeq === before)
        throw new Error("事件序号存在缺口，正在等待重新同步");
    }
    clearStreamIfCommitted();
    if (snapshot.task.status !== "RUNNING" && streaming.value) {
      streaming.value = null;
    }
  }

  function sync(): Promise<void> {
    if (!taskId.value) return Promise.resolve();
    if (loading) return loading;
    const version = revision;
    const promise = reconcile(version, taskId.value).finally(() => {
      if (loading === promise) loading = undefined;
    });
    loading = promise;
    return promise;
  }

  return { taskId, detail, ordered, streaming, select, receive, sync };
});
