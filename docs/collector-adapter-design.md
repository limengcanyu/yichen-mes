# M33 采集通道与点位（PLC 直采）设计

> 状态：设计待确认（2026-12-22）
> 前置：M9-A 采集网关（设备推送信号）、M9-B 设备口径 OEE（状态区间）
> 目标：让 MES **主动**从 PLC/设备读点位，而不是只能等设备 POST。首个协议 `MODBUS_TCP`，另加 `SIM` 模拟协议用于演示与验收；`OPC_UA` 预留 SPI（M34）。

## 1. 现状与缺口

### 1.1 已有什么

- `md_collector_device`（全局表，`appKey + secret`，HMAC 认证）登记「一台设备接入 MES 采集」，绑 `equipment_id` / `station_id`、`batch_size`、`flush_seconds`。
- `dev_signal`（幂等键 `tenant + device + signal_id`）落原始流水；`CollectorSignalServiceImpl.ingest(device, batch)` 一条链路做完全部下游：
  - `COUNT/SCRAP` → 找该设备的 `IN_PROGRESS` 工序任务 → 累加 `dev_counter` → 够批量/够久立刻冲账报工；
  - `STATE` → 更新 `base_equipment.status` + `dev_state_span` 开新关旧 + `DOWN` 自动开停机异常、`RUNNING/IDLE` 自动关。
- `CollectorFlushJob` 跨租户扫桶兜底冲账（`InterceptorIgnoreHelper` + 逐条 `TenantContext.setTenantId`）。
- 设备口径 OEE 已按 `dev_state_span` 真实运行/停机算（M9-B 完成）。

### 1.2 缺口（本轮要补的）

1. **只有推送、没有拉取**：现在的入口是 `POST /api/v1/collector/signals`，数据必须由设备/网关主动上报。现场大多数 PLC 不会主动 HTTP，常规做法是 MES 侧去读寄存器。
2. **没有「点位」概念**：协议层需要的「读哪个寄存器、怎么换算成件数/状态」无处配置，只能写死在设备侧。
3. **没有通道健康度**：读不到 PLC 时没有任何可见信号（现在只能从「设备长时间无信号」间接猜）。

### 1.3 明确不对标（避免走上 Kepware/Ignition 的路）

不做通用 OPC 服务器、不做协议路由、不做树形 Tag 命名空间、不做历史库；只做「按配置读点位 → 转成既有三种信号」。对标关系：SAP 的 PCo agent、Odoo 的 IoT Box 都只是「把现场值变成业务事件」的薄层，MES 侧的语义仍在 `dev_signal` 上。

## 2. 设计决策

### D1 适配器内嵌在 `yichen-mes-collector`，不另起进程

轮询器读到值后**构造 `SignalItem` 直接调既有 `CollectorSignalService.ingest(device, batch)`**。理由：状态区间、聚合桶、停机异常、自动报工、幂等五条链路全在 `ingest` 里，绕过它就是复制五份逻辑，且两边必然漂移。

代价：MES 进程必须能网络访问 PLC（现场通常同网段）。将来若要跨网段/上云，把 `CollectorProtocolClient` SPI 拆成独立 agent 即可，本轮的通道/点位配置与 ingest 调用点都能复用。

### D2 点位挂在「采集设备」上，不新建信号主体

`dev_point.collector_device_id → md_collector_device.id`，这样适配器拿到的 `device` 对象就是 `ingest` 需要的那个，`dev_signal.device_id`、幂等索引、`matchTask(device)` 全部零改动。

一台设备同时「能推也能轮」是允许的（比如老设备推计数、新设备轮状态），但**同一个点位不允许既配通道又让设备侧推**——这属配置错误，靠文档约定，不做程序检测（检测不出「设备侧推的是同一个物理点」）。

### D3 两张新表

- `dev_channel`：怎么读（协议、连接参数密文、间隔、超时、健康度）。
- `dev_point`：读什么（设备、语义、地址、数据类型、换算、状态映射、上次值）。

通道与点位是 1:N。**一条通道 = 一个物理从站**（`host + port + unit_id`），一条 Modbus TCP 连一台 PLC；同一台 PLC 管多个工位时，点位逐个指定设备，仍然是一条通道。两台 PLC 就是两条通道（哪怕同一个 IP、不同 `unit_id`）——把 `unit_id` 放到点位级能让一条连接读多个从站，但「一台设备到底是哪条连接上的哪个点」会变成两维查找，健康度也没法按设备说清，不值得。

### D4 语义仍是 `COUNT / SCRAP / STATE` 三种，不新造 `RUN`

`ingest` 已定这三种，`RUNNING/IDLE` 由 `STATE` 表达。新增第四种类型要改 ingest、`dev_signal`、前端三处，却没有新增表达能力。

### D5 计数器两种读取模式：`DELTA` 与 `LEVEL`

| 模式 | 含义 | 增量算法 |
|------|------|----------|
| `DELTA` | PLC 里是累计值（如 `D100` 累计件数） | `cur - last_value`；`cur < last_value`（清零/换班）按 `cur` 计；`cur == last` 不发信号 |
| `LEVEL` | PLC 里是脉冲/布尔（如 `M10` 每件闪一次） | **只在 `0 → 非 0` 边沿**记 `pulse_qty`（默认 1）；保持为 1 不重复计数 |

`last_value` 落 `dev_point`（跨重启不丢；写回时检查 `updateById` 返回行数，0 行说明被并发改过，本轮跳过该点，坑 52）。`LEVEL` 的边沿判断也靠它：`last=0 且 cur≠0` 才计数，`last≠0 且 cur≠0` 说明脉冲还没复位，本轮不记——**没有这条，一个一直保持 1 的线圈会每个轮询周期都产出一件**。

### D6 状态去抖：连续 2 次读到同一新状态才落信号

内存 `Map<pointId, 候选状态>`，两次一致才发。落库的 `dev_point.last_stable_state` 保证重启后不会把「重启前已确认的状态」再发一遍（ingest 对同状态幂等，重复发不会造垃圾，但会白写流水）。

不做时间窗去抖（`debounce_ms`）：离散制造的状态抖动多是「读请求偶发超时被当成 DOWN」，靠 D11 的「单点读失败不改状态」已经挡住；再叠时间窗会让真实停机晚 1 个点才被记录。

### D7 协议 SPI

```java
public interface CollectorProtocolClient {
    String protocol();                                  // MODBUS_TCP / SIM
    void test(ChannelConfig config, List<PointConfig> points) throws Exception;   // 连通性 + 逐点读一次
    Map<Long, BigDecimal> read(ChannelConfig config, List<PointConfig> points) throws Exception; // pointId → 原值
}
```

`Map` 里缺席的点 = 本次没读到（不是 0）。上层据此跳过而不是写 0（坑 60：0 金额/0 值不要顺流而下）。

M33 实现两个：`MODBUS_TCP`（现场）、`SIM`（演示/验收/回归）。`OPC_UA` 留 M34，`S7`、`MC`、`FINS` 不做。

### D8 Modbus 选型与读法

依赖 `com.ghgande:j2mod`（约 200KB，无 Netty、无 BouncyCastle）。地址格式：

| 写法 | 功能码 | 说明 |
|------|--------|------|
| `COIL:5` | 0x01 | 线圈，BOOL |
| `DISCRETE:2` | 0x02 | 离散输入，BOOL |
| `HOLDING:100` | 0x03 | 保持寄存器（最常用） |
| `INPUT:0` | 0x04 | 输入寄存器 |

`data_type ∈ {BOOL, INT16, UINT16, INT32, UINT32, FLOAT32}`，`INT32/...` 占 2 个寄存器、`FLOAT32` 占 2 个；默认**高字在前**，点位上的 `little_word=true` 时低字在前（部分台系 PLC 如此）。

**批量合并**：同 function + 地址相邻（间隙 ≤ 8 寄存器）的点合并成一次读，避免「一个点一次往返」（30 个点 × 200ms = 6 秒，超过轮询间隔就永远追不上）。

### D9 `SIM` 协议用于演示与验收

点位上的 `sim_mode`：

- `INCREMENT`：每次读 `last + pulse_qty`（造产出）；
- `TOGGLE`：在 `state_map` 的前两个值间来回切（造运行/停机）；
- `FIXED`：恒为 `sim_value`。

`SIM` 通道在启动时打一条 WARN（「模拟采集通道已启用：xxx」），页面标签写「模拟」。**不禁止使用**——它也是回归测试唯一能稳定复现「轮询」的手段。

### D10 健康度与失败处理

`dev_channel.status ∈ {ACTIVE, PAUSED, FAULT}`：

- `PAUSED`：人工停用（不轮询）；
- 连接级异常：`fail_count + 1`、写 `last_error/last_error_at`；连续 ≥ `max_fail`（默认 3）置 `FAULT`；
- `FAULT` **仍然继续尝试**（现场拔网线恢复后不该还要人来点一下），成功一次即回 `ACTIVE`、`fail_count = 0`；
- 单点级失败（寄存器越界、类型不符）只记该点 `last_error`，不影响通道状态——**一个点位配错不该让整条通道停摆**。

### D11 状态类点位「读失败不改状态」

读不到就跳过，不把 `null` 解释成 `DOWN`。理由：现场最怕的不是漏一次采集，而是网络抖动把 20 台设备一起标红、还自动开停机异常。

### D12 权限沿用 `collector:device`，不新增种子；顺带给采集控制器补上鉴权

前端「设备接入」页（`/collector/devices`）加「采集通道」tab，不新增路由与菜单项——避开坑 49 的三处同批，也避免权限号段再撞（坑 48）。

**并修一个现存缺陷**：`CollectorDeviceController` 现在**没有任何 `@PreAuthorize`**——登录用户（甚至只要拿到 JWT 的任何账号）就能列出全部设备接入凭据、改绑定设备、重置密钥。本轮给 `CollectorDeviceController` 与新的 `CollectorChannelController` / `CollectorPointController` 都加**类级** `@PreAuthorize("hasAuthority('collector:device')")`，与 M32 给 `ExceptionEventController` 的修法一致。

### D13 连接参数加密

`dev_channel.config_enc` 复用 `SecretCipher`（AES-GCM）。列表/详情只回 `protocol / host / port / unit_id / has_config`，不回密文；编辑时 `config` 字段留空 = 不改（坑 16/61：可空字段的清空要显式，这里反过来——**空 = 不改**，由前端文案说明）。

### D14 幂等键

| 语义 | `signal_id` |
|------|-------------|
| `DELTA` | `CH{channelId}-P{pointId}-{cur}`（同一次读数重复投递 → DUPLICATE） |
| `LEVEL` | `CH{channelId}-P{pointId}-{epochMillis}` |
| `STATE` | `CH{channelId}-P{pointId}-{state}-{epochSeconds}` |

`signal_id` 上限 64 字符，`channelId/pointId` 是雪花（19 位），拼起来约 50 字符，够用。

### D15 轮询调度：单任务扫全通道，按通道自己的间隔判到点

`CollectorPollJob`（`fixedDelayString = ${yichen.mes.collector.poll-scan-ms:5000}`）扫 `status <> PAUSED` 的通道，`now - last_poll_at >= poll_interval_ms` 才执行。跨租户扫描照 `CollectorFlushJob` 的写法（`InterceptorIgnoreHelper` + 逐条 `TenantContext.setTenantId`）。

不按通道各起一个 `ScheduledFuture`：通道是数据库里的配置，动态增删要管理线程池生命周期，收益为零。

**扫描周期就是最小有效间隔**：`poll_interval_ms` 小于扫描周期（默认 5000）时按扫描周期执行，界面提示「实际间隔 ≥ 5 秒」。要 1 秒级采集就把 `yichen.mes.collector.poll-scan-ms` 调到 1000，不要给单个通道配一个做不到的值。

## 3. 迁移 V42

```sql
CREATE TABLE dev_channel (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32), version INT DEFAULT 0, status VARCHAR(16) DEFAULT 'ACTIVE',
    name VARCHAR(64) NOT NULL,
    protocol VARCHAR(16) NOT NULL,          -- MODBUS_TCP / SIM（OPC_UA 预留）
    host VARCHAR(128), port INT,
    unit_id INT DEFAULT 1,
    timeout_ms INT DEFAULT 2000,
    poll_interval_ms INT DEFAULT 5000,
    max_fail INT DEFAULT 3,
    fail_count INT DEFAULT 0,
    last_error VARCHAR(500), last_error_at TIMESTAMP,
    last_poll_at TIMESTAMP, last_ok_at TIMESTAMP,
    config_enc VARCHAR(2048),
    created_by/created_time/updated_by/updated_time/deleted/remark  -- 同 BaseEntity
);
CREATE UNIQUE INDEX uk_dev_channel_name ON dev_channel (tenant_id, name) WHERE deleted = FALSE;

CREATE TABLE dev_point (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32), version INT DEFAULT 0, status VARCHAR(16) DEFAULT 'ENABLED',
    channel_id BIGINT NOT NULL,
    collector_device_id BIGINT NOT NULL,
    name VARCHAR(64),
    semantic VARCHAR(16) NOT NULL,          -- COUNT / SCRAP / STATE
    address VARCHAR(64) NOT NULL,           -- HOLDING:100
    data_type VARCHAR(16) DEFAULT 'UINT16',
    little_word BOOLEAN DEFAULT FALSE,
    counter_mode VARCHAR(8) DEFAULT 'DELTA',-- DELTA / LEVEL
    scale DECIMAL(18,6) DEFAULT 1,
    offset DECIMAL(18,6) DEFAULT 0,
    pulse_qty DECIMAL(18,4) DEFAULT 1,
    state_map VARCHAR(255),                 -- 0=RUNNING,1=DOWN,2=IDLE
    last_value DECIMAL(18,6), last_stable_state VARCHAR(16),
    sim_mode VARCHAR(16), sim_value DECIMAL(18,6),
    last_error VARCHAR(500), last_error_at TIMESTAMP,
    ... 审计字段
);
CREATE UNIQUE INDEX uk_dev_point_addr ON dev_point (tenant_id, channel_id, address, semantic) WHERE deleted = FALSE;
CREATE INDEX idx_dev_point_device ON dev_point (collector_device_id);
```

> 注：`dev_channel` / `dev_point` 都带 `tenant_id`（业务表），不进租户忽略清单；`md_collector_device` 已经是全局表，不动。
> 老规矩：先 `SELECT MAX(id) FROM sys_permission` 再考虑种子——本轮**不加权限种子**（D12）。

## 4. 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/collector/channels` | 通道列表（含点位数、状态、健康度） |
| POST | `/api/v1/collector/channels` | 新增（`config` 明文入参，服务端加密） |
| PUT | `/api/v1/collector/channels/{id}` | 修改（`config` 空 = 不改） |
| DELETE | `/api/v1/collector/channels/{id}` | 逻辑删除（有点位时拒绝，先删点位） |
| POST | `/api/v1/collector/channels/{id}/test` | 连通性 + 逐点读一次，返回每点原值/换算值/错误 |
| POST | `/api/v1/collector/channels/{id}/poll` | 立即采集一次，返回本次写入的信号结果 |
| GET | `/api/v1/collector/channels/{id}/points` | 点位列表 |
| POST/PUT/DELETE | `/api/v1/collector/points/{id}` 等 | 点位 CRUD（含启停） |

`/poll` 与定时任务走**同一个** `CollectorPollService.poll(channel)`，返回值是 `ingest` 的 `SignalResult` 列表，前端能看到「这次读到了什么、被匹配到哪个任务」。

## 5. 前端

`views/collector/Devices.vue` 加第二个 tab「采集通道」：

- 通道表：名称 / 协议 tag（`MODBUS_TCP` 蓝、`SIM` 橙「模拟」）/ 地址 / 间隔 / 状态（`ACTIVE` 绿、`PAUSED` 灰、`FAULT` 红，后两个带 `last_error` tooltip）/ 点位数 / 上次采集 / 操作（测试、立即采集、编辑、停用）；
- 通道编辑弹窗：名称、协议、host/port/unitId、超时、间隔、最大失败、连接参数（`MODBUS_TCP` 无额外参数，`SIM` 也没有 → 该字段本轮只是占位，给 M34 的 OPC-UA 预留）；
- 点位子表（点「点位」打开抽屉）：名称 / 设备 / 语义 tag / 地址 / 类型 / 换算（`scale×+offset`，`LEVEL` 显示 `脉冲 qty`）/ 状态映射 / 上次值 / 错误 / 启停 / 编辑；
- 「测试」结果用弹窗逐点列：`点位 → 原值 → 换算后 → 错误`，配错的点标红但不影响其他点。

## 6. 测试（`CollectorPollTest`，11 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | SIM + `DELTA` 点位轮询一次 | 产生 `COUNT` 信号落 `dev_signal`，`process_status` 因无任务为 `UNMATCHED` |
| 2 | 有 `IN_PROGRESS` 任务时轮询 | `dev_counter` 累加，够 `batch_size` 立即冲账并生成 `wo_work_report` |
| 3 | `DELTA` 增量：100 → 103 | 只记 3 件 |
| 4 | `DELTA` 清零：103 → 2 | 记 2 件（不清成 0 或负数） |
| 5 | `DELTA` 值不变 | 不产生信号 |
| 6 | `STATE` 点位 + `state_map` | 开 `dev_state_span`、`base_equipment.status` 同步；`DOWN` 自动开停机异常 |
| 7 | 同状态连续两次 | 只有一条信号、一条区间 |
| 8 | `LEVEL` + `pulse_qty=2` | `0→1` 记 2 件；连续两次读到 1 只记一次；回到 0 后再到 1 再记 2 件 |
| 9 | Modbus TCP 从站（自写最小 server，FC03） | 读到寄存器值 → 换算正确 |
| 10 | 连接失败 | `fail_count+1`、`last_error` 落库；连续 3 次 → `FAULT`；恢复一次 → `ACTIVE` 且 `fail_count=0` |
| 11 | 配置校验 | 同通道同地址同语义重复 → `10001`；`poll_interval_ms < 1000` → `10001`；`STATE` 点位没配 `state_map` → `10001`；`COUNT` 点位 `counter_mode=DELTA` 却配 `BOOL` → `10001`（`LEVEL` 配 `BOOL` 是合法的）|

回归：`CollectorSignalTest`（11）、`BackflushTest`（5）、`AndonCallTest`（14）——后者因为 `board()` 只认 `MANUAL`，本轮 STATE 点位自动开的停机异常是 `AUTO`，不会污染安灯。

## 7. 自审

- **Q1 为什么不让设备侧继续推、只加 OPC-UA？** 现场设备大多不会 HTTP；推送入口保留给「有网关的产线」，两条路并存才是常态。MES 主动读的价值是「不改设备程序也能接」。
- **Q2 内嵌轮询会不会拖慢 MES 主进程？** 一次 Modbus 读是几十毫秒的阻塞 IO，`fixedDelay` 单线程跑，30 个点合并成 3~4 次请求约 100ms/通道。通道数上到几十条时再拆独立进程（SPI 已留口）。
- **Q3 轮询会不会和推送重复计数？** D2 约定同一点位只走一条路；且 `DELTA` 用「值」进幂等键，同一读数重投不会翻倍。
- **Q4 `last_value` 并发写会不会算错增量？** 同一通道单线程串行轮询，天然无并发；手动「立即采集」与定时任务可能撞——用 `updateById` 返回行数判断，0 行就跳过本轮（坑 52）。
- **Q5 为什么状态要「连续两次」而不是直接发？** 单次读异常在 Modbus 上很常见（`ILLEGAL DATA ADDRESS`、超时）。发出去再撤回要改 span 与异常，代价远高于等一个轮询周期。
- **Q6 `FAULT` 还继续尝试，会不会日志刷屏？** 只在**状态变化**时打 WARN，连续失败只更新 `fail_count`，不打日志。
- **Q7 点位删了，历史信号怎么办？** `dev_signal` 保持原样（`device_id + signal_id` 仍有意义），删除是逻辑删除，报表不受影响。
- **Q8 Modbus 地址从 0 还是 1 开始？** 统一按**协议原始 0 基址**，界面提示「与 PLC 编程软件里的地址可能差 1，请用测试按钮核对」。不做 `base1` 开关——两套编号是现场事故的第一来源。
- **Q9 为什么不直接做 OPC-UA？** milo 依赖重（Netty + BouncyCastle，约 8MB）、没有真实 OPC-UA 服务器可验收。先把「通道/点位/轮询/健康度」这套骨架用 Modbus 打穿，M34 加 OPC-UA 只写一个 SPI 实现。
- **Q10 为什么本轮要顺手补 `@PreAuthorize`？** 因为新接口和旧接口在同一页面、同一权限码下，如果只给新接口加注解，旧接口仍然是裸的，回归脚本（admin 登录，天然有权限）也测不出来。**同一模块的鉴权要一次补齐**，别留下「新的安全、旧的敞开」。
## 8. 明确不做

- OPC-UA / S7 / MC / FINS / MQTT 协议（M34 起）
- 独立采集 agent 进程与多机部署
- 点位树、Tag 命名空间、地址模板批量导入（Excel）
- 采集历史归档与压缩（`dev_signal`  indefinitely 增长，暂不做分区）
- 写 PLC（只读）
- 按班次/工单切换点位配方
- 点位级告警与通知（通道 `last_error` 只做页面展示）
- 采集数据的时序库/趋势图（OEE 页已用状态区间）

## 9. 交付记录（2026-12-22）

### 9.1 落地清单

| 层 | 文件 | 说明 |
|----|------|------|
| 迁移 | `V42__collector_channel.sql` | `dev_channel`（通道=物理从站）+ `dev_point`（点位）；列名避开 PG 关键字，用 `scale_factor` / `value_offset` |
| 实体 | `DevChannel` / `DevPoint` + 两个 Mapper | 通道不继承租户忽略清单，按 `tenant_id` 隔离 |
| 协议 | `CollectorProtocolClient`（SPI）/ `ProtocolRegistry` / `SimProtocolClient` / `ModbusTcpClient` | 自写 Modbus TCP：MBAP+PDU 编解码、`COIL/DISCRETE/HOLDING/INPUT` 四区、批量合并、异常响应处理；`SIM` 支持 `INCREMENT/TOGGLE/FIXED` |
| 轮询 | `CollectorPollService(+Impl)`、`CollectorPollJob` | 读点位 → 换算 → `SignalItem` → 既有 `CollectorSignalService.ingest`；三条不变量：读不到不写 0、DELTA 首轮只记基线、状态连续两次才算变 |
| 管理 | `CollectorChannelService(+Impl)`、`ChannelRequest/View`、`PointRequest/View`、`ChannelProbeResult` | 通道/点位 CRUD + 连接测试 + 立即采集；改地址/语义时清空 `last_value`/`last_stable_state`，避免旧基线算出巨量 |
| 接口 | `CollectorChannelController`（`/collector/channels`）、`CollectorPointController`（`/collector/points`） | 均加类级 `@PreAuthorize("hasAuthority('collector:device')")`；顺手给 `CollectorDeviceController` 补同一注解（原来裸奔） |
| 配置 | `application.yml` 增 `yichen.mes.collector.poll-scan-ms` / `poll-initial-delay-ms` | 扫描周期即最小有效间隔 |
| 前端 | `views/collector/ChannelPanel.vue`（新）+ `DeviceList.vue` 改双 tab + `api/collector.ts` 扩通道/点位 | 「设备接入」页两个 tab：设备推送（HMAC）/ 采集通道（PLC 直采） |
| 测试 | `CollectorPollTest` 11 例 + `support/ModbusTestServer` | 见 9.2 |
| 回归 | `yichen-drama/e2e/mes33-collector.mjs` | 20 项断言 |

### 9.2 测试（11 例，全绿）

| # | 用例 | 锁住的语义 |
|---|------|-----------|
| 1 | `firstPollOnlyRecordsBaseline` | 首轮只写 `last_value`（SIM INCREMENT 从 101 起），不产信号 |
| 2 | `secondPollWritesDeltaIntoBucket` | 第二轮按差值产 1 件，进 `dev_counter.pending_qualified` |
| 3 | `deltaUsesDifference` | 100 → 103 记 3 件（乘 `scale_factor`） |
| 4 | `deltaRolloverCountsCurrent` | 103 → 2 视为清零，记 2 件而不是 −101 |
| 5 | `deltaSameValueNoSignal` | 值不变不产信号 |
| 6 | `levelCountsOnEdgeOnly` | `LEVEL` 只在 0→非 0 边沿记 `pulse_qty`；复位再来一次才再记 |
| 7 | `stateNeedsTwoConfirmations` | 第一次读到新状态只记候选；第二次才落信号：`dev_state_span` DOWN + 设备状态 DOWN + `AUTO` 停机异常 |
| 8 | `confirmedStateNotRepeated` | 已确认状态不重复落信号（库层面去抖） |
| 9 | `modbusReadsHoldingRegister` | 自写最小 Modbus TCP 从站（FC03）→ 真实帧解码 → 差值产出 |
| 10 | `channelFaultsThenRecovers` | 连不上累加 `fail_count`、3 次置 `FAULT`、恢复一次回 `ACTIVE` 且清零 |
| 11 | `rejectsInvalidConfig` | 地址重复 / 间隔 < 1000 / STATE 缺 `state_map` / DELTA 配 BOOL 全部 `10001` |

### 9.3 真机验收（yichen_mes）

- **SIM 通道**：建通道 + COUNT(DELTA/INCREMENT) + STATE(FIXED) 两点位；首轮「写入信号 0 条」、第二轮「写入信号 2 条」（COUNT 1 件 QUEUED + STATE DOWN APPLIED），库内 `dev_state_span` 出现 DOWN 区间、`base_equipment.status=DOWN`、`wo_exception_event` 出现 `AUTO/DOWNTIME`、`dev_counter.pending_qualified=1`。
- **真实 Modbus TCP**：本机起最小从站，`HOLDING:100` 由 500 改 507，首轮基线、第二轮记 7 件；`测试连接` 返回「读取成功（1 个点位）」。
- **健康度**：把从站关掉后，该通道 `fail_count` 持续累加、`last_error=Connection refused`、超过 3 次置 `FAULT`，端口改回可用后一轮自愈回 `ACTIVE` 且 `fail_count=0`。
- 验收数据已清理（通道/点位/采集设备/信号/停机异常/设备状态全部回基线），admin 密码哈希已还原。

### 9.4 浏览器回归（20 项全绿）

登录 → 侧栏「设备接入」入口 → 双 tab → 采集通道页提示文案 → UI 建 SIM 通道（选「模拟」后 IP/端口隐藏）→ 行出现且协议显示「模拟」→ 点位抽屉 → 建点位（绑定采集设备）→ 测试连接成功 → 立即采集两次（明细可见、第二次 `写入信号 N 条` N≥1）→ 点位「最近值」已回写 → 删点位/删通道后行消失 → 无 JS 报错与 `code≠0`。

### 9.5 实现时的三处修正

1. **`SIM INCREMENT` 首轮给 `simValue + pulseQty`**：第一版测试假设首轮读到 `simValue`，实际是「在已有累计值上加一步」。语义上更贴近 PLC（设备里本来就有历史计数），改断言而不是改实现，并在用例里写清「101 代表历史累计值」。
2. **状态点位的停机异常要求挂任务**：`handleState` 只在 `matchTask` 拿到工序任务时才开 `DOWNTIME`，测试必须先造 `IN_PROGRESS` 任务，否则「设备 DOWN 但没有异常」看起来像丢事件，其实是设计（工位级停机不该自动变异常）。
3. **回归脚本不能用「第一次采集 0 条」当断言**：真机定时任务每 5 秒在跑，用户点「立即采集」时基线往往已经建立。改为「第一次返回明细、第二次信号数 ≥1」；「首轮只记基线」这条语义留在 `CollectorPollTest` 锁死——**页面断言验「点得动、值在动」，语义断言留在集成测试**，两处各管一段。

### 9.6 已知限制

- 单实例轮询：`@Scheduled` 单线程扫全通道，多实例部署会双读（`DELTA` 因幂等键不翻倍，但会多打请求）；上容器多副本前要加分布式锁或拆独立采集进程。
- 点位地址无「基址 1」开关：现场若按 1 基址编程，靠「测试连接」核对偏移（Q8）。
- 无写 PLC、无点位模板导入、无采集数据分区归档（§8）。
