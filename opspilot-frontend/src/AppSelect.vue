<script setup lang="ts" generic="T extends string | number">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId } from 'vue'
import { Check, ChevronDown } from 'lucide-vue-next'
const props = defineProps<{ options: { value: T; label: string; description?: string; disabled?: boolean }[]; label: string; disabled?: boolean; placeholder?: string }>()
const model = defineModel<T>({ required: true })
const id = useId()
const trigger = ref<HTMLButtonElement>()
const menu = ref<HTMLDivElement>()
const open = ref(false)
const active = ref(0)
const position = ref<Record<string,string>>({})
const chosen = computed(() => props.options.find(option => option.value === model.value))
let search = ''
let searchTimer: ReturnType<typeof setTimeout>
function close(restore = false) {
  menu.value?.hidePopover()
  open.value = false
  if (restore) trigger.value?.focus({ preventScroll: true })
}
function move(direction: number) {
  if (!props.options.length) return
  for (let count = 0; count < props.options.length; count++) {
    active.value = (active.value + direction + props.options.length) % props.options.length
    if (!props.options[active.value]?.disabled) break
  }
  nextTick(() => document.getElementById(`${id}-${active.value}`)?.scrollIntoView({ block: 'nearest' }))
}
function choose(index: number) {
  const option = props.options[index]
  if (!option || option.disabled) return
  model.value = option.value
  close(true)
}
async function show(last = false) {
  if (props.disabled || !props.options.length) return
  const rect = trigger.value!.getBoundingClientRect()
  const roomBelow = innerHeight - rect.bottom - 10
  const roomAbove = rect.top - 10
  const below = roomBelow >= Math.min(260, props.options.length * 43 + 12) || roomBelow >= roomAbove
  const maxHeight = Math.max(40, Math.min(300, below ? roomBelow : roomAbove))
  const width = Math.min(Math.max(rect.width, 180), innerWidth - 16)
  position.value = { position: 'fixed', margin: '0', width: `${width}px`, maxHeight: `${maxHeight}px`, left: `${Math.max(8, Math.min(rect.left, innerWidth - width - 8))}px`, ...(below ? { top: `${rect.bottom + 6}px` } : { bottom: `${innerHeight - rect.top + 6}px` }) }
  active.value = last ? props.options.length - 1 : Math.max(0, props.options.findIndex(option => option.value === model.value))
  if (props.options[active.value]?.disabled) move(1)
  menu.value?.showPopover()
  open.value = true
  await nextTick()
  menu.value?.focus({ preventScroll: true })
  document.getElementById(`${id}-${active.value}`)?.scrollIntoView({ block: 'nearest' })
}
function keys(event: KeyboardEvent) {
  if (event.key === 'Tab') { close(); return }
  if (event.key === 'Escape') { event.preventDefault(); close(true); return }
  if (['ArrowDown','ArrowUp','Home','End','Enter',' '].includes(event.key)) event.preventDefault()
  if (event.key === 'ArrowDown') move(1)
  else if (event.key === 'ArrowUp') move(-1)
  else if (event.key === 'Home') { active.value = props.options.length - 1; move(1) }
  else if (event.key === 'End') { active.value = 0; move(-1) }
  else if (event.key === 'Enter' || event.key === ' ') choose(active.value)
  else if (event.key.length === 1) {
    clearTimeout(searchTimer)
    search += event.key.toLowerCase()
    const found = props.options.findIndex(option => !option.disabled && option.label.toLowerCase().startsWith(search))
    if (found >= 0) active.value = found
    searchTimer = setTimeout(() => search = '', 700)
  }
}
function outsideScroll(event: Event) {
  if (open.value && (!(event.target instanceof Node) || !menu.value?.contains(event.target))) close()
}
function toggle(event: Event) { open.value = (event as ToggleEvent).newState === 'open' }
onMounted(() => { window.addEventListener('resize', outsideScroll); window.addEventListener('scroll', outsideScroll, true) })
onBeforeUnmount(() => { clearTimeout(searchTimer); window.removeEventListener('resize', outsideScroll); window.removeEventListener('scroll', outsideScroll, true) })
</script>

<template>
  <div class="app-select">
    <button ref="trigger" type="button" class="select-trigger" :disabled="disabled || !options.length" :aria-label="label" aria-haspopup="listbox" :aria-expanded="open" :aria-controls="id" @click="open ? close(true) : show()" @keydown.down.prevent="show()" @keydown.up.prevent="show(true)">
      <span>{{ chosen?.label ?? placeholder ?? '请选择' }}</span><ChevronDown :size="16" :class="{ rotated: open }" />
    </button>
    <div :id="id" ref="menu" popover="auto" class="select-menu" :style="position" role="listbox" :aria-label="label" :aria-activedescendant="`${id}-${active}`" tabindex="-1" @keydown="keys" @toggle="toggle">
      <div v-for="(option, index) in options" :id="`${id}-${index}`" :key="option.value" role="option" :aria-selected="option.value === model" :aria-disabled="option.disabled || undefined" class="select-option" :class="{ active: active === index, disabled: option.disabled }" @pointermove="!option.disabled && (active = index)" @click="choose(index)">
        <span><span class="select-option-label">{{ option.label }}</span><small v-if="option.description">{{ option.description }}</small></span><Check v-if="option.value === model" :size="16" />
      </div>
    </div>
  </div>
</template>

<style scoped>
.app-select { min-width: 0; width: 100%; }
.select-trigger { justify-content: space-between; width: 100%; min-height: 39px; padding: 8px 10px; background: #0e1622; border: 1px solid #34445a; color: #e4ebf4; font-weight: 400; }
.select-trigger > span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; text-align: left; }
.select-trigger:hover:not(:disabled) { background: #172435; border-color: #58718d; }
.select-trigger svg { color: #96a9c2; transition: transform .15s; }
.select-trigger .rotated { transform: rotate(180deg); }
.select-menu { inset: auto; padding: 5px; border: 1px solid #45556e; border-radius: 8px; background: #182332; color: #e4ebf4; box-shadow: 0 12px 35px #0008; overflow: auto; overscroll-behavior: contain; outline: none; color-scheme: dark; }
.select-option { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 9px 10px; border-radius: 5px; cursor: pointer; font-size: 14px; font-weight: 400; }
.select-option.active { background: #28415a; }
.select-option[aria-selected=true] { color: #96dffa; }
.select-option.disabled { opacity: .45; cursor: default; }
.select-option > span { min-width: 0; }
.select-option-label { display: block; overflow-wrap: anywhere; }
.select-option small { display: block; font-size: 12px; color: #9baec3; line-height: 1.5; margin-top: 3px; }
</style>
