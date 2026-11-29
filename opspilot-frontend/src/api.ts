import axios from "axios";

export interface Token {
  accessToken: string;
  expiresAt: string;
  username: string;
}

interface Envelope<T> {
  data: T;
}
const key = "opspilot.auth";
export const authExpiredEvent = "opspilot:auth-expired";
export const api = axios.create({ baseURL: "/api", timeout: 28000 });
let renewing: Promise<Token> | undefined;

export function getAuth(): Token | null {
  try {
    const token: Token | null = JSON.parse(localStorage.getItem(key) ?? "null");
    return token &&
      typeof token.accessToken === "string" &&
      Date.parse(token.expiresAt) > Date.now()
      ? token
      : null;
  } catch {
    return null;
  }
}

export function setAuth(token: Token | null) {
  if (token) localStorage.setItem(key, JSON.stringify(token));
  else localStorage.removeItem(key);
}

api.interceptors.request.use(async (request) => {
  if (request.url === "/auth/login") return request;
  const current = getAuth();
  if (!current) return request;
  let token = current;
  if (Date.parse(current.expiresAt) - Date.now() < 5 * 60_000) {
    renewing ??= axios
      .post<Envelope<Token>>("/api/auth/renew", undefined, {
        headers: { Authorization: "Bearer " + current.accessToken },
        timeout: 8000,
      })
      .then(({ data }) => {
        if (getAuth()?.accessToken === current.accessToken) setAuth(data.data);
        return data.data;
      })
      .finally(() => {
        renewing = undefined;
      });
    try {
      token = await renewing;
    } catch {
      // The original credential can still cover transient renewal failures.
    }
    if (!getAuth()) throw new Error("请重新登录");
  }
  request.headers.Authorization = "Bearer " + token.accessToken;
  return request;
});

api.interceptors.response.use(undefined, (error) => {
  if (error.response?.status === 401 && error.config?.url !== "/auth/login") {
    const current = getAuth();
    if (
      !current ||
      error.config?.headers.Authorization === "Bearer " + current.accessToken
    ) {
      setAuth(null);
      window.dispatchEvent(new Event(authExpiredEvent));
    }
  }
  return Promise.reject(error);
});

export function describe(error: unknown): string {
  if (axios.isAxiosError(error)) {
    return error.response?.data?.message ?? "无法连接到 OpsPilot 服务";
  }
  return error instanceof Error ? error.message : "请求失败";
}

export interface Snapshot {
  sampledAt: string;
  os: string;
  uptimeSeconds: number;
  cores: number;
  load: string;
  memoryTotalMiB: number;
  memoryAvailableMiB: number;
  cpuPercent: number;
  diskTotalKiB: number;
  diskUsedKiB: number;
  diskPercent: number;
}

export interface Host {
  id: number;
  name: string;
  hostname: string;
  port: number;
  username: string;
  verifiedHostKey: string;
  authType: "PASSWORD" | "PRIVATE_KEY";
  lastSeenAt: string | null;
  snapshot: Snapshot | null;
  agentHostId: number | null;
}

export type HostInput = Pick<
  Host,
  "name" | "hostname" | "port" | "username" | "verifiedHostKey" | "authType"
> & {
  agentHostId?: number;
  secret?: string;
  passphrase?: string;
};

export interface Session {
  id: string;
  hostId: number;
  title: string;
  status: "ACTIVE" | "CLOSED" | "DISCONNECTED";
  cols: number;
  rows: number;
  createdAt: string;
}

export interface UserProfile {
  id: number;
  username: string;
  displayName: string;
  avatarData: string;
  createdAt: string;
}

export interface LlmSettings {
  apiBaseUrl: string;
  hasApiKey: boolean;
  apiKeyHint: string;
  modelName: string;
  defaultBaseUrl: string;
  defaultModel: string;
  envFallbackAvailable: boolean;
}

export interface LlmSettingsInput {
  apiBaseUrl: string;
  apiKey?: string;
  clearApiKey?: boolean;
  modelName: string;
}

async function get<T>(url: string) {
  return (await api.get<Envelope<T>>(url)).data.data;
}

async function post<T>(url: string, input?: unknown) {
  return (await api.post<Envelope<T>>(url, input)).data.data;
}

async function put<T>(url: string, input?: unknown) {
  return (await api.put<Envelope<T>>(url, input)).data.data;
}

export const login = (username: string, password: string) =>
  post<Token>("/auth/login", { username, password });
export const getProfile = () => get<UserProfile>("/account/profile");
export const updateProfile = (input: { displayName: string; avatarData: string }) =>
  put<UserProfile>("/account/profile", input);
export const changePassword = (currentPassword: string, newPassword: string) =>
  put<boolean>("/account/password", { currentPassword, newPassword });
export const getLlmSettings = () => get<LlmSettings>("/account/llm-settings");
export const updateLlmSettings = (input: LlmSettingsInput) =>
  put<LlmSettings>("/account/llm-settings", input);
export const listHosts = () => get<Host[]>("/hosts");
export const listSessions = () => get<Session[]>("/sessions");
export const addHost = (input: HostInput) => post<Host>("/hosts", input);
export const editHost = async (id: number, input: HostInput) =>
  (await api.put<Envelope<Host>>("/hosts/" + id, input)).data.data;
export const deleteHost = (id: number) => api.delete("/hosts/" + id);
export const checkHost = (id: number) =>
  post<boolean>("/hosts/" + id + "/check");
export const collectHost = (id: number) =>
  post<Snapshot>("/hosts/" + id + "/telemetry");
export const openSession = (hostId: number) =>
  post<Session>("/sessions", { hostId, cols: 80, rows: 24 });
export const closeSession = (id: string) => api.delete("/sessions/" + id);
export const getTicket = (sessionId: string) =>
  post<{ ticket: string }>("/auth/ws-ticket", { sessionId });
