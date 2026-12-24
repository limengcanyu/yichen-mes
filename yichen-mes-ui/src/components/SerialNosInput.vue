<template>
  <div class="serial-nos-input">
    <el-alert type="info" :closable="false" show-icon class="tip">
      <template #title>
        本次完工 {{ expectedQty }} 台，需要 {{ expectedQty }} 个号
      </template>
      每行一个；也可从 Excel 复制一列直接粘贴（逗号、分号、顿号、空格、换行都当分隔符）。
    </el-alert>

    <el-input
      v-model="text"
      type="textarea"
      :rows="10"
      placeholder="SN20261224001&#10;SN20261224002"
      spellcheck="false"
    />

    <div class="counter" :class="{ bad: count !== expectedQty }">
      当前 {{ count }} 个<span v-if="count !== expectedQty">（与应填 {{ expectedQty }} 个不一致）</span>
      <span v-else class="ok">（数量一致）</span>
    </div>
    <div v-if="duplicates.length" class="dup">
      重复：{{ duplicates.join('、') }}
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'

/**
 * 完工序列号输入（M66，MES 侧独立实现）。
 *
 * 计数必须算「输入框里的草稿」而不是已提交值——ERP 侧 M65 踩过：
 * 用已确认的 modelValue 计数，粘贴一列号时永远显示「当前 0 个」。
 */
const props = defineProps<{ expectedQty: number }>()
const text = defineModel<string>({ default: '' })

const lines = computed(() =>
  text.value.split(/[\s,;，；、]+/).map(s => s.trim()).filter(Boolean)
)
const count = computed(() => lines.value.length)
const duplicates = computed(() => {
  const seen = new Set<string>()
  const dup = new Set<string>()
  for (const s of lines.value) {
    if (seen.has(s)) dup.add(s)
    seen.add(s)
  }
  return [...dup]
})

/** 交回后端：统一成逗号分隔串（后端会再解析一次，顺序即建桶顺序） */
function serialize(): string {
  return lines.value.join(',')
}

defineExpose({ serialize, count, duplicates })
</script>

<style scoped>
.tip { margin-bottom: 12px; }
.counter { margin-top: 8px; font-size: 13px; color: var(--el-text-color-regular); }
.counter.bad { color: var(--el-color-danger); }
.counter .ok { color: var(--el-color-success); }
.dup { margin-top: 4px; font-size: 12px; color: var(--el-color-danger); }
</style>
