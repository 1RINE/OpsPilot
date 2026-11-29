import { beforeEach, describe, expect, it, vi } from "vitest";
import { computed } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { useAgentStore } from "./agentStore";
import { api } from "./api";
import type { AgentEvent } from "./agentEvents";

vi.mock("./api", () => ({ api: { get: vi.fn() } }));
const event = (seq_no: number): AgentEvent => ({
  seq_no,
  event_type: "ASSISTANT_TEXT",
  tool_call_id: null,
  created_at: "",
  payload_json: JSON.stringify({ text: "event " + seq_no }),
});
beforeEach(() => {
  setActivePinia(createPinia());
  vi.clearAllMocks();
});

describe("Agent state recovery", () => {
  it("recovers gaps through paged pulls without duplicating buffered events", async () => {
    const store = useAgentStore();
    store.select("task");
    store.receive({ lastSeq: 4, events: [event(4)] });
    vi.mocked(api.get).mockImplementation(async (url, options) => {
      if (url === "/tasks/task")
        return { data: { data: { task: { last_seq_no: 4 } } } };
      const after = (options?.params as { afterSeq: number } | undefined)
        ?.afterSeq;
      return {
        data: {
          data:
            after === 0 ? [event(1), event(3)] : [event(2), event(3), event(4)],
        },
      };
    });
    await store.sync();
    expect(store.ordered.events.map((item) => item.seq_no)).toEqual([
      1, 2, 3, 4,
    ]);
    expect(store.ordered.pendingMap.size).toBe(0);
  });

  it("finds an omitted final event through online reconciliation alone", async () => {
    const store = useAgentStore();
    store.select("task");
    store.receive({ lastSeq: 1, events: [event(1)] });
    const visible = computed(() =>
      store.ordered.events.filter(
        (item) => item.event_type === "ASSISTANT_TEXT",
      ),
    );
    expect(visible.value).toHaveLength(1);
    vi.mocked(api.get).mockImplementation(async (url) => ({
      data: {
        data:
          url === "/tasks/task"
            ? { task: { last_seq_no: 2, status: "COMPLETED" } }
            : [event(2)],
      },
    }));
    await store.sync();
    expect(store.ordered.confirmedSeq).toBe(2);
    expect(visible.value).toHaveLength(2);
    expect(store.detail.task.status).toBe("COMPLETED");
  });

  it("does not apply a previous task response after switching tasks", async () => {
    const store = useAgentStore();
    let finish!: (value: any) => void;
    vi.mocked(api.get).mockReturnValue(
      new Promise((resolve) => {
        finish = resolve;
      }),
    );
    store.select("old");
    const old = store.sync();
    store.select("new");
    finish({ data: { data: { task: { last_seq_no: 10 } } } });
    await old;
    expect(store.taskId).toBe("new");
    expect(store.detail).toBeUndefined();
    expect(store.ordered.confirmedSeq).toBe(0);
  });

  it("accumulates stream deltas and clears cleanly when committed events arrive", () => {
    const store = useAgentStore();
    store.select("task");

    store.receive({
      type: "stream_delta",
      callId: "call-1",
      kind: "thinking",
      delta: "分析中",
    });
    store.receive({
      type: "stream_delta",
      callId: "call-1",
      kind: "text",
      delta: "你好，",
      tool: "ask_user",
    });
    store.receive({
      type: "stream_delta",
      callId: "call-1",
      kind: "text",
      delta: "请问有什么需要？",
      tool: "ask_user",
    });

    expect(store.streaming).toEqual({
      callId: "call-1",
      thinking: "分析中",
      text: "你好，请问有什么需要？",
      tool: "ask_user",
    });

    store.receive({
      lastSeq: 1,
      events: [
        {
          seq_no: 1,
          event_type: "ASSISTANT_THINKING",
          tool_call_id: null,
          payload_json: JSON.stringify({ text: "分析中", llmCallId: "call-1" }),
          created_at: "",
        },
      ],
    });

    expect(store.streaming).toBeNull();
    expect(store.ordered.events).toHaveLength(1);
  });
});
