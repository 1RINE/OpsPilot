<script setup lang="ts">
import AppSelect from "./AppSelect.vue";
import { X } from "lucide-vue-next";
import { computed, onMounted, reactive, ref } from "vue";
import {
  addHost,
  describe,
  editHost,
  listHosts,
  type Host,
  type HostInput,
} from "./api";

const props = defineProps<{ host?: Host }>();
const emit = defineEmits<{ cancel: []; saved: [host: Host] }>();
const dialog = ref<HTMLDialogElement>();
const busy = ref(false);
const agentHosts = ref<Host[]>([]);
const isLinkedAgent = computed(
  () =>
    !!props.host &&
    agentHosts.value.some((item) => item.agentHostId === props.host!.id),
);
const error = ref("");
const upload = ref<HTMLInputElement>();
const model = reactive({
  name: props.host?.name ?? "",
  hostname: props.host?.hostname ?? "",
  port: props.host?.port ?? 22,
  username: props.host?.username ?? "",
  verifiedHostKey: props.host?.verifiedHostKey ?? "",
  authType: props.host?.authType ?? "PRIVATE_KEY",
  secret: "",
  passphrase: "",
  agentHostId: props.host?.agentHostId ?? 0,
});
const needsSecret = computed(
  () =>
    !props.host ||
    model.hostname !== props.host.hostname ||
    model.port !== props.host.port ||
    model.username !== props.host.username ||
    model.authType !== props.host.authType ||
    model.verifiedHostKey.trim() !== props.host.verifiedHostKey,
);

onMounted(async () => {
  dialog.value?.showModal();
  try {
    agentHosts.value = await listHosts();
  } catch (problem) {
    error.value = describe(problem);
  }
});

async function readKey(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  error.value = "";
  try {
    if (file.size > 65536) throw new Error("私钥文件须小于 64 KB");
    model.secret = await file.text();
  } catch (problem) {
    error.value = describe(problem);
  } finally {
    input.value = "";
  }
}

async function save() {
  error.value = "";
  busy.value = true;
  const payload: HostInput = {
    name: model.name.trim(),
    hostname: model.hostname.trim(),
    port: model.port,
    username: model.username,
    verifiedHostKey: model.verifiedHostKey.trim(),
    authType: model.authType,
    agentHostId: model.agentHostId,
  };
  if (model.secret) payload.secret = model.secret;
  if (model.authType === "PRIVATE_KEY" && model.passphrase)
    payload.passphrase = model.passphrase;
  try {
    const result = props.host
      ? await editHost(props.host.id, payload)
      : await addHost(payload);
    emit("saved", result);
  } catch (problem) {
    error.value = describe(problem);
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <dialog
    ref="dialog"
    class="host-dialog"
    @cancel.prevent="!busy && emit('cancel')"
  >
    <form @submit.prevent="save">
      <div class="dialog-heading">
        <h2>{{ host ? (isLinkedAgent ? "编辑 Agent 账号" : "编辑主机") : "添加主机" }}</h2>
        <button
          type="button"
          class="icon-button"
          aria-label="取消"
          :disabled="busy"
          @click="emit('cancel')"
        >
          <X :size="18" />
        </button>
      </div>
      <div class="dialog-fields">
        <label
          >主机名称
          <input
            v-model="model.name"
            required
            maxlength="100"
            placeholder="例如 edge-prod-01"
        /></label>
        <div class="address-fields">
          <label
            >主机地址
            <input
              v-model="model.hostname"
              required
              maxlength="253"
              placeholder="域名或 IP 地址"
          /></label>
          <label
            >端口
            <input
              v-model.number="model.port"
              type="number"
              min="1"
              max="65535"
              required
          /></label>
        </div>
        <div class="two-fields">
          <label
            >SSH 用户名
            <input
              v-model="model.username"
              required
              maxlength="100"
              autocomplete="off"
          /></label>
          <label
            >认证方式
            <AppSelect v-model="model.authType" label="认证方式" :options="[{ value: 'PRIVATE_KEY', label: 'SSH 私钥' }, { value: 'PASSWORD', label: '密码' }]" @update:model-value="model.secret = ''; model.passphrase = ''" />
          </label>
        </div>
        <label
          >SSH 主机指纹
          <input
            v-model="model.verifiedHostKey"
            required
            maxlength="51"
            placeholder="SHA256:…"
            autocomplete="off"
          />
          <span class="small">请通过可信渠道核对主机的 SHA256 指纹。</span>
        </label>
        <template v-if="model.authType === 'PRIVATE_KEY'">
          <label
            >SSH 私钥
            <textarea
              v-model="model.secret"
              rows="3"
              :required="needsSecret"
              maxlength="65536"
              spellcheck="false"
              autocomplete="off"
              :placeholder="
                needsSecret ? '粘贴或上传私钥' : '留空保留已保存的私钥'
              "
            ></textarea>
          </label>
          <input
            ref="upload"
            type="file"
            class="hidden"
            aria-label="选择私钥文件"
            @change="readKey"
          />
          <button
            type="button"
            class="plain upload-button"
            @click="upload?.click()"
          >
            上传私钥文件
          </button>
          <label
            >私钥口令（可选）
            <input
              v-model="model.passphrase"
              type="password"
              maxlength="4096"
              autocomplete="new-password"
            />
          </label>
        </template>
        <label v-else
          >SSH 密码
          <input
            v-model="model.secret"
            type="password"
            :required="needsSecret"
            autocomplete="new-password"
            :placeholder="needsSecret ? '' : '留空保留已保存的密码'"
          />
        </label>
        <label v-if="!isLinkedAgent"
          >Agent 专用 SSH 账号
          <AppSelect v-model="model.agentHostId" label="Agent 专用 SSH 账号" :options="[{ value: 0, label: '未启用' }, ...agentHosts.filter(item => item.id !== host?.id && item.username !== model.username && item.username !== 'root' && item.hostname === model.hostname && item.port === model.port).map(item => ({ value: item.id, label: item.name + ' · ' + item.username }))]" />
          <span class="small"
            >先添加同一主机上的独立低权限账号，再在这里关联。</span
          >
        </label>
        <p v-else class="small">此凭据已作为关联主机的 Agent 专用低权限账号使用。</p>
        <p v-if="error" class="alert" role="alert">{{ error }}</p>
      </div>
      <footer class="dialog-actions">
        <button type="button" :disabled="busy" @click="emit('cancel')">
          取消
        </button>
        <button type="submit" class="primary" :disabled="busy">
          {{ busy ? "保存中…" : "保存主机" }}
        </button>
      </footer>
    </form>
  </dialog>
</template>
