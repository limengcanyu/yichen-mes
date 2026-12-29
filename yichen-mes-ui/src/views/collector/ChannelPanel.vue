<template>
  <div>
    <div class="toolbar">
      <el-button type="primary" @click="openChannelCreate">新建通道</el-button>
      <el-button @click="loadChannels">刷新</el-button>
      <span class="hint">
        一条通道 = 一个数据源（Modbus 是「IP + 端口 + 站号」，OPC-UA 是「opc.tcp://主机:端口」）；
        MES 按通道间隔主动读点位，读到值转成 COUNT/SCRAP/STATE 后走与设备推送同一条链路（聚合冲账、状态区间、停机异常）。
      </span>
    </div>

    <el-table :data="channels" v-loading="loading" border class="channel-table">
      <el-table-column prop="name" label="通道" min-width="160" />
      <el-table-column label="协议" width="130">
        <template #default="{ row }">
          <el-tag :type="protocolTag(row.protocol)" size="small">{{ protocolName(row.protocol) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="地址" min-width="190">
        <template #default="{ row }">
          <span v-if="row.protocol === 'SIM'" class="muted">本地模拟，不连硬件</span>
          <span v-else-if="row.protocol === 'OPC_UA'">
            opc.tcp://{{ row.host }}:{{ row.port }}
            <el-tag v-if="row.hasConfig" size="small" type="warning" class="cred-tag">凭据</el-tag>
          </span>
          <span v-else>{{ row.host }}:{{ row.port }} · 站号 {{ row.unitId }}</span>
        </template>
      </el-table-column>
      <el-table-column label="采集间隔" width="110" align="right">
        <template #default="{ row }">{{ (row.pollIntervalMs / 1000).toFixed(0) }} 秒</template>
      </el-table-column>
      <el-table-column prop="pointCount" label="点位" width="80" align="right" />
      <el-table-column label="健康度" width="150">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusName(row.status) }}</el-tag>
          <span v-if="row.failCount" class="muted fail-count">失败 {{ row.failCount }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="lastOkAt" label="最近成功" min-width="170">
        <template #default="{ row }">{{ formatDateTime(row.lastOkAt, true, '—') }}</template>
      </el-table-column>
      <el-table-column label="最近错误" min-width="220">
        <template #default="{ row }">
          <el-tooltip v-if="row.lastError" :content="row.lastError" placement="top">
            <span class="error-text">{{ row.lastError }}</span>
          </el-tooltip>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="330" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openPoints(row)">点位</el-button>
          <el-button link type="primary" @click="handleTest(row)">测试连接</el-button>
          <el-button link type="primary" @click="handlePoll(row)">立即采集</el-button>
          <el-button link type="primary" @click="openChannelEdit(row)">编辑</el-button>
          <el-button link :type="row.status === 'PAUSED' ? 'success' : 'warning'" @click="toggleChannel(row)">
            {{ row.status === 'PAUSED' ? '启用' : '停用' }}
          </el-button>
          <el-button link type="danger" @click="removeChannel(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 通道表单 -->
    <el-dialog v-model="channelVisible" :title="channelForm.id ? '编辑通道' : '新建通道'" width="600px">
      <el-form :model="channelForm" label-width="110px">
        <el-form-item label="名称" required>
          <el-input v-model="channelForm.name" placeholder="如 一号线 PLC-01" />
        </el-form-item>
        <el-form-item label="协议" required>
          <el-select v-model="channelForm.protocol" style="width: 100%" @change="onProtocolChange">
            <el-option label="Modbus TCP（真实 PLC）" value="MODBUS_TCP" />
            <el-option label="OPC-UA（服务端，None/匿名或用户名）" value="OPC_UA" />
            <el-option label="模拟（不连硬件，用于演示/验收）" value="SIM" />
          </el-select>
        </el-form-item>
        <template v-if="isNetworkProtocol">
          <el-form-item label="IP / 主机" required>
            <el-input v-model="channelForm.host" :placeholder="hostPlaceholder" />
          </el-form-item>
          <el-form-item label="端口">
            <el-input-number v-model="channelForm.port" :min="1" :max="65535" style="width: 160px" />
            <span class="unit">{{ channelForm.protocol === 'OPC_UA' ? 'OPC-UA 默认 4840' : 'Modbus TCP 默认 502' }}</span>
          </el-form-item>
          <el-form-item v-if="channelForm.protocol === 'MODBUS_TCP'" label="站号">
            <el-input-number v-model="channelForm.unitId" :min="0" :max="255" style="width: 160px" />
            <span class="unit">一条通道只对应一个从站</span>
          </el-form-item>
          <el-alert
            v-if="channelForm.protocol === 'OPC_UA'"
            type="info"
            :closable="false"
            show-icon
            class="opcua-tip"
            title="只支持 SecurityPolicy.None + 匿名/用户名；跨网段请走 VPN 或现场网关，MES 不做证书与加密端点。"
          />
        </template>
        <el-form-item label="超时毫秒">
          <el-input-number v-model="channelForm.timeoutMs" :min="100" :max="10000" :step="100" style="width: 160px" />
        </el-form-item>
        <el-form-item label="采集间隔">
          <el-input-number v-model="channelForm.pollIntervalMs" :min="1000" :max="3600000" :step="1000" style="width: 160px" />
          <span class="unit">毫秒；实际间隔不小于扫描周期</span>
        </el-form-item>
        <el-form-item label="连续失败阈值">
          <el-input-number v-model="channelForm.maxFail" :min="1" :max="20" style="width: 160px" />
          <span class="unit">连续失败这么多次标故障（仍会继续尝试）</span>
        </el-form-item>
        <el-form-item :label="channelForm.protocol === 'OPC_UA' ? '用户凭据' : '高级配置'">
          <el-input
            v-model="channelForm.config"
            type="textarea"
            :rows="3"
            :placeholder="configPlaceholder"
          />
          <div v-if="channelForm.protocol === 'OPC_UA'" class="unit-block">
            匿名访问留空，如 {"user":"op","password":"***"}（加密存储）；
            <el-tag v-if="channelForm.hasConfig" size="small" type="warning">当前已配置</el-tag>
            编辑时留空 = 不改凭据；填四个字符 "{}" 或点「清空凭据」= 回到匿名。
            <el-button v-if="channelForm.hasConfig" link type="danger" size="small" @click="clearCredentials">
              清空凭据
            </el-button>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="channelVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveChannel">保存</el-button>
      </template>
    </el-dialog>

    <!-- 点位抽屉 -->
    <el-drawer v-model="pointVisible" :title="`点位 · ${currentChannel?.name || ''}`" size="76%">
      <div class="toolbar">
        <el-button type="primary" @click="openPointCreate">新建点位</el-button>
        <span class="hint">{{ addressHint }}</span>
      </div>
      <el-table :data="points" v-loading="pointLoading" border size="small" class="point-table">
        <el-table-column prop="name" label="点位" min-width="140" />
        <el-table-column label="语义" width="90">
          <template #default="{ row }">{{ semanticName(row.semantic) }}</template>
        </el-table-column>
        <el-table-column prop="address" label="地址" width="140" />
        <el-table-column label="绑定设备" min-width="170">
          <template #default="{ row }">
            <span v-if="row.equipmentCode">{{ row.equipmentCode }} {{ row.equipmentName }}</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="计数方式" width="110">
          <template #default="{ row }">
            {{ row.semantic === 'STATE' ? '状态' : row.counterMode === 'LEVEL' ? '脉冲' : '累计差值' }}
          </template>
        </el-table-column>
        <el-table-column label="最近值" width="100">
          <template #default="{ row }">{{ row.lastValue ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="稳定状态" width="100">
          <template #default="{ row }">{{ row.lastStableState || '—' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'" size="small">
              {{ row.status === 'ENABLED' ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="最近错误" min-width="180">
          <template #default="{ row }">
            <span :class="row.lastError ? 'error-text' : 'muted'">{{ row.lastError || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="200" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openPointEdit(row)">编辑</el-button>
            <el-button link :type="row.status === 'ENABLED' ? 'warning' : 'success'" @click="togglePoint(row)">
              {{ row.status === 'ENABLED' ? '停用' : '启用' }}
            </el-button>
            <el-button link type="danger" @click="removePoint(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>

    <!-- 点位表单 -->
    <el-dialog v-model="pointFormVisible" :title="pointForm.id ? '编辑点位' : '新建点位'" width="640px">
      <el-form :model="pointForm" label-width="110px">
        <el-form-item label="名称" required>
          <el-input v-model="pointForm.name" placeholder="如 合格计数 / 运行信号" />
        </el-form-item>
        <el-form-item label="绑定设备" required>
          <el-select v-model="pointForm.collectorDeviceId" filterable style="width: 100%" placeholder="读到的值算到哪台设备上">
            <el-option v-for="d in devices" :key="d.id" :label="d.docNo" :value="d.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="语义" required>
          <el-select v-model="pointForm.semantic" style="width: 100%">
            <el-option label="合格计数" value="COUNT" />
            <el-option label="报废计数" value="SCRAP" />
            <el-option label="设备状态" value="STATE" />
          </el-select>
        </el-form-item>
        <el-form-item label="地址" required>
          <el-input v-model="pointForm.address" :placeholder="pointAddressPlaceholder" />
        </el-form-item>
        <el-form-item label="数据类型">
          <el-select v-model="pointForm.dataType" style="width: 100%">
            <el-option v-for="t in dataTypes" :key="t" :label="t" :value="t" />
          </el-select>
          <div v-if="isOpcUa" class="unit-block">
            OPC-UA 以服务端返回的 Variant 类型为准，这里只作登记；Boolean 自动转 1/0 供状态映射使用。
          </div>
        </el-form-item>
        <el-form-item v-if="isWordType && !isOpcUa" label="字序">
          <el-switch v-model="pointForm.littleWord" active-text="低字在前" inactive-text="高字在前" />
        </el-form-item>
        <template v-if="pointForm.semantic !== 'STATE'">
          <el-form-item label="计数方式">
            <el-radio-group v-model="pointForm.counterMode">
              <el-radio-button label="DELTA">累计差值</el-radio-button>
              <el-radio-button label="LEVEL">脉冲边沿</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item v-if="pointForm.counterMode === 'LEVEL'" label="每次脉冲">
            <el-input-number v-model="pointForm.pulseQty" :min="0.0001" :step="1" style="width: 160px" />
            <span class="unit">一个脉冲代表几件</span>
          </el-form-item>
        </template>
        <template v-else>
          <el-form-item label="状态映射" required>
            <el-input v-model="pointForm.stateMap" placeholder="0=RUNNING,1=DOWN,2=IDLE" />
          </el-form-item>
        </template>
        <el-form-item label="换算系数">
          <el-input-number v-model="pointForm.scaleFactor" :min="0.0001" :step="0.1" style="width: 160px" />
          <span class="unit">读数 × 系数（累计差值只乘系数）</span>
        </el-form-item>
        <template v-if="currentChannel?.protocol === 'SIM'">
          <el-form-item label="模拟方式">
            <el-select v-model="pointForm.simMode" style="width: 100%">
              <el-option label="递增（每轮加步长）" value="INCREMENT" />
              <el-option label="开关切换（状态点位）" value="TOGGLE" />
              <el-option label="恒定" value="FIXED" />
            </el-select>
          </el-form-item>
          <el-form-item label="模拟值">
            <el-input-number v-model="pointForm.simValue" :step="1" style="width: 160px" />
            <span class="unit">递增的起点 / 恒定的读数</span>
          </el-form-item>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="pointFormVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="savePoint">保存</el-button>
      </template>
    </el-dialog>

    <!-- 测试/采集结果 -->
    <el-dialog v-model="probeVisible" :title="probeTitle" width="720px">
      <el-alert :type="probe?.ok ? 'success' : 'error'" :closable="false" :title="probe?.message || ''" show-icon />
      <el-table :data="probe?.points || []" border size="small" class="probe-table">
        <el-table-column prop="name" label="点位" min-width="140" />
        <el-table-column prop="address" label="地址" width="130" />
        <el-table-column prop="raw" label="原始读数" width="110" align="right" />
        <el-table-column prop="value" label="换算值" width="110" align="right" />
        <el-table-column prop="error" label="说明" min-width="200">
          <template #default="{ row }">
            <span :class="row.error ? 'error-text' : 'muted'">{{ row.error || '正常' }}</span>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { ElMessage, ElMessageBox } from 'element-plus'
import { collectorApi } from '@/api/collector'

const channels = ref<any[]>([])
const points = ref<any[]>([])
const devices = ref<any[]>([])
const loading = ref(false)
const pointLoading = ref(false)
const saving = ref(false)
const channelVisible = ref(false)
const pointVisible = ref(false)
const pointFormVisible = ref(false)
const probeVisible = ref(false)
const probe = ref<any>(null)
const probeTitle = ref('测试连接')
const currentChannel = ref<any>(null)

const dataTypes = ['BOOL', 'INT16', 'UINT16', 'INT32', 'UINT32', 'FLOAT32']

const emptyChannel = () => ({
  id: null as number | null,
  name: '',
  protocol: 'MODBUS_TCP',
  host: '',
  port: 502,
  unitId: 1,
  timeoutMs: 1000,
  pollIntervalMs: 5000,
  maxFail: 3,
  status: 'ACTIVE',
  config: ''
})
const channelForm = ref<any>(emptyChannel())

const emptyPoint = () => ({
  id: null as number | null,
  name: '',
  collectorDeviceId: null as number | null,
  semantic: 'COUNT',
  address: 'HOLDING:0',
  dataType: 'UINT16',
  littleWord: false,
  counterMode: 'DELTA',
  scaleFactor: 1,
  valueOffset: 0,
  pulseQty: 1,
  stateMap: '0=RUNNING,1=DOWN',
  simMode: 'INCREMENT',
  simValue: 0,
  status: 'ENABLED'
})
const pointForm = ref<any>(emptyPoint())

const isWordType = computed(() => ['INT32', 'UINT32', 'FLOAT32'].includes(pointForm.value.dataType))
const isOpcUa = computed(() => currentChannel.value?.protocol === 'OPC_UA')
const isNetworkProtocol = computed(
  () => channelForm.value.protocol === 'MODBUS_TCP' || channelForm.value.protocol === 'OPC_UA'
)
const hostPlaceholder = computed(() =>
  channelForm.value.protocol === 'OPC_UA' ? '192.168.1.20（只填主机/IP，不要带 opc.tcp://）' : '192.168.1.10'
)
const configPlaceholder = computed(() =>
  channelForm.value.protocol === 'OPC_UA'
    ? '留空 = 匿名且不修改；如 {"user":"op","password":"***"}'
    : '留空表示不修改。JSON，如 {"retries":2}'
)
const addressHint = computed(() =>
  isOpcUa.value
    ? '点位地址是 OPC-UA 的 NodeId：ns=2;s=Tag0101 / ns=3;i=1001，大小写敏感，不做大写化'
    : '点位地址格式：COIL:5 / DISCRETE:2 / HOLDING:100 / INPUT:0（0 基址）'
)
const pointAddressPlaceholder = computed(() => (isOpcUa.value ? 'ns=2;s=Tag0101' : 'HOLDING:100'))

function protocolName(protocol: string) {
  if (protocol === 'SIM') return '模拟'
  if (protocol === 'OPC_UA') return 'OPC-UA'
  if (protocol === 'MODBUS_TCP') return 'Modbus TCP'
  return protocol
}
function protocolTag(protocol: string) {
  if (protocol === 'SIM') return 'info'
  if (protocol === 'OPC_UA') return 'warning'
  return 'success'
}
function clearCredentials() {
  channelForm.value.config = '{}'
  ElMessage.info('保存后该通道将改回匿名访问')
}
function onProtocolChange(protocol: string) {
  // 端口跟着协议回到默认值：Modbus 502、OPC-UA 4840
  if (protocol === 'MODBUS_TCP') channelForm.value.port = 502
  if (protocol === 'OPC_UA') channelForm.value.port = 4840
}

function statusName(status: string) {
  if (status === 'PAUSED') return '已停用'
  if (status === 'FAULT') return '故障'
  return '正常'
}
function statusType(status: string) {
  if (status === 'PAUSED') return 'info'
  if (status === 'FAULT') return 'danger'
  return 'success'
}
function semanticName(semantic: string) {
  if (semantic === 'SCRAP') return '报废'
  if (semantic === 'STATE') return '状态'
  return '合格'
}

async function loadChannels() {
  loading.value = true
  try {
    channels.value = (await collectorApi.channels()) as any
  } finally {
    loading.value = false
  }
}

async function loadDevices() {
  devices.value = (await collectorApi.devices()) as any
}

async function loadPoints() {
  if (!currentChannel.value) return
  pointLoading.value = true
  try {
    points.value = (await collectorApi.points(currentChannel.value.id)) as any
  } finally {
    pointLoading.value = false
  }
}

function openChannelCreate() {
  channelForm.value = emptyChannel()
  channelVisible.value = true
}

function openChannelEdit(row: any) {
  channelForm.value = {
    id: row.id,
    name: row.name,
    protocol: row.protocol,
    host: row.host,
    port: row.port,
    unitId: row.unitId,
    timeoutMs: row.timeoutMs,
    pollIntervalMs: row.pollIntervalMs,
    maxFail: row.maxFail,
    status: row.status === 'FAULT' ? 'ACTIVE' : row.status,
    config: '',
    hasConfig: !!row.hasConfig
  }
  channelVisible.value = true
}

async function saveChannel() {
  if (!channelForm.value.name) {
    ElMessage.warning('通道名称必填')
    return
  }
  saving.value = true
  try {
    const payload: any = {
      name: channelForm.value.name,
      protocol: channelForm.value.protocol,
      host: isNetworkProtocol.value ? channelForm.value.host : null,
      port: isNetworkProtocol.value ? channelForm.value.port : null,
      unitId: channelForm.value.protocol === 'MODBUS_TCP' ? channelForm.value.unitId : null,
      timeoutMs: channelForm.value.timeoutMs,
      pollIntervalMs: channelForm.value.pollIntervalMs,
      maxFail: channelForm.value.maxFail,
      status: channelForm.value.status,
      config: channelForm.value.config || null
    }
    if (channelForm.value.id) {
      await collectorApi.updateChannel(channelForm.value.id, payload)
      ElMessage.success('已保存')
    } else {
      await collectorApi.createChannel(payload)
      ElMessage.success('已新建通道，接下来在「点位」里加要读的地址')
    }
    channelVisible.value = false
    await loadChannels()
  } finally {
    saving.value = false
  }
}

async function toggleChannel(row: any) {
  const next = row.status === 'PAUSED' ? 'ACTIVE' : 'PAUSED'
  await collectorApi.updateChannel(row.id, {
    name: row.name,
    protocol: row.protocol,
    host: row.host,
    port: row.port,
    unitId: row.protocol === 'MODBUS_TCP' ? row.unitId : null,
    timeoutMs: row.timeoutMs,
    pollIntervalMs: row.pollIntervalMs,
    maxFail: row.maxFail,
    status: next,
    config: null
  })
  ElMessage.success(next === 'PAUSED' ? '已停用（不再轮询）' : '已启用')
  await loadChannels()
}

async function removeChannel(row: any) {
  try {
    await ElMessageBox.confirm(`删除通道「${row.name}」？通道下还有点位时不允许删除。`, '删除通道', { type: 'warning' })
  } catch {
    return
  }
  await collectorApi.removeChannel(row.id)
  ElMessage.success('已删除')
  await loadChannels()
}

async function handleTest(row: any) {
  probeTitle.value = `测试连接 · ${row.name}`
  probe.value = await collectorApi.testChannel(row.id)
  probeVisible.value = true
}

async function handlePoll(row: any) {
  probeTitle.value = `立即采集 · ${row.name}`
  probe.value = await collectorApi.pollChannel(row.id)
  probeVisible.value = true
  await loadChannels()
}

async function openPoints(row: any) {
  currentChannel.value = row
  pointVisible.value = true
  await loadPoints()
}

function openPointCreate() {
  pointForm.value = emptyPoint()
  pointForm.value.collectorDeviceId = devices.value[0]?.id || null
  if (currentChannel.value?.protocol === 'SIM') {
    pointForm.value.simMode = 'INCREMENT'
  }
  pointFormVisible.value = true
}

function openPointEdit(row: any) {
  pointForm.value = {
    id: row.id,
    name: row.name,
    collectorDeviceId: row.collectorDeviceId,
    semantic: row.semantic,
    address: row.address,
    dataType: row.dataType,
    littleWord: !!row.littleWord,
    counterMode: row.counterMode || 'DELTA',
    scaleFactor: row.scaleFactor ?? 1,
    valueOffset: row.valueOffset ?? 0,
    pulseQty: row.pulseQty ?? 1,
    stateMap: row.stateMap || '0=RUNNING,1=DOWN',
    simMode: row.simMode || 'INCREMENT',
    simValue: row.simValue ?? 0,
    status: row.status
  }
  pointFormVisible.value = true
}

async function savePoint() {
  if (!pointForm.value.name || !pointForm.value.collectorDeviceId || !pointForm.value.address) {
    ElMessage.warning('名称、绑定设备、地址必填')
    return
  }
  saving.value = true
  try {
    const payload: any = {
      channelId: currentChannel.value.id,
      collectorDeviceId: pointForm.value.collectorDeviceId,
      name: pointForm.value.name,
      semantic: pointForm.value.semantic,
      address: pointForm.value.address,
      dataType: pointForm.value.dataType,
      littleWord: pointForm.value.littleWord,
      counterMode: pointForm.value.counterMode,
      scaleFactor: pointForm.value.scaleFactor,
      valueOffset: pointForm.value.valueOffset,
      pulseQty: pointForm.value.pulseQty,
      stateMap: pointForm.value.semantic === 'STATE' ? pointForm.value.stateMap : null,
      simMode: pointForm.value.simMode,
      simValue: pointForm.value.simValue,
      status: pointForm.value.status
    }
    if (pointForm.value.id) {
      await collectorApi.updatePoint(pointForm.value.id, payload)
      ElMessage.success('已保存')
    } else {
      await collectorApi.createPoint(payload)
      ElMessage.success('已新建点位')
    }
    pointFormVisible.value = false
    await Promise.all([loadPoints(), loadChannels()])
  } finally {
    saving.value = false
  }
}

async function togglePoint(row: any) {
  await collectorApi.changePointStatus(row.id, row.status === 'ENABLED' ? 'DISABLED' : 'ENABLED')
  ElMessage.success('已更新状态')
  await loadPoints()
}

async function removePoint(row: any) {
  try {
    await ElMessageBox.confirm(`删除点位「${row.name}」？`, '删除点位', { type: 'warning' })
  } catch {
    return
  }
  await collectorApi.removePoint(row.id)
  ElMessage.success('已删除')
  await Promise.all([loadPoints(), loadChannels()])
}

onMounted(async () => {
  await Promise.all([loadChannels(), loadDevices()])
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
}
.hint {
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
.unit {
  margin-left: 10px;
  color: #909399;
  font-size: 12px;
}
.muted {
  color: #a8abb2;
}
.error-text {
  color: #f56c6c;
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: middle;
}
.fail-count {
  margin-left: 6px;
  font-size: 12px;
}
.probe-table {
  margin-top: 12px;
}
.cred-tag {
  margin-left: 6px;
}
.opcua-tip {
  margin: 0 0 14px 110px;
}
.unit-block {
  width: 100%;
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
</style>
