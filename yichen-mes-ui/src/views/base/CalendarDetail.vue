<template>
  <el-drawer v-model="visible" :title="title" size="860px" destroy-on-close>
    <el-tabs v-model="tab">
      <!-- ------------------------------------------------------------ 班次 -->
      <el-tab-pane label="班次" name="shifts">
        <div class="hint">
          不配班次时按「上班时间 + 每日工时」当作一个连续班次；配了班次就按班次排程，
          午休与班间空档不会被占用。保存是整表替换，删光即回到兜底单班。
        </div>
        <el-table :data="shifts" border size="small">
          <el-table-column label="编码" width="110">
            <template #default="{ row }"><el-input v-model="row.code" size="small" /></template>
          </el-table-column>
          <el-table-column label="名称" width="130">
            <template #default="{ row }"><el-input v-model="row.name" size="small" /></template>
          </el-table-column>
          <el-table-column label="开始" width="110">
            <template #default="{ row }">
              <el-input v-model="row.startTime" size="small" placeholder="HH:mm" maxlength="5" />
            </template>
          </el-table-column>
          <el-table-column label="时长(分)" width="120">
            <template #default="{ row }">
              <el-input-number v-model="row.minutes" :min="1" :max="1440" :step="30"
                               controls-position="right" size="small" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="结束" width="100">
            <template #default="{ row }"><span class="muted">{{ endText(row) }}</span></template>
          </el-table-column>
          <el-table-column label="启用" width="70">
            <template #default="{ row }"><el-switch v-model="row.enabled" /></template>
          </el-table-column>
          <el-table-column label="" width="60">
            <template #default="{ $index }">
              <el-button link type="danger" @click="shifts.splice($index, 1)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="actions">
          <el-button @click="addShift">添加班次</el-button>
          <el-button type="primary" :loading="savingShifts" @click="saveShifts">保存班次</el-button>
        </div>
      </el-tab-pane>

      <!-- ------------------------------------------------------------ 例外 -->
      <el-tab-pane label="日期例外" name="exceptions">
        <div class="hint">
          停班日会把「本来上班的那天」变成不排程；加班日可以指定几点开始、只上多少分钟（周末半天班）。
          同一日期再保存一次就是覆盖。
        </div>
        <div class="exc-form">
          <el-date-picker v-model="exc.date" type="date" format="YYYY-MM-DD" value-format="YYYY-MM-DD"
                          placeholder="日期" style="width: 150px" />
          <el-select v-model="exc.type" style="width: 130px">
            <el-option label="停班" value="OFF" />
            <el-option label="加班 / 调班" value="ON" />
          </el-select>
          <template v-if="exc.type === 'ON'">
            <el-input v-model="exc.overrideStartTime" placeholder="开始时刻" maxlength="5" style="width: 120px" />
            <el-input-number v-model="exc.workMinutes" :min="1" :max="1440" :step="30"
                             controls-position="right" placeholder="工时(分)" style="width: 140px" />
          </template>
          <el-input v-model="exc.remark" placeholder="备注" style="width: 160px" />
          <el-button type="primary" :loading="savingExc" @click="saveException">保存例外</el-button>
        </div>
        <el-table :data="exceptions" border size="small" empty-text="没有例外，全部按工作日与班次执行">
          <el-table-column prop="date" label="日期" width="120" />
          <el-table-column label="类型" width="110">
            <template #default="{ row }">
              <el-tag :type="row.type === 'OFF' ? 'info' : 'success'" size="small">
                {{ row.type === 'OFF' ? '停班' : '加班' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="开始时刻" width="100">
            <template #default="{ row }">{{ row.overrideStartTime || '按班次' }}</template>
          </el-table-column>
          <el-table-column label="可用工时" width="100" align="right">
            <template #default="{ row }">{{ row.type === 'OFF' ? '0' : (row.workMinutes ?? '按班次') }}</template>
          </el-table-column>
          <el-table-column prop="remark" label="备注" min-width="140" />
          <el-table-column label="" width="70">
            <template #default="{ row }">
              <el-button link type="danger" @click="removeException(row.date)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- ------------------------------------------------------------ 预览 -->
      <el-tab-pane label="14 天预览" name="preview">
        <div class="hint">
          这里是排程引擎真实算出来的区间。班次配错不会报错，只会把工序排到意外的时间——先看这里再排产。
        </div>
        <el-table :data="preview?.days || []" border size="small"
                  :row-class-name="({ row }: any) => (row.working ? '' : 'off-row')">
          <el-table-column prop="date" label="日期" width="120" />
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag :type="row.working ? 'success' : 'info'" size="small">
                {{ row.working ? '上班' : '不上班' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="可用工时" width="100" align="right">
            <template #default="{ row }">{{ row.minutes }} 分</template>
          </el-table-column>
          <el-table-column label="例外" width="90">
            <template #default="{ row }">
              <span v-if="row.exceptionType">{{ row.exceptionType === 'OFF' ? '停班' : '加班' }}</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="班次区间" min-width="300">
            <template #default="{ row }">
              <span v-if="!row.intervals.length" class="muted">—</span>
              <span v-for="(s, i) in row.intervals" :key="i" class="slot">{{ slotText(s) }}</span>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { calendarApi } from '@/api/base'

const props = defineProps<{ modelValue: boolean; calendar: any }>()
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>()

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v)
})
const title = computed(() =>
  `班次与例外 — ${props.calendar?.name || ''}（${props.calendar?.code || ''}）`)

const tab = ref('shifts')
const shifts = ref<any[]>([])
const savingShifts = ref(false)

const exceptions = ref<any[]>([])
const savingExc = ref(false)
const exc = ref<any>({ date: '', type: 'OFF', overrideStartTime: null, workMinutes: null, remark: '' })

const preview = ref<any>(null)

/** HH:mm；空值不算错（班次必须有，例外可空） */
const HHMM = /^([01]\d|2[0-3]):[0-5]\d$/

function endText(row: any) {
  if (!row.startTime || !row.minutes) return '—'
  const [h, m] = String(row.startTime).split(':').map(Number)
  const total = h * 60 + m + Number(row.minutes || 0)
  const day = Math.floor(total / 1440)
  const hh = String(Math.floor((total % 1440) / 60)).padStart(2, '0')
  const mm = String(total % 60).padStart(2, '0')
  return day > 0 ? `次日 ${hh}:${mm}` : `${hh}:${mm}`
}

function slotText(s: any) {
  const start = String(s.start).slice(11, 16)
  const end = String(s.end).slice(11, 16)
  const cross = String(s.start).slice(0, 10) !== String(s.end).slice(0, 10)
  return `${s.shiftName || s.shiftCode || '班次'} ${start}–${end}${cross ? '（跨夜）' : ''}`
}

function addShift() {
  shifts.value.push({
    code: `S${shifts.value.length + 1}`,
    name: `班次${shifts.value.length + 1}`,
    startTime: '08:00',
    minutes: 240,
    enabled: true
  })
}

async function loadShifts(id: string) {
  const data = await calendarApi.shifts(id) as any
  shifts.value = (data || []).map((s: any) => ({ ...s }))
}

async function saveShifts() {
  const id = props.calendar?.id
  if (!id) return
  for (const s of shifts.value) {
    if (!s.code) { ElMessage.warning('班次编码不能为空'); return }
    if (!s.startTime) { ElMessage.warning('班次开始时刻不能为空'); return }
    if (!HHMM.test(String(s.startTime))) { ElMessage.warning(`班次「${s.code}」开始时刻要写成 HH:mm，如 08:00`); return }
    if (!s.minutes) { ElMessage.warning('班次时长必须大于 0'); return }
  }
  savingShifts.value = true
  try {
    const saved = await calendarApi.saveShifts(id, shifts.value.map((s, i) => ({
      code: s.code, name: s.name || s.code, startTime: s.startTime, minutes: s.minutes,
      enabled: s.enabled !== false, seq: i + 1, remark: s.remark || null
    }))) as any
    shifts.value = (saved || []).map((s: any) => ({ ...s }))
    ElMessage.success('班次已保存，排程立即生效')
    await loadPreview(id)
  } catch { /* 拦截器已提示 */ } finally {
    savingShifts.value = false
  }
}

async function loadExceptions(id: string) {
  const data = await calendarApi.exceptions(id) as any
  exceptions.value = data || []
}

async function saveException() {
  const id = props.calendar?.id
  if (!id) return
  if (!exc.value.date) { ElMessage.warning('请选择日期'); return }
  if (exc.value.type === 'ON' && !exc.value.workMinutes) {
    ElMessage.warning('加班日必须填可用工时（分钟）')
    return
  }
  if (exc.value.type === 'ON' && exc.value.overrideStartTime && !HHMM.test(String(exc.value.overrideStartTime))) {
    ElMessage.warning('开始时刻要写成 HH:mm，如 13:00')
    return
  }
  savingExc.value = true
  try {
    await calendarApi.saveException(id, {
      date: exc.value.date,
      type: exc.value.type,
      overrideStartTime: exc.value.type === 'ON' ? exc.value.overrideStartTime : null,
      workMinutes: exc.value.type === 'ON' ? exc.value.workMinutes : null,
      remark: exc.value.remark || null
    })
    ElMessage.success('例外已保存')
    exc.value = { date: '', type: 'OFF', overrideStartTime: null, workMinutes: null, remark: '' }
    await loadExceptions(id)
    await loadPreview(id)
  } catch { /* 拦截器已提示 */ } finally {
    savingExc.value = false
  }
}

async function removeException(date: string) {
  const id = props.calendar?.id
  if (!id) return
  await calendarApi.removeException(id, date)
  ElMessage.success('已删除')
  await loadExceptions(id)
  await loadPreview(id)
}

async function loadPreview(id: string) {
  preview.value = await calendarApi.preview(id, { days: 14 })
}

async function reloadAll() {
  const id = props.calendar?.id
  if (!id) return
  await loadShifts(id)
  await loadExceptions(id)
  await loadPreview(id)
}

watch(() => props.modelValue, (open) => {
  if (open) {
    exc.value = { date: '', type: 'OFF', overrideStartTime: null, workMinutes: null, remark: '' }
    reloadAll()
  }
})
</script>

<style scoped>
.hint { font-size: 12px; color: var(--el-text-color-secondary); margin-bottom: 10px; line-height: 1.6; }
.actions { margin-top: 12px; display: flex; gap: 8px; }
.exc-form { display: flex; gap: 8px; margin-bottom: 12px; flex-wrap: wrap; }
.muted { color: var(--el-text-color-placeholder); }
.slot { display: inline-block; margin-right: 12px; font-variant-numeric: tabular-nums; }
:deep(.off-row) { background: var(--el-fill-color-lighter); }
</style>
