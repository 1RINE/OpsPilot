import { defineStore } from "pinia";
import { computed, ref } from "vue";
import { listHosts, listSessions, type Host, type Session } from "./api";

export const useWorkbench = defineStore("workbench", () => {
  const hosts = ref<Host[]>([]);
  const sessions = ref<Session[]>([]);
  const selectedHostId = ref<number | null>(null);
  const selectedSessionId = ref<string | null>(null);
  const visibleSessions = ref<string[]>([]);
  const selectedHost = computed(() =>
    hosts.value.find((host) => host.id === selectedHostId.value),
  );
  const linkedAgentHostIds = computed(
    () =>
      new Set(
        hosts.value
          .map((host) => host.agentHostId)
          .filter((id): id is number => id != null),
      ),
  );
  const primaryHosts = computed(() =>
    hosts.value.filter(
      (host) =>
        !linkedAgentHostIds.value.has(host.id) || host.agentHostId != null,
    ),
  );
  function agentHostFor(host: Host | null | undefined): Host | undefined {
    return host?.agentHostId
      ? hosts.value.find((item) => item.id === host.agentHostId)
      : undefined;
  }
  function parentHostFor(agentHostId: number): Host | undefined {
    return hosts.value.find((item) => item.agentHostId === agentHostId);
  }
  const activeSessions = computed(() =>
    sessions.value.filter((session) => session.status === "ACTIVE"),
  );
  const mountedSessions = computed(() =>
    activeSessions.value.filter((session) =>
      visibleSessions.value.includes(session.id),
    ),
  );
  let revision = 0;

  function selectSession(session: Session) {
    selectedSessionId.value = session.id;
    selectedHostId.value = session.hostId;
    if (!visibleSessions.value.includes(session.id))
      visibleSessions.value.push(session.id);
  }

  function selectHost(host: Host) {
    selectedHostId.value = host.id;
    const existing = activeSessions.value.find(
      (session) => session.hostId === host.id,
    );
    if (existing) selectSession(existing);
    else selectedSessionId.value = null;
  }

  async function refresh() {
    const current = ++revision;
    const [nextHosts, nextSessions] = await Promise.all([
      listHosts(),
      listSessions(),
    ]);
    if (current !== revision) return;
    hosts.value = nextHosts;
    sessions.value = nextSessions;
    visibleSessions.value = visibleSessions.value.filter((id) =>
      activeSessions.value.some((session) => session.id === id),
    );
    if (
      selectedSessionId.value &&
      !visibleSessions.value.includes(selectedSessionId.value)
    ) {
      selectedSessionId.value = null;
    }
    if (!selectedHost.value) {
      if (activeSessions.value[0]) selectSession(activeSessions.value[0]);
      else if (primaryHosts.value[0]) selectHost(primaryHosts.value[0]);
      else if (hosts.value[0]) selectHost(hosts.value[0]);
    } else if (
      linkedAgentHostIds.value.has(selectedHost.value.id) &&
      selectedHost.value.agentHostId == null &&
      !activeSessions.value.some(
        (session) => session.hostId === selectedHost.value!.id,
      )
    ) {
      const replacement =
        parentHostFor(selectedHost.value.id) ?? primaryHosts.value[0];
      if (replacement) selectHost(replacement);
    }
  }

  function addSession(session: Session) {
    sessions.value = [
      session,
      ...sessions.value.filter((item) => item.id !== session.id),
    ];
    selectSession(session);
  }

  function endSession(id: string, status: "CLOSED" | "DISCONNECTED") {
    sessions.value = sessions.value.map((session) =>
      session.id === id ? { ...session, status } : session,
    );
    visibleSessions.value = visibleSessions.value.filter((item) => item !== id);
    if (selectedSessionId.value === id) {
      selectedSessionId.value = null;
      const next = activeSessions.value.find(
        (session) => session.hostId === selectedHostId.value,
      );
      if (next) selectSession(next);
    }
  }

  function reset() {
    revision++;
    hosts.value = [];
    sessions.value = [];
    selectedHostId.value = null;
    selectedSessionId.value = null;
    visibleSessions.value = [];
  }

  return {
    hosts,
    linkedAgentHostIds,
    primaryHosts,
    agentHostFor,
    parentHostFor,
    sessions,
    activeSessions,
    mountedSessions,
    selectedHost,
    selectedSessionId,
    refresh,
    selectHost,
    selectSession,
    addSession,
    endSession,
    reset,
  };
});
