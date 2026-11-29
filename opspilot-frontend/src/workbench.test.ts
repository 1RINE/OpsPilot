import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { useWorkbench } from "./workbench";
import { listHosts, listSessions, type Host } from "./api";

vi.mock("./api", () => ({
  listHosts: vi.fn(),
  listSessions: vi.fn(),
}));

const host = (overrides: Partial<Host> & Pick<Host, "id" | "name" | "username">): Host => ({
  hostname: "127.0.0.1",
  port: 32769,
  verifiedHostKey: "SHA256:test",
  authType: "PRIVATE_KEY",
  lastSeenAt: null,
  snapshot: null,
  agentHostId: null,
  ...overrides,
});

beforeEach(() => {
  setActivePinia(createPinia());
  vi.clearAllMocks();
});

describe("Workbench host grouping", () => {
  it("hides linked agent accounts from primary hosts and prefers parent host on refresh", async () => {
    const agentAccount = host({
      id: 95,
      name: "local-agent-account",
      username: "opsagent",
      agentHostId: null,
    });
    const primaryHost = host({
      id: 9,
      name: "verified-local-ssh",
      username: "opspilot",
      agentHostId: 95,
    });
    const standaloneHost = host({
      id: 12,
      name: "standalone-ssh",
      hostname: "10.0.0.2",
      username: "ops",
      agentHostId: null,
    });

    vi.mocked(listHosts).mockResolvedValue([
      agentAccount,
      primaryHost,
      standaloneHost,
    ]);
    vi.mocked(listSessions).mockResolvedValue([]);

    const store = useWorkbench();
    await store.refresh();

    expect(store.primaryHosts.map((item) => item.id)).toEqual([9, 12]);
    expect(store.agentHostFor(primaryHost)?.id).toBe(95);
    expect(store.agentHostFor(standaloneHost)).toBeUndefined();
    expect(store.parentHostFor(95)?.id).toBe(9);
    expect(store.selectedHost?.id).toBe(9);

    store.selectHost(agentAccount);
    await store.refresh();
    expect(store.selectedHost?.id).toBe(9);
  });
});
