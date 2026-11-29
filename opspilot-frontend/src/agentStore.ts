import { defineStore } from "pinia";
import { ref, shallowRef } from "vue";
import { api } from "./api";
import { OrderedEvents, type AgentEvent } from "./agentEvents";

export const useAgentStore = defineStore("agent", () => {
  const taskId = ref("");
  const detail = shallowRef<any>();
  const ordered = ref(new OrderedEvents());
  let revision = 0;
  let loading: Promise<void> | undefined;
  let targetSeq = 0;

  function select(id: string) {
    revision++;
    taskId.value = id;
    detail.value = undefined;
    ordered.value = new OrderedEvents();
    targetSeq = 0;
    loading = undefined;
  }

  function receive(frame: {
    type?: string;
    lastSeq?: number;
    events?: AgentEvent[];
  }) {
    targetSeq = Math.max(targetSeq, frame.lastSeq ?? 0);
    for (const event of frame.events ?? []) ordered.value.accept(event);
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

  return { taskId, detail, ordered, select, receive, sync };
});
