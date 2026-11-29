import { describe, expect, it } from "vitest";
import { OrderedEvents, type AgentEvent } from "./agentEvents";

const event = (seq_no: number): AgentEvent => ({
  seq_no,
  event_type: "ASSISTANT_TEXT",
  tool_call_id: null,
  payload_json: JSON.stringify({ text: "event " + seq_no }),
  created_at: "",
});

describe("Agent event ordering", () => {
  it("buffers gaps and ignores duplicate or old frames", () => {
    const ordered = new OrderedEvents();
    ordered.accept(event(3));
    ordered.accept(event(3));
    ordered.accept(event(1));
    expect(ordered.confirmedSeq).toBe(1);
    expect(ordered.pendingMap.size).toBe(1);
    ordered.accept(event(2));
    ordered.accept(event(1));
    expect(ordered.confirmedSeq).toBe(3);
    expect(ordered.events.map((item) => item.seq_no)).toEqual([1, 2, 3]);
    expect(ordered.pendingMap.size).toBe(0);
  });

  it("does not confirm malformed payloads", () => {
    const ordered = new OrderedEvents();
    expect(() => ordered.accept({ ...event(1), payload_json: "{" })).toThrow();
    expect(ordered.confirmedSeq).toBe(0);
    ordered.accept(event(1));
    expect(ordered.confirmedSeq).toBe(1);
  });
});
