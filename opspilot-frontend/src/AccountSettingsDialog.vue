<script setup lang="ts">
import {
  Camera,
  Check,
  Eye,
  EyeOff,
  KeyRound,
  LogOut,
  RotateCcw,
  SlidersHorizontal,
  Sparkles,
  Trash2,
  UserRound,
  X,
} from "lucide-vue-next";
import { computed, onMounted, reactive, ref, watch } from "vue";
import {
  changePassword,
  describe,
  getLlmSettings,
  getProfile,
  updateLlmSettings,
  updateProfile,
  type LlmSettings,
  type UserProfile,
} from "./api";

const props = defineProps<{
  initialTab: "profile" | "llm";
  profile: UserProfile | null;
  username: string;
}>();

const emit = defineEmits<{
  close: [];
  signOut: [];
  profileUpdated: [profile: UserProfile];
  llmUpdated: [];
}>();

const dialog = ref<HTMLDialogElement>();
const tab = ref<"profile" | "llm">(props.initialTab);
const avatarInput = ref<HTMLInputElement>();

const profileBusy = ref(false);
const profileError = ref("");
const profileInfo = ref("");
const profileForm = reactive({
  displayName: props.profile?.displayName ?? "",
  avatarData: props.profile?.avatarData ?? "",
  createdAt: props.profile?.createdAt ?? "",
});

const passwordBusy = ref(false);
const passwordError = ref("");
const passwordInfo = ref("");
const passwordForm = reactive({
  currentPassword: "",
  newPassword: "",
  confirmPassword: "",
});
const showCurrentPassword = ref(false);
const showNewPassword = ref(false);
const showConfirmPassword = ref(false);

const llmBusy = ref(false);
const llmError = ref("");
const llmInfo = ref("");
const llmMeta = ref<LlmSettings | null>(null);
const llmForm = reactive({
  apiBaseUrl: "",
  apiKey: "",
  clearApiKey: false,
  modelName: "",
});
const showApiKey = ref(false);
const modelPresets = [
  "claude-sonnet-4-5",
  "claude-opus-4-1",
  "claude-haiku-4-5",
];

const displayInitial = computed(() =>
  (profileForm.displayName || props.username || "U").slice(0, 1).toUpperCase(),
);

const llmStatusLabel = computed(() => {
  if (!llmMeta.value) return "正在读取模型配置…";
  if (llmMeta.value.hasApiKey && !llmForm.clearApiKey) {
    return `已配置自定义 API Key（${llmMeta.value.apiKeyHint || "已加密保存"}）`;
  }
  if (llmMeta.value.envFallbackAvailable) {
    return "使用服务端环境变量默认密钥";
  }
  return "尚未配置 API Key，配置后即可使用 AI 诊断";
});

const llmStatusTone = computed(() => {
  if (!llmMeta.value) return "muted";
  if ((llmMeta.value.hasApiKey && !llmForm.clearApiKey) || llmMeta.value.envFallbackAvailable) {
    return "good";
  }
  return "warn";
});

function syncProfile(next: UserProfile | null) {
  if (!next) return;
  profileForm.displayName = next.displayName ?? "";
  profileForm.avatarData = next.avatarData ?? "";
  profileForm.createdAt = next.createdAt ?? "";
}

function applyLlmMeta(data: LlmSettings) {
  llmMeta.value = data;
  llmForm.apiBaseUrl = data.apiBaseUrl;
  llmForm.modelName = data.modelName;
  llmForm.apiKey = "";
  llmForm.clearApiKey = false;
}

watch(
  () => props.profile,
  (next) => syncProfile(next),
);

onMounted(async () => {
  dialog.value?.showModal();
  try {
    const [latestProfile, latestLlm] = await Promise.all([
      getProfile(),
      getLlmSettings(),
    ]);
    syncProfile(latestProfile);
    emit("profileUpdated", latestProfile);
    applyLlmMeta(latestLlm);
  } catch (error) {
    const message = describe(error);
    if (tab.value === "profile") profileError.value = message;
    else llmError.value = message;
  }
});

async function handleAvatarPick(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file) return;
  profileError.value = "";
  profileInfo.value = "";
  if (!["image/png", "image/jpeg", "image/webp"].includes(file.type)) {
    profileError.value = "请选择 PNG、JPEG 或 WebP 格式的图片";
    return;
  }
  if (file.size > 5 * 1024 * 1024) {
    profileError.value = "图片大小不能超过 5 MB";
    return;
  }
  try {
    profileForm.avatarData = await resizeAvatar(file);
  } catch (error) {
    profileError.value = describe(error);
  }
}

async function resizeAvatar(file: File): Promise<string> {
  const url = URL.createObjectURL(file);
  try {
    const img = await new Promise<HTMLImageElement>((resolve, reject) => {
      const image = new Image();
      image.onload = () => resolve(image);
      image.onerror = () => reject(new Error("无法读取该图片文件"));
      image.src = url;
    });
    const size = 256;
    const canvas = document.createElement("canvas");
    canvas.width = size;
    canvas.height = size;
    const ctx = canvas.getContext("2d");
    if (!ctx) throw new Error("浏览器不支持图片裁剪");
    const side = Math.min(img.naturalWidth, img.naturalHeight);
    const sx = Math.floor((img.naturalWidth - side) / 2);
    const sy = Math.floor((img.naturalHeight - side) / 2);
    ctx.drawImage(img, sx, sy, side, side, 0, 0, size, size);
    const webp = canvas.toDataURL("image/webp", 0.88);
    if (webp.startsWith("data:image/webp") && webp.length <= 500_000) {
      return webp;
    }
    const png = canvas.toDataURL("image/png");
    if (png.length > 500_000) {
      throw new Error("裁剪后头像体积过大，请换一张图片");
    }
    return png;
  } finally {
    URL.revokeObjectURL(url);
  }
}

async function saveProfile() {
  if (profileBusy.value) return;
  profileBusy.value = true;
  profileError.value = "";
  profileInfo.value = "";
  try {
    const updated = await updateProfile({
      displayName: profileForm.displayName.trim(),
      avatarData: profileForm.avatarData,
    });
    syncProfile(updated);
    emit("profileUpdated", updated);
    profileInfo.value = "个人资料已保存";
  } catch (error) {
    profileError.value = describe(error);
  } finally {
    profileBusy.value = false;
  }
}

async function savePassword() {
  if (passwordBusy.value) return;
  passwordError.value = "";
  passwordInfo.value = "";
  if (passwordForm.newPassword.length < 8) {
    passwordError.value = "新密码长度至少为 8 位";
    return;
  }
  if (passwordForm.newPassword !== passwordForm.confirmPassword) {
    passwordError.value = "两次输入的新密码不一致";
    return;
  }
  passwordBusy.value = true;
  try {
    await changePassword(passwordForm.currentPassword, passwordForm.newPassword);
    passwordForm.currentPassword = "";
    passwordForm.newPassword = "";
    passwordForm.confirmPassword = "";
    showCurrentPassword.value = false;
    showNewPassword.value = false;
    showConfirmPassword.value = false;
    passwordInfo.value = "密码已更新，下次登录请使用新密码";
  } catch (error) {
    passwordError.value = describe(error);
  } finally {
    passwordBusy.value = false;
  }
}

async function saveLlm() {
  if (llmBusy.value) return;
  llmBusy.value = true;
  llmError.value = "";
  llmInfo.value = "";
  try {
    const updated = await updateLlmSettings({
      apiBaseUrl: llmForm.apiBaseUrl.trim(),
      apiKey: llmForm.apiKey.trim(),
      clearApiKey: llmForm.clearApiKey,
      modelName: llmForm.modelName.trim(),
    });
    applyLlmMeta(updated);
    showApiKey.value = false;
    llmInfo.value = "大模型配置已保存并立即生效";
    emit("llmUpdated");
  } catch (error) {
    llmError.value = describe(error);
  } finally {
    llmBusy.value = false;
  }
}

function formatDate(value: string) {
  if (!value) return "—";
  return new Date(value).toLocaleString("zh-CN", { hour12: false });
}
</script>

<template>
  <dialog
    ref="dialog"
    class="host-dialog account-dialog"
    aria-labelledby="account-dialog-title"
    @cancel.prevent="emit('close')"
  >
    <div class="dialog-heading account-dialog-head">
      <div class="account-tabs" role="tablist" aria-label="账号与设置">
        <button
          id="tab-profile"
          type="button"
          role="tab"
          :aria-selected="tab === 'profile'"
          :class="{ current: tab === 'profile' }"
          @click="tab = 'profile'"
        >
          <UserRound :size="15" /> 个人主页
        </button>
        <button
          id="tab-llm"
          type="button"
          role="tab"
          :aria-selected="tab === 'llm'"
          :class="{ current: tab === 'llm' }"
          @click="tab = 'llm'"
        >
          <SlidersHorizontal :size="15" /> 设置
        </button>
      </div>
      <h2 id="account-dialog-title" class="sr-only">
        {{ tab === "profile" ? "个人主页" : "大模型设置" }}
      </h2>
      <button
        type="button"
        class="icon-button"
        aria-label="关闭弹窗"
        @click="emit('close')"
      >
        <X :size="18" />
      </button>
    </div>

    <div v-show="tab === 'profile'" class="account-dialog-body" role="tabpanel" aria-labelledby="tab-profile">
      <section class="account-section">
        <div class="profile-hero">
          <div class="profile-avatar-wrap">
            <img
              v-if="profileForm.avatarData"
              :src="profileForm.avatarData"
              alt="当前头像"
              class="profile-avatar-img"
            />
            <span v-else class="profile-avatar-fallback" aria-hidden="true">
              {{ displayInitial }}
            </span>
          </div>
          <div class="profile-meta">
            <strong>{{ profileForm.displayName || username }}</strong>
            <span class="small mono">@{{ username }}</span>
            <span v-if="profileForm.createdAt" class="small">
              创建于 {{ formatDate(profileForm.createdAt) }}
            </span>
            <div class="row profile-avatar-actions">
              <input
                ref="avatarInput"
                type="file"
                class="hidden"
                accept="image/png,image/jpeg,image/webp"
                aria-label="上传头像文件"
                @change="handleAvatarPick"
              />
              <button
                type="button"
                class="small-btn"
                :disabled="profileBusy"
                @click="avatarInput?.click()"
              >
                <Camera :size="14" /> 更换头像
              </button>
              <button
                v-if="profileForm.avatarData"
                type="button"
                class="plain small-btn"
                :disabled="profileBusy"
                @click="profileForm.avatarData = ''"
              >
                <RotateCcw :size="14" /> 恢复默认
              </button>
            </div>
          </div>
        </div>

        <form class="account-form" @submit.prevent="saveProfile">
          <label>
            显示名称
            <input
              v-model="profileForm.displayName"
              maxlength="64"
              :disabled="profileBusy"
              placeholder="可选，默认显示账号用户名"
            />
          </label>
          <p v-if="profileError" class="alert" role="alert">{{ profileError }}</p>
          <p v-if="profileInfo" class="success" role="status">{{ profileInfo }}</p>
          <div class="account-form-actions">
            <button type="submit" class="primary" :disabled="profileBusy">
              <Check :size="15" /> {{ profileBusy ? "保存中…" : "保存资料" }}
            </button>
          </div>
        </form>
      </section>

      <section class="account-section">
        <div class="section-subhead">
          <KeyRound :size="15" />
          <h3>修改密码</h3>
        </div>
        <form class="account-form" @submit.prevent="savePassword">
          <label>
            当前密码
            <div class="login-password-control">
              <input
                v-model="passwordForm.currentPassword"
                :type="showCurrentPassword ? 'text' : 'password'"
                autocomplete="current-password"
                required
                maxlength="72"
                :disabled="passwordBusy"
              />
              <button
                type="button"
                class="login-password-toggle"
                :aria-label="showCurrentPassword ? '隐藏当前密码' : '显示当前密码'"
                @click="showCurrentPassword = !showCurrentPassword"
              >
                <EyeOff v-if="showCurrentPassword" :size="15" />
                <Eye v-else :size="15" />
                {{ showCurrentPassword ? "隐藏" : "显示" }}
              </button>
            </div>
          </label>
          <div class="two-fields">
            <label>
              新密码
              <div class="login-password-control compact-toggle">
                <input
                  v-model="passwordForm.newPassword"
                  :type="showNewPassword ? 'text' : 'password'"
                  autocomplete="new-password"
                  placeholder="至少 8 位"
                  required
                  minlength="8"
                  maxlength="72"
                  :disabled="passwordBusy"
                />
                <button
                  type="button"
                  class="login-password-toggle"
                  :aria-label="showNewPassword ? '隐藏新密码' : '显示新密码'"
                  @click="showNewPassword = !showNewPassword"
                >
                  <EyeOff v-if="showNewPassword" :size="15" />
                  <Eye v-else :size="15" />
                </button>
              </div>
            </label>
            <label>
              确认新密码
              <div class="login-password-control compact-toggle">
                <input
                  v-model="passwordForm.confirmPassword"
                  :type="showConfirmPassword ? 'text' : 'password'"
                  autocomplete="new-password"
                  required
                  minlength="8"
                  maxlength="72"
                  :disabled="passwordBusy"
                />
                <button
                  type="button"
                  class="login-password-toggle"
                  :aria-label="showConfirmPassword ? '隐藏确认密码' : '显示确认密码'"
                  @click="showConfirmPassword = !showConfirmPassword"
                >
                  <EyeOff v-if="showConfirmPassword" :size="15" />
                  <Eye v-else :size="15" />
                </button>
              </div>
            </label>
          </div>
          <p v-if="passwordError" class="alert" role="alert">{{ passwordError }}</p>
          <p v-if="passwordInfo" class="success" role="status">{{ passwordInfo }}</p>
          <div class="account-form-actions">
            <button type="submit" :disabled="passwordBusy">
              {{ passwordBusy ? "更新中…" : "更新密码" }}
            </button>
          </div>
        </form>
      </section>

      <section class="account-section account-signout-section">
        <div>
          <strong>退出当前账号</strong>
          <p class="small">退出后将清除本机登录凭据，服务器上的主机与会话会保留。</p>
        </div>
        <button
          type="button"
          class="danger account-signout-btn"
          @click="emit('signOut')"
        >
          <LogOut :size="15" /> 退出登录
        </button>
      </section>
    </div>

    <div v-show="tab === 'llm'" class="account-dialog-body" role="tabpanel" aria-labelledby="tab-llm">
      <section class="account-section">
        <div class="llm-status-banner" :class="llmStatusTone">
          <Sparkles :size="16" />
          <span>{{ llmStatusLabel }}</span>
        </div>

        <form class="account-form" @submit.prevent="saveLlm">
          <label>
            API 网址（Anthropic Base URL）
            <input
              v-model="llmForm.apiBaseUrl"
              type="url"
              maxlength="512"
              :disabled="llmBusy"
              :placeholder="llmMeta?.defaultBaseUrl || 'https://api.anthropic.com'"
              autocomplete="off"
              spellcheck="false"
            />
            <span class="small">
              支持官方地址或 Anthropic 兼容中转地址，留空则使用默认地址（{{
                llmMeta?.defaultBaseUrl || "https://api.anthropic.com"
              }}）。
            </span>
          </label>

          <label>
            API Key
            <div class="login-password-control">
              <input
                v-model="llmForm.apiKey"
                :type="showApiKey ? 'text' : 'password'"
                maxlength="512"
                :disabled="llmBusy || llmForm.clearApiKey"
                :placeholder="
                  llmForm.clearApiKey
                    ? '保存后将清除已保存的 Key'
                    : llmMeta?.hasApiKey
                      ? `已保存 (${llmMeta.apiKeyHint})，留空则保持不变`
                      : 'sk-ant-...'
                "
                autocomplete="off"
                spellcheck="false"
              />
              <button
                type="button"
                class="login-password-toggle"
                :disabled="llmForm.clearApiKey"
                :aria-label="showApiKey ? '隐藏 API Key' : '显示 API Key'"
                @click="showApiKey = !showApiKey"
              >
                <EyeOff v-if="showApiKey" :size="15" />
                <Eye v-else :size="15" />
                {{ showApiKey ? "隐藏" : "显示" }}
              </button>
            </div>
            <div v-if="llmMeta?.hasApiKey" class="row llm-key-actions">
              <span class="small">Key 使用 AES-GCM 加密存储，不会回传明文。</span>
              <button
                type="button"
                class="plain small-btn"
                :class="{ danger: !llmForm.clearApiKey }"
                :disabled="llmBusy"
                @click="
                  llmForm.clearApiKey = !llmForm.clearApiKey;
                  if (llmForm.clearApiKey) llmForm.apiKey = '';
                "
              >
                <Trash2 :size="13" />
                {{ llmForm.clearApiKey ? "撤销清除" : "清除已保存 Key" }}
              </button>
            </div>
          </label>

          <label>
            默认模型名称
            <input
              v-model="llmForm.modelName"
              maxlength="120"
              :disabled="llmBusy"
              :placeholder="llmMeta?.defaultModel || 'claude-sonnet-4-5'"
              autocomplete="off"
              spellcheck="false"
            />
            <div class="model-presets" role="group" aria-label="常用模型快捷填充">
              <button
                v-for="preset in modelPresets"
                :key="preset"
                type="button"
                class="preset-chip"
                :class="{ active: llmForm.modelName === preset }"
                :disabled="llmBusy"
                @click="llmForm.modelName = preset"
              >
                {{ preset }}
              </button>
            </div>
          </label>

          <p v-if="llmError" class="alert" role="alert">{{ llmError }}</p>
          <p v-if="llmInfo" class="success" role="status">{{ llmInfo }}</p>
          <div class="dialog-actions account-llm-actions">
            <button type="button" :disabled="llmBusy" @click="emit('close')">
              关闭
            </button>
            <button type="submit" class="primary" :disabled="llmBusy">
              <Check :size="15" /> {{ llmBusy ? "保存中…" : "保存模型设置" }}
            </button>
          </div>
        </form>
      </section>
    </div>
  </dialog>
</template>
