<script lang="ts" setup>
import { computed, onBeforeUnmount, onMounted, ref, useId, watch } from "vue";

/** 多实例唯一 ARIA id，避免同页多个 GnSelect 的 listbox id 冲突（HALO-241/047） */
const listboxId = `gn-sel-listbox-${useId()}`;
const controlId = `gn-sel-ctrl-${useId()}`;

/** 勾选项：label 显示文本，value 实际值 */
export interface Option {
  label: string;
  value: string | number | undefined;
}

const props = defineProps<{
  modelValue: string | number | undefined;
  options: Option[];
  placeholder?: string;
  searchable?: boolean;
  disabled?: boolean;
  clearable?: boolean;
}>();
const emit = defineEmits<{
  (e: "update:modelValue", value: string | number | undefined): void;
  (e: "keyword-change", value: string): void;
}>();

const open = ref(false);
const keyword = ref("");
const root = ref<HTMLElement | null>(null);

const filtered = computed(() => {
  const list = props.options || [];
  const kw = (keyword.value || "").trim().toLowerCase();
  if (!props.searchable || !kw) return list;
  return list.filter((o) => String(o.label).toLowerCase().includes(kw));
});

const selectedLabel = computed(() => {
  const hit = (props.options || []).find((o) => o.value === props.modelValue);
  return hit ? hit.label : "";
});

function toggle() {
  if (props.disabled) return;
  open.value = !open.value;
  if (open.value) {
    keyword.value = "";
    setTimeout(() => {
      const el = root.value?.querySelector("input.gn-sel-search") as HTMLInputElement | null;
      if (el) el.focus();
    }, 0);
  }
}

function choose(opt: Option) {
  emit("update:modelValue", opt.value);
  open.value = false;
  keyword.value = "";
}

function clear() {
  emit("update:modelValue", undefined);
  open.value = false;
}

function onDocClick(e: MouseEvent) {
  if (root.value && !root.value.contains(e.target as Node)) {
    open.value = false;
  }
}
function onEsc(e: KeyboardEvent) {
  if (e.key === "Escape") open.value = false;
}
onMounted(() => {
  document.addEventListener("click", onDocClick);
  document.addEventListener("keydown", onEsc);
});
onBeforeUnmount(() => {
  document.removeEventListener("click", onDocClick);
  document.removeEventListener("keydown", onEsc);
});
watch(open, (v) => {
  if (!v) {
    keyword.value = "";
    emit("keyword-change", "");
  } else {
    emit("keyword-change", keyword.value);
  }
});
watch(keyword, (v) => emit("keyword-change", v));
watch(
  () => props.disabled,
  (v) => {
    if (v) open.value = false;
  }
);
</script>

<template>
  <div ref="root" class="gn-sel" :class="{ open, disabled }">
    <button
      type="button"
      class="gn-sel-ctrl"
      :disabled="disabled"
      :aria-expanded="open"
      aria-haspopup="listbox"
      :id="controlId"
      :aria-controls="listboxId"
      :aria-label="placeholder || '请选择'"
      @click="toggle"
    >
      <span class="gn-sel-val" :class="{ ph: !selectedLabel }">
        {{ selectedLabel || placeholder || "请选择" }}
      </span>
      <span
        v-if="clearable !== false && !disabled && modelValue !== undefined && modelValue !== ''"
        class="gn-sel-x"
        role="button"
        aria-label="清除选择"
        tabindex="-1"
        @click.stop="clear"
      >×</span>
      <span class="gn-sel-caret"></span>
    </button>
    <div v-if="open" class="gn-sel-menu">
      <input
        v-if="searchable"
        v-model="keyword"
        class="gn-sel-search"
        type="text"
        role="searchbox"
        aria-label="搜索选项"
        placeholder="搜索…"
        @keydown.stop
      />
      <div :id="listboxId" class="gn-sel-opts" role="listbox"
        :aria-labelledby="controlId" :aria-label="placeholder || '选项'">
        <button
          v-for="(opt, i) in filtered"
          :key="i"
          type="button"
          role="option"
          :aria-selected="opt.value === modelValue"
          class="gn-sel-opt"
          :class="{ sel: opt.value === modelValue }"
          @click="choose(opt)"
        >
          <span class="gn-sel-opt-label">{{ opt.label }}</span>
          <span v-if="opt.value === modelValue" class="gn-sel-check">✓</span>
        </button>
        <div v-if="filtered.length === 0" class="gn-sel-empty" role="status">无匹配项</div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.gn-sel { position: relative; min-width: 0; }
.gn-sel.disabled { opacity: .55; }
.gn-sel-ctrl { width: 100%; height: 34px; display: flex; align-items: center; gap: 6px;
  padding: 0 30px 0 11px; border: 1px solid #d8cbec; border-radius: 7px; background: #fff;
  color: #4a3a6a; font-size: 12px; text-align: left; cursor: pointer; position: relative;
  transition: border-color .15s, box-shadow .15s; }
.gn-sel.disabled .gn-sel-ctrl { cursor: not-allowed; background: #faf8fd; }
.gn-sel-ctrl:hover { border-color: #b9a5d1; }
.gn-sel.open .gn-sel-ctrl { border-color: #6d4f96; box-shadow: 0 0 0 3px rgba(109,79,150,.12); }
.gn-sel-val { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.gn-sel-val.ph { color: #a79bb9; }
.gn-sel-x { position: absolute; right: 26px; top: 5px; width: 18px; height: 18px; border: 0;
  border-radius: 50%; background: #f0eaf7; color: #8f8298; font-size: 13px; line-height: 18px; cursor: pointer; }
.gn-sel-x:hover { background: #e2d7f0; color: #6d4f96; }
.gn-sel-caret { position: absolute; right: 11px; top: 13px; width: 7px; height: 7px;
  border-right: 1.6px solid #9a8bab; border-bottom: 1.6px solid #9a8bab;
  transform: rotate(45deg); transition: transform .18s; pointer-events: none; }
.gn-sel.open .gn-sel-caret { transform: rotate(225deg); margin-top: 3px; }
.gn-sel-menu { position: absolute; left: 0; right: 0; top: calc(100% + 5px); z-index: 50;
  padding: 6px; border: 1px solid #e2d8ef; border-radius: 9px; background: #fff;
  box-shadow: 0 14px 34px rgba(74,58,106,.16); }
.gn-sel-search { width: 100%; height: 30px; padding: 0 9px; margin-bottom: 5px;
  border: 1px solid #e5dcf0; border-radius: 6px; background: #faf7fd; color: #4a3a6a;
  font-size: 12px; outline: none; }
.gn-sel-search:focus { border-color: #6d4f96; }
.gn-sel-opts { max-height: 210px; overflow: auto; }
.gn-sel-opt { width: 100%; display: flex; align-items: center; gap: 8px; padding: 7px 9px;
  border: 0; border-radius: 6px; background: transparent; color: #5a4a72; font-size: 12px;
  text-align: left; cursor: pointer; }
.gn-sel-opt:hover { background: #f4eefb; color: #4a3a6a; }
.gn-sel-opt.sel { background: #f2ebfa; color: #6d4f96; font-weight: 600; }
.gn-sel-opt-label { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.gn-sel-check { color: #6d4f96; font-size: 12px; }
.gn-sel-empty { padding: 12px; text-align: center; color: #a79bb9; font-size: 12px; }
</style>
