export interface AgentEvent {
  seq_no: number;
  event_type: string;
  tool_call_id: string | null;
  payload_json: string;
  created_at: string;
}

export interface DisplayEvent extends AgentEvent {
  payload: Record<string, any>;
}

export class OrderedEvents {
  confirmedSeq = 0;
  events: DisplayEvent[] = [];
  pendingMap = new Map<number, AgentEvent>();

  accept(event: AgentEvent) {
    if (
      !Number.isSafeInteger(event.seq_no) ||
      event.seq_no <= this.confirmedSeq
    )
      return;
    this.pendingMap.set(event.seq_no, event);
    while (this.pendingMap.has(this.confirmedSeq + 1)) {
      const next = this.pendingMap.get(this.confirmedSeq + 1)!;
      // A corrupt frame must not advance the confirmed watermark.
      const payload = JSON.parse(next.payload_json);
      this.pendingMap.delete(next.seq_no);
      this.events.push({ ...next, payload });
      this.confirmedSeq = next.seq_no;
    }
  }
}
