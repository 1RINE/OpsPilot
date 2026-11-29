<script setup lang="ts">
import { ref } from "vue";
import { SlidersHorizontal } from "lucide-vue-next";
import AppSelect from "./AppSelect.vue";
export interface TaskOptions {
  model: string;
  temperature: number;
  maxTokens: number;
  maxSteps: number;
  contextBudget: number;
  approvalPolicy: "EVERY_REMOTE_CALL" | "READ_ONLY";
}
defineProps<{ capabilities: { models: string[] }; compact?: boolean }>();
const model = defineModel<TaskOptions>({ required: true });
const dialog = ref<HTMLDialogElement>();
const draft = ref<TaskOptions>({ ...model.value });
function openOptions() {
  draft.value = { ...model.value };
  dialog.value?.showModal();
}
function applyOptions() {
  model.value = { ...draft.value };
}
</script>

<template>
  <button type="button" :class="{ 'icon-button': compact }" aria-label="任务配置" title="任务配置" @click="openOptions">
    <SlidersHorizontal v-if="compact" :size="17" />
    <template v-else>任务配置</template>
  </button>
  <Teleport to="body">
  <dialog ref="dialog" class="task-options">
    <form method="dialog" @submit.stop="applyOptions">
      <h2>任务配置</h2>
      <div class="option-field"><span>模型</span><AppSelect v-model="draft.model" label="模型" :options="capabilities.models.map(name => ({ value: name, label: name }))" /></div>
      <div class="option-field"><span>审批策略</span><AppSelect v-model="draft.approvalPolicy" label="审批策略" :options="[{ value: 'EVERY_REMOTE_CALL', label: '每次远端操作逐次审批' }, { value: 'READ_ONLY', label: '仅允许只读工具，逐次审批' }]" /></div>
      <label
        >Temperature<input
          v-model.number="draft.temperature"
          type="number"
          min="0"
          max="1"
          step="0.1"
          required
      /></label>
      <label
        >单次输出上限<input
          v-model.number="draft.maxTokens"
          type="number"
          min="256"
          max="8192"
          required
      /></label>
      <label
        >最多步数<input
          v-model.number="draft.maxSteps"
          type="number"
          min="1"
          max="25"
          required
      /></label>
      <label
        >上下文 Token 预算<input
          v-model.number="draft.contextBudget"
          type="number"
          min="8000"
          max="100000"
          required
      /></label>
      <div class="option-actions"><button type="button" @click="dialog?.close()">取消</button><button class="primary">应用配置</button></div>
    </form>
  </dialog>
  </Teleport>
</template>

<style scoped>
.task-options {
  position: fixed;
  inset: 0 0 0 auto;
  margin: 0;
  padding: 22px;
  height: 100dvh;
  width: min(92vw, 420px);
  background: #151c27;
  color: inherit;
  border: 1px solid #34445a;
}
.task-options::backdrop {
  background: #03060ab0;
}
.option-actions { display: flex; justify-content: flex-end; gap: 8px; }
.option-field { display: grid; gap: 7px; }
form {
  display: grid;
  gap: 16px;
}
</style>
