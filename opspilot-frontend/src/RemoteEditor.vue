<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, watch, nextTick } from "vue";
import * as monaco from "monaco-editor/editor/editor.api.js";
import "monaco-editor/basic-languages/monaco.contribution.js";
import EditorWorker from "monaco-editor/editor/editor.worker.js?worker";
import axios from "axios";
import { getAuth, describe } from "./api";

(
  self as typeof self & { MonacoEnvironment: { getWorker: () => Worker } }
).MonacoEnvironment = { getWorker: () => new EditorWorker() };
const props = defineProps<{ hostId: number; requestedPath?: string }>();
const path = ref("/");
const entries = ref<{ name: string; directory: boolean; size: number }[]>([]);
const selected = ref("");
const original = ref("");
const digest = ref("");
const error = ref("");
const busy = ref(false);
const reviewing = ref(false);
const element = ref<HTMLElement>();
let editor: monaco.editor.IStandaloneCodeEditor | undefined;
let diff: monaco.editor.IStandaloneDiffEditor | undefined;
let models: monaco.editor.ITextModel[] = [];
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
let draft = "";
let generation = 0;

async function api(suffix: string, method = "GET", data?: unknown) {
  return (
    await axios({
      url: "/api/hosts/" + props.hostId + "/files" + suffix,
      method,
      data,
      headers: { Authorization: "Bearer " + getAuth()?.accessToken },
    })
  ).data.data;
}
async function act(run: () => Promise<void>) {
  busy.value = true;
  error.value = "";
  try {
    await run();
  } catch (e) {
    error.value = describe(e);
  } finally {
    busy.value = false;
  }
}
async function list() {
  await act(async () => {
    entries.value = await api("/list?path=" + encodeURIComponent(path.value));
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
async function open(entry: { name: string; directory: boolean }) {
  if (
    selected.value &&
    editor &&
    editor.getValue() !== original.value &&
    !confirm("放弃未保存的修改？")
  )
    return;
  const target = (path.value === "/" ? "" : path.value) + "/" + entry.name;
  if (entry.directory) {
    path.value = target;
    await list();
    return;
  }
  const version = generation;
  await act(async () => {
    const file = await api("?path=" + encodeURIComponent(target));
    if (version !== generation) return;
    selected.value = file.path;
    original.value = file.content;
    draft = file.content;
    digest.value = file.digest;
    reviewing.value = false;
    await render();
  });
}
async function review() {
  draft = editor?.getValue() ?? draft;
  reviewing.value = true;
  await render();
}
async function save() {
  await act(async () => {
    const result = await api("", "PUT", {
      path: selected.value,
      content: draft,
      expectedDigest: digest.value,
    });
    original.value = result.content;
    digest.value = result.digest;
    reviewing.value = false;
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
  <div class="file-workspace">
    <aside class="file-tree">
      <form @submit.prevent="list">
        <label>远程目录<input v-model="path" required /></label
        ><button :disabled="busy">打开目录</button>
      </form>
      <button
        v-if="path !== '/'"
        @click="
          path = path.slice(0, path.lastIndexOf('/')) || '/';
          list();
        "
      >
        上级目录
      </button>
      <button
        v-for="entry in entries"
        :key="entry.name"
        :disabled="busy"
        @click="open(entry)"
      >
        {{ entry.directory ? "▸" : "·" }} {{ entry.name }}
      </button>
    </aside>
    <section class="file-editor">
      <div class="row editor-toolbar">
        <span class="ellipsis">{{ selected || "选择远程文本文件" }}</span><span
          class="grow"
        ></span>
        <button v-if="selected && !reviewing" :disabled="busy" @click="review">
          审阅 Diff
        </button>
        <button
          v-if="reviewing"
          :disabled="busy"
          @click="
            reviewing = false;
            render();
          "
        >
          返回编辑
        </button>
        <button v-if="reviewing" class="primary" :disabled="busy" @click="save">
          确认保存
        </button>
      </div>
      <p v-if="error" class="alert" role="alert">{{ error }}</p>
      <div ref="element" class="monaco-container"></div>
    </section>
  </div>
</template>

<style scoped>
.file-workspace {
  display: flex;
  flex: 1;
  min-height: 0;
  min-width: 0;
}
.file-tree {
  width: 190px;
  overflow: auto;
  padding: 8px;
  border-right: 1px solid #293545;
}
.file-tree form {
  display: grid;
  gap: 8px;
  margin-bottom: 12px;
}
.file-tree > button {
  width: 100%;
  justify-content: flex-start;
  overflow: hidden;
  background: none;
  border: 0;
}
.file-editor {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
}
.editor-toolbar {
  padding: 8px;
  min-height: 48px;
}
.monaco-container {
  flex: 1;
  min-height: 0;
}
</style>
