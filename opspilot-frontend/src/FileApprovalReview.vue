<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref } from "vue";
import * as monaco from "monaco-editor/editor/editor.api.js";
import EditorWorker from "monaco-editor/editor/editor.worker.js?worker";
import { api, describe } from "./api";

const props = defineProps<{ hostId: number; arguments: string }>();
const emit = defineEmits<{ reviewed: []; cancel: [] }>();
const dialog = ref<HTMLDialogElement>();
const element = ref<HTMLElement>();
const ready = ref(false);
const error = ref("");
const path = ref("");
let editor: monaco.editor.IStandaloneDiffEditor | undefined;
let models: monaco.editor.ITextModel[] = [];
let disposed = false;

onMounted(async () => {
  dialog.value?.showModal();
  try {
    const args = JSON.parse(props.arguments);
    path.value = args.path;
    const original = (
      await api.get("/hosts/" + props.hostId + "/files", {
        params: { path: args.path },
      })
    ).data.data;
    if (disposed) return;
    if (original.digest !== args.expectedDigest)
      throw new Error("原文件已变化，此审批内容已过期，请拒绝并重新读取文件。");
    (
      self as typeof self & { MonacoEnvironment: { getWorker: () => Worker } }
    ).MonacoEnvironment = { getWorker: () => new EditorWorker() };
    await nextTick();
    const before = monaco.editor.createModel(original.content, "plaintext");
    const after = monaco.editor.createModel(args.content, "plaintext");
    models = [before, after];
    editor = monaco.editor.createDiffEditor(element.value!, {
      theme: "vs-dark",
      readOnly: true,
      automaticLayout: true,
    });
    editor.setModel({ original: before, modified: after });
    ready.value = true;
  } catch (problem) {
    if (!disposed) error.value = describe(problem);
  }
});
onBeforeUnmount(() => {
  disposed = true;
  editor?.dispose();
  models.forEach((model) => model.dispose());
});
</script>

<template>
  <dialog
    ref="dialog"
    class="file-approval-review"
    @cancel.prevent="emit('cancel')"
  >
    <header>
      <h2>审阅文件变更</h2>
      <span>{{ path }}</span>
    </header>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <div ref="element" class="diff-canvas"></div>
    <footer>
      <button @click="emit('cancel')">关闭</button>
      <button class="primary" :disabled="!ready" @click="emit('reviewed')">
        已审阅，返回审批
      </button>
    </footer>
  </dialog>
</template>

<style scoped>
.file-approval-review {
  margin: auto;
  width: 92vw;
  height: 85dvh;
  border: 1px solid #34445a;
  border-radius: 8px;
  background: #151c27;
  color: inherit;
  padding: 14px;
}
.file-approval-review[open] {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.file-approval-review::backdrop {
  background: #03060ab0;
}
header,
footer {
  display: flex;
  gap: 12px;
  align-items: center;
}
header span {
  overflow-wrap: anywhere;
}
footer {
  justify-content: flex-end;
}
.diff-canvas {
  flex: 1;
  min-height: 0;
}
</style>
