<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import * as monaco from "monaco-editor/editor/editor.api.js";
import "monaco-editor/basic-languages/monaco.contribution.js";
import EditorWorker from "monaco-editor/editor/editor.worker.js?worker";
import {
  ArrowLeft,
  ArrowUp,
  Download,
  File as FileIcon,
  Folder,
  FolderOpen,
  FolderPlus,
  Pencil,
  RefreshCw,
  Trash2,
  Upload,
  X,
} from "lucide-vue-next";
import { api, describe } from "./api";

(
  self as typeof self & { MonacoEnvironment: { getWorker: () => Worker } }
).MonacoEnvironment = { getWorker: () => new EditorWorker() };

interface FileEntry {
  name: string;
  directory: boolean;
  size: number;
  modifiedAt?: number;
  permissions?: string;
}

const props = defineProps<{
  hostId: number;
  requestedPath?: string;
  closable?: boolean;
}>();
const emit = defineEmits<{ close: [] }>();

const path = ref("/");
const editingPath = ref(false);
const pathDraft = ref("/");
const pathInput = ref<HTMLInputElement>();
const filter = ref("");
const entries = ref<FileEntry[]>([]);
const selected = ref("");
const original = ref("");
const digest = ref("");
const error = ref("");
const notice = ref("");
const busy = ref(false);
const reviewing = ref(false);
const dragOver = ref(false);
const uploadInput = ref<HTMLInputElement>();
const element = ref<HTMLElement>();
let editor: monaco.editor.IStandaloneCodeEditor | undefined;
let diff: monaco.editor.IStandaloneDiffEditor | undefined;
let models: monaco.editor.ITextModel[] = [];
let draft = "";
let generation = 0;

const breadcrumbs = computed(() => {
  const parts = path.value.split("/").filter(Boolean);
  return parts.map((name, index) => ({
    name,
    target: "/" + parts.slice(0, index + 1).join("/"),
  }));
});

const filteredEntries = computed(() => {
  const query = filter.value.trim().toLowerCase();
  if (!query) return entries.value;
  return entries.value.filter((entry) => entry.name.toLowerCase().includes(query));
});

function language() {
  const extension = selected.value.split(".").at(-1);
  const supported: Record<string, string> = {
    sh: "shell",
    json: "json",
    yaml: "yaml",
    yml: "yaml",
    js: "javascript",
    ts: "typescript",
    xml: "xml",
    html: "html",
    css: "css",
    properties: "ini",
    conf: "ini",
    py: "python",
    sql: "sql",
  };
  return supported[extension ?? ""] ?? "plaintext";
}

function fullPath(name: string) {
  return (path.value === "/" ? "" : path.value) + "/" + name;
}

function formatSize(bytes: number) {
  if (!Number.isFinite(bytes) || bytes < 0) return "—";
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KB", "MB", "GB"];
  let value = bytes / 1024;
  let index = 0;
  while (value >= 1024 && index < units.length - 1) {
    value /= 1024;
    index++;
  }
  return `${value >= 10 ? Math.round(value) : value.toFixed(1)} ${units[index]}`;
}

function formatTime(epochSeconds?: number) {
  if (!epochSeconds) return "—";
  return new Date(epochSeconds * 1000).toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });
}

async function request(suffix: string, method = "GET", data?: unknown) {
  return (
    await api({
      url: "/hosts/" + props.hostId + "/files" + suffix,
      method,
      data,
    })
  ).data.data;
}

async function act(run: () => Promise<void>) {
  busy.value = true;
  error.value = "";
  try {
    await run();
  } catch (problem) {
    error.value = describe(problem);
  } finally {
    busy.value = false;
  }
}

async function list() {
  await act(async () => {
    entries.value = await request("/list?path=" + encodeURIComponent(path.value));
  });
}

function dispose() {
  editor?.dispose();
  diff?.dispose();
  editor = undefined;
  diff = undefined;
  for (const model of models) model.dispose();
  models = [];
}

async function render() {
  dispose();
  await nextTick();
  if (!element.value || !selected.value) return;
  if (reviewing.value) {
    const before = monaco.editor.createModel(original.value, language());
    const after = monaco.editor.createModel(draft, language());
    models = [before, after];
    diff = monaco.editor.createDiffEditor(element.value, {
      theme: "vs-dark",
      automaticLayout: true,
      readOnly: true,
    });
    diff.setModel({ original: before, modified: after });
  } else {
    const model = monaco.editor.createModel(draft, language());
    models = [model];
    editor = monaco.editor.create(element.value, {
      model,
      theme: "vs-dark",
      automaticLayout: true,
      minimap: { enabled: false },
    });
  }
}

function confirmDiscardIfDirty() {
  if (
    selected.value &&
    editor &&
    editor.getValue() !== original.value &&
    !window.confirm("放弃未保存的修改？")
  ) {
    return false;
  }
  return true;
}

async function goTo(target: string) {
  if (!confirmDiscardIfDirty()) return;
  dispose();
  selected.value = "";
  reviewing.value = false;
  editingPath.value = false;
  notice.value = "";
  path.value = target || "/";
  await list();
}

async function beginPathEdit() {
  pathDraft.value = path.value;
  editingPath.value = true;
  await nextTick();
  pathInput.value?.focus();
  pathInput.value?.select();
}

async function commitPathEdit() {
  const next = pathDraft.value.trim() || "/";
  editingPath.value = false;
  if (!next.startsWith("/")) {
    error.value = "请输入以 / 开头的绝对路径";
    return;
  }
  await goTo(next === "/" ? "/" : next.replace(/\/+$/, ""));
}

async function goUp() {
  if (path.value === "/") return;
  await goTo(path.value.slice(0, path.value.lastIndexOf("/")) || "/");
}

async function open(entry: { name: string; directory: boolean }) {
  if (!confirmDiscardIfDirty()) return;
  const target = fullPath(entry.name);
  notice.value = "";
  if (entry.directory) {
    path.value = target;
    filter.value = "";
    await list();
    return;
  }
  const version = generation;
  await act(async () => {
    const file = await request("?path=" + encodeURIComponent(target));
    if (version !== generation) return;
    selected.value = file.path;
    original.value = file.content;
    draft = file.content;
    digest.value = file.digest;
    reviewing.value = false;
    await render();
  });
}

async function backToList() {
  if (!confirmDiscardIfDirty()) return;
  dispose();
  selected.value = "";
  reviewing.value = false;
  notice.value = "";
  await list();
}

async function downloadFile(targetPath: string, name?: string) {
  await act(async () => {
    const response = await api.get("/hosts/" + props.hostId + "/files/download", {
      params: { path: targetPath },
      responseType: "blob",
    });
    const url = URL.createObjectURL(response.data);
    const link = document.createElement("a");
    link.href = url;
    link.download = name || targetPath.split("/").at(-1) || "download";
    document.body.appendChild(link);
    link.click();
    link.remove();
    URL.revokeObjectURL(url);
  });
}

async function uploadFiles(files: FileList | File[]) {
  const listToUpload = Array.from(files);
  if (!listToUpload.length) return;
  await act(async () => {
    notice.value = "";
    for (const file of listToUpload) {
      const form = new FormData();
      form.append("dir", path.value);
      form.append("file", file);
      await api.post("/hosts/" + props.hostId + "/files/upload", form);
    }
    notice.value = `已上传 ${listToUpload.length} 个文件到 ${path.value}`;
    entries.value = await request("/list?path=" + encodeURIComponent(path.value));
  });
}

function onFileInput(event: Event) {
  const input = event.target as HTMLInputElement;
  if (input.files?.length) {
    void uploadFiles(input.files);
  }
  input.value = "";
}

function onDrop(event: DragEvent) {
  dragOver.value = false;
  if (selected.value || busy.value) return;
  if (event.dataTransfer?.files?.length) {
    void uploadFiles(event.dataTransfer.files);
  }
}

async function createDirectory() {
  const name = window.prompt("新建目录名称");
  if (!name?.trim()) return;
  const clean = name.trim();
  if (clean.includes("/") || clean.includes("\\")) {
    error.value = "目录名不能包含斜杠";
    return;
  }
  await act(async () => {
    await request("/mkdir", "POST", { path: fullPath(clean) });
    notice.value = `已创建目录 ${clean}`;
    entries.value = await request("/list?path=" + encodeURIComponent(path.value));
  });
}

async function renameEntry(entry: FileEntry) {
  const next = window.prompt("重命名为", entry.name);
  if (!next?.trim() || next.trim() === entry.name) return;
  const clean = next.trim();
  if (clean.includes("/") || clean.includes("\\")) {
    error.value = "名称不能包含斜杠";
    return;
  }
  await act(async () => {
    await request("/rename", "POST", {
      from: fullPath(entry.name),
      to: fullPath(clean),
    });
    notice.value = `已重命名为 ${clean}`;
    entries.value = await request("/list?path=" + encodeURIComponent(path.value));
  });
}

async function deleteEntry(entry: FileEntry) {
  const label = entry.directory ? `空目录 ${entry.name}` : `文件 ${entry.name}`;
  if (!window.confirm(`确认删除远程${label}？`)) return;
  await act(async () => {
    await request("?path=" + encodeURIComponent(fullPath(entry.name)), "DELETE");
    notice.value = `已删除 ${entry.name}`;
    entries.value = await request("/list?path=" + encodeURIComponent(path.value));
  });
}

async function review() {
  draft = editor?.getValue() ?? draft;
  reviewing.value = true;
  await render();
}

async function save() {
  await act(async () => {
    const result = await request("", "PUT", {
      path: selected.value,
      content: draft,
      expectedDigest: digest.value,
    });
    original.value = result.content;
    digest.value = result.digest;
    reviewing.value = false;
    notice.value = `已保存 ${selected.value}`;
    await render();
  });
}

watch(
  () => props.hostId,
  () => {
    generation++;
    dispose();
    selected.value = "";
    path.value = "/";
    filter.value = "";
    notice.value = "";
    error.value = "";
    entries.value = [];
    void list();
  },
);

async function openRequested() {
  if (!props.requestedPath || !props.requestedPath.startsWith("/")) return;
  const directory =
    props.requestedPath.slice(0, props.requestedPath.lastIndexOf("/")) || "/";
  const name = props.requestedPath.slice(
    props.requestedPath.lastIndexOf("/") + 1,
  );
  path.value = directory;
  await list();
  await open({ name, directory: false });
}

watch(() => props.requestedPath, openRequested);
onMounted(async () => {
  if (props.requestedPath) await openRequested();
  else await list();
});
onBeforeUnmount(() => {
  generation++;
  dispose();
});
</script>

<template>
  <section
    class="sftp-pane"
    aria-label="SFTP 文件管理"
    @dragover.prevent="!selected && (dragOver = true)"
    @dragleave.self="dragOver = false"
    @drop.prevent="onDrop"
  >
    <header class="panel-title sftp-title">
      <FolderOpen :size="16" />
      <strong>SFTP</strong>
      <template v-if="!selected">
        <form v-if="editingPath" class="sftp-path-form" @submit.prevent="commitPathEdit">
          <input
            ref="pathInput"
            v-model="pathDraft"
            aria-label="远程目录路径"
            @keydown.esc.prevent="editingPath = false"
            @blur="editingPath = false"
          />
        </form>
        <nav v-else class="sftp-breadcrumbs" aria-label="当前路径" @dblclick="beginPathEdit">
          <button type="button" class="plain crumb" @click="goTo('/')">/</button>
          <template v-for="crumb in breadcrumbs" :key="crumb.target">
            <span class="crumb-sep">›</span>
            <button type="button" class="plain crumb" @click="goTo(crumb.target)">
              {{ crumb.name }}
            </button>
          </template>
          <button
            type="button"
            class="icon-button crumb-edit"
            title="输入路径跳转"
            aria-label="输入路径跳转"
            @click="beginPathEdit"
          >
            <Pencil :size="12" />
          </button>
        </nav>
        <span class="grow"></span>
        <input
          v-model="filter"
          type="search"
          class="sftp-filter"
          placeholder="筛选文件名"
          aria-label="筛选文件名"
        />
        <button
          type="button"
          class="plain sftp-btn"
          :disabled="busy || path === '/'"
          title="返回上级目录"
          @click="goUp"
        >
          <ArrowUp :size="14" />上级
        </button>
        <button
          type="button"
          class="plain sftp-btn"
          :disabled="busy"
          title="刷新目录"
          @click="list"
        >
          <RefreshCw :size="14" />
        </button>
        <button
          type="button"
          class="plain sftp-btn"
          :disabled="busy"
          title="新建目录"
          @click="createDirectory"
        >
          <FolderPlus :size="14" />新建目录
        </button>
        <button
          type="button"
          class="primary sftp-btn"
          :disabled="busy"
          title="上传本地文件到当前目录"
          @click="uploadInput?.click()"
        >
          <Upload :size="14" />上传
        </button>
        <input
          ref="uploadInput"
          type="file"
          multiple
          class="hidden"
          aria-label="选择上传文件"
          @change="onFileInput"
        />
      </template>
      <template v-else>
        <button type="button" class="plain sftp-btn" :disabled="busy" @click="backToList">
          <ArrowLeft :size="14" />文件列表
        </button>
        <span class="sftp-active-file mono ellipsis" :title="selected">{{ selected }}</span>
        <span class="grow"></span>
        <button
          type="button"
          class="plain sftp-btn"
          :disabled="busy"
          @click="downloadFile(selected)"
        >
          <Download :size="14" />下载
        </button>
        <button v-if="!reviewing" type="button" class="sftp-btn" :disabled="busy" @click="review">
          审阅 Diff
        </button>
        <button
          v-if="reviewing"
          type="button"
          class="sftp-btn"
          :disabled="busy"
          @click="
            reviewing = false;
            render();
          "
        >
          返回编辑
        </button>
        <button v-if="reviewing" type="button" class="primary sftp-btn" :disabled="busy" @click="save">
          确认保存
        </button>
      </template>
      <button
        v-if="closable"
        type="button"
        class="icon-button"
        aria-label="关闭 SFTP"
        title="关闭 SFTP"
        @click="emit('close')"
      >
        <X :size="17" />
      </button>
    </header>

    <p v-if="error" class="sftp-banner error" role="alert">{{ error }}</p>
    <p v-else-if="notice" class="sftp-banner ok" role="status">{{ notice }}</p>

    <div v-if="!selected" class="sftp-body">
      <div v-if="dragOver" class="sftp-dropzone">
        松开鼠标即可上传文件到 {{ path }}
      </div>
      <div v-if="!filteredEntries.length" class="sftp-empty">
        {{ busy ? "正在读取目录…" : filter ? "没有匹配的文件" : "当前目录为空，可点击或拖入文件上传" }}
      </div>
      <table v-else class="sftp-table">
        <thead>
          <tr>
            <th>名称</th>
            <th>大小</th>
            <th>权限</th>
            <th>修改时间</th>
            <th class="sftp-actions-col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="entry in filteredEntries" :key="entry.name">
            <td>
              <button
                type="button"
                class="plain sftp-name-btn"
                :disabled="busy"
                @click="open(entry)"
              >
                <Folder v-if="entry.directory" :size="15" class="sftp-icon dir" />
                <FileIcon v-else :size="15" class="sftp-icon file" />
                <span class="ellipsis">{{ entry.name }}</span>
              </button>
            </td>
            <td class="mono muted">{{ entry.directory ? "—" : formatSize(entry.size) }}</td>
            <td class="mono muted">{{ entry.permissions || "—" }}</td>
            <td class="muted">{{ formatTime(entry.modifiedAt) }}</td>
            <td class="sftp-actions-col">
              <div class="sftp-row-actions">
                <button
                  v-if="!entry.directory"
                  type="button"
                  class="plain sftp-row-btn"
                  title="编辑文本"
                  :disabled="busy"
                  @click="open(entry)"
                >
                  编辑
                </button>
                <button
                  v-if="!entry.directory"
                  type="button"
                  class="icon-button"
                  title="下载"
                  :aria-label="'下载 ' + entry.name"
                  :disabled="busy"
                  @click="downloadFile(fullPath(entry.name), entry.name)"
                >
                  <Download :size="14" />
                </button>
                <button
                  type="button"
                  class="icon-button"
                  title="重命名"
                  :aria-label="'重命名 ' + entry.name"
                  :disabled="busy"
                  @click="renameEntry(entry)"
                >
                  <Pencil :size="14" />
                </button>
                <button
                  type="button"
                  class="icon-button danger"
                  title="删除"
                  :aria-label="'删除 ' + entry.name"
                  :disabled="busy"
                  @click="deleteEntry(entry)"
                >
                  <Trash2 :size="14" />
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-else ref="element" class="monaco-container"></div>
  </section>
</template>

<style scoped>
.sftp-pane {
  position: relative;
  min-height: 0;
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  margin: 9px;
  border: 1px solid var(--line);
  border-radius: 7px;
  overflow: hidden;
  background: #0b1018;
}
.sftp-title {
  min-height: 42px;
  gap: 8px;
  background: #17212e;
  border-bottom: 1px solid var(--line);
  padding: 0 9px;
  overflow: hidden;
}
.sftp-breadcrumbs {
  display: flex;
  align-items: center;
  gap: 2px;
  min-width: 0;
  overflow-x: auto;
  scrollbar-width: none;
}
.sftp-breadcrumbs::-webkit-scrollbar {
  display: none;
}
.crumb {
  min-height: 26px;
  padding: 2px 6px;
  font-size: 12px;
  color: #cbd7e6;
  border-radius: 5px;
}
.crumb:hover {
  background: #243447;
}
.crumb-sep {
  color: #6d8199;
  font-size: 12px;
}
.crumb-edit {
  min-width: 24px;
  min-height: 24px;
  padding: 3px;
  color: #8ca0b8;
}
.sftp-path-form {
  flex: 1;
  max-width: 340px;
}
.sftp-path-form input {
  width: 100%;
  min-height: 28px;
  padding: 2px 8px;
  border: 1px solid var(--accent);
  border-radius: 5px;
  background: #0d1521;
  color: #edf4fb;
  font: 12px "SF Mono", Menlo, monospace;
}
.sftp-filter {
  width: 128px;
  min-height: 28px;
  padding: 2px 8px;
  border: 1px solid #304056;
  border-radius: 6px;
  background: #0e1622;
  color: #e4ebf4;
  font-size: 12px;
}
.sftp-filter::placeholder {
  color: #7d90a8;
}
.sftp-btn {
  min-height: 28px;
  padding: 3px 9px;
  font-size: 12px;
}
.sftp-active-file {
  font-size: 12px;
  color: #9ec0dc;
  min-width: 0;
}
.sftp-banner {
  padding: 6px 12px;
  font-size: 12px;
  border-bottom: 1px solid var(--line);
}
.sftp-banner.error {
  background: #34202c;
  color: #ffc1c4;
}
.sftp-banner.ok {
  background: #142a22;
  color: #9de5be;
}
.sftp-body {
  position: relative;
  flex: 1;
  min-height: 0;
  overflow: auto;
}
.sftp-dropzone {
  position: sticky;
  inset: 0;
  z-index: 3;
  display: grid;
  place-items: center;
  min-height: 120px;
  margin: 10px;
  border: 2px dashed var(--accent);
  border-radius: 8px;
  background: rgb(16 32 48 / 0.9);
  color: #a5e9ff;
  font-weight: 600;
}
.sftp-empty {
  padding: 32px 16px;
  text-align: center;
  color: var(--muted);
  font-size: 13px;
}
.sftp-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
}
.sftp-table th {
  position: sticky;
  top: 0;
  z-index: 1;
  padding: 7px 12px;
  background: #121a26;
  color: #8fa3ba;
  font-size: 11.5px;
  font-weight: 600;
  border-bottom: 1px solid #222e3e;
}
.sftp-table td {
  padding: 5px 12px;
  border-top: 1px solid #17212f;
}
.sftp-table tbody tr:hover {
  background: #141e2c;
}
.sftp-table .muted {
  color: #93a7be;
  font-size: 12px;
}
.sftp-name-btn {
  width: 100%;
  min-height: 28px;
  padding: 2px 4px;
  justify-content: flex-start;
  color: #e6eef8;
  font-weight: 500;
}
.sftp-name-btn:hover {
  background: transparent;
  color: #ffffff;
}
.sftp-icon.dir {
  color: #6bc7f0;
}
.sftp-icon.file {
  color: #96a8be;
}
.sftp-actions-col {
  text-align: right;
  width: 1%;
}
.sftp-row-actions {
  display: inline-flex;
  align-items: center;
  gap: 2px;
}
.sftp-row-btn {
  min-height: 26px;
  padding: 2px 7px;
  font-size: 12px;
  color: #84d2f4;
}
.monaco-container {
  flex: 1;
  min-height: 0;
}
</style>
