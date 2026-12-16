# 工位数据采集网关（M9-A）

> 对标基线：SAP 的 **PP-PDC（Plant Data Collection）**——工位/设备把工序确认（confirmation）数据实时报给 PP，PP 再落工序确认记录；Oracle EBS 对应「Move Transaction / Shop Floor Dispatch 回报」；Odoo 对应 `mrp.workcenter.productivity`（工作中心工时与产出）。
> 我们的取舍：只做 **HTTP 推信号 → 自动报工 / 设备状态**，不做 PLC 驱动、不做 MQTT/OPC-UA 协议栈、不下发指令。

## 1. 问题

现在工位产出只能靠人在 PDA 或工单页点「报工」。现场实际是：计数传感器/PLC 每产出一件发一个脉冲，或扫码枪扫一个成品码。人工报工既滞后又容易漏，OEE、良率这些指标全靠人填。

要做的是：设备侧只要能发一个 HTTP 请求，产出就自动进 MES，报工、倒冲、批次、谱系全部按原有链路跑，不新增一套并行逻辑。

## 2. 边界（一期做什么、不做什么）

| 做 | 不做 |
|---|---|
| 设备/工位通过 HTTP 推计数信号（`COUNT` / `SCRAP`） | MQTT / OPC-UA / Modbus 协议适配 |
| 信号按「当前在制工序任务」聚合，达批量或超时自动生成 `wo_work_report` | PLC 驱动与网关容器（`yichen-mes-collector` 仍只作为 Java 模块，不起独立服务） |
| 设备状态信号（`RUNNING` / `IDLE` / `DOWN`）→ `base_equipment.status`，`DOWN` 自动开停机异常 | 反向指令（下发参数、停机控制） |
| 设备级凭据（appKey + HMAC 签名 + 时间戳 + nonce 防重放） | 按设备做细粒度权限（设备只能报自己绑定的设备） |
| 管理端：设备接入配置 + 信号流水排障页 | 设备台账本身（`base_equipment` 已有，采集只引用） |

## 3. 主数据与新增表（MES V21）

现有可复用的：`base_equipment`（`code/name/station_id/status`，状态 `IDLE/RUNNING/DOWN/MAINTENANCE`）、`base_station`、`wo_operation_task`（已有 `station_id` / `equipment_id`）、`wo_work_report`（已有 `client_ref` + 唯一索引 `(operation_task_id, client_ref)`，**幂等位早留好了**）。

新增 3 张表：

### 3.1 `md_collector_device`（设备接入凭据）

| 列 | 说明 |
|---|---|
| `app_key` | 设备接入标识，全局唯一（`uk_tenant_app_key`） |
| `secret_enc` | AES-GCM 加密后的签名密钥（**不可哈希**，HMAC 需要原文） |
| `equipment_id` | 绑定的设备（信号只允许报这个设备） |
| `station_id` | 冗余工位，便于匹配任务 |
| `batch_size` | 聚合阈值，累计到这个数量立即报工（默认 10） |
| `flush_seconds` | 兜底超时秒数，超过就强制 flush（默认 60） |
| `status` | `ENABLED` / `DISABLED` |
| `last_signal_time` | 最后收到信号的时间（排障用） |

### 3.2 `dev_signal`（原始信号流水）

一张信号一行，**先落库再处理**，任何处理失败都不丢原始数据：

| 列 | 说明 |
|---|---|
| `device_id` / `app_key` | 来源设备 |
| `signal_id` | 设备侧唯一的信号号（防重放/重传） |
| `signal_type` | `COUNT` / `SCRAP` / `STATE` |
| `qty` | 计数（`COUNT`/`SCRAP` 用，默认 1） |
| `state` | `RUNNING` / `IDLE` / `DOWN`（`STATE` 用） |
| `occurred_at` | 设备侧发生时间 |
| `task_id` | 匹配到的工序任务（没匹配到为空） |
| `process_status` | `APPLIED` / `QUEUED` / `UNMATCHED` / `REJECTED` |
| `process_msg` | 处理说明（如「超出计划数量」「工位无在制任务」） |

唯一索引 `(tenant_id, device_id, signal_id)`——同一条信号重推只返回原结果。

### 3.3 `dev_counter`（待报工聚合桶）

按工序任务一行，避免「一件一条报工单」：

| 列 | 说明 |
|---|---|
| `task_id` | 工序任务（唯一） |
| `pending_qualified` / `pending_scrap` | 尚未落成报工单的数量 |
| `first_signal_time` | 桶起点，用于判断是否超过 `flush_seconds` |
| `last_flush_time` | 上次 flush 时间 |

## 4. 处理流程

### 4.1 推信号

`POST /openapi/v1/collector/signals`（设备身份，不走 JWT）

```json
{ "signals": [
  { "signalId": "SN-20261216-0001", "signalType": "COUNT", "qty": 1, "occurredAt": "2026-12-16T13:40:00" },
  { "signalId": "SN-20261216-0002", "signalType": "STATE", "state": "DOWN", "occurredAt": "2026-12-16T13:41:00" }
] }
```

逐条：

1. **幂等**：`(device, signalId)` 已存在 → 直接返回上次结果（`APPLIED` 也照原样回）。
2. **落原始流水**（`QUEUED`）。
3. **`COUNT` / `SCRAP`**：找当前在制任务——按 `equipment_id` 或 `station_id` 匹配、`status = IN_PROGRESS`、按 `seq` 升序取第一条；找不到 → 信号置 `UNMATCHED`（不报错，设备不需要重试）。
4. 命中任务 → 累加 `dev_counter`；满足 `累计量 ≥ batch_size` 或 `now - first_signal_time ≥ flush_seconds` → **flush**。
5. **`STATE`**：更新 `base_equipment.status`；`DOWN` → 若该设备当前任务的工单存在，开一条 `wo_exception_event(type=DOWNTIME, status=OPEN)`；恢复 `RUNNING`/`IDLE` → 关掉最近一条仍 `OPEN` 的 `DOWNTIME`。

### 4.2 flush（聚合 → 报工）

`flush(counter)`：把 `pending_qualified` / `pending_scrap` 组装成一次 `OperationTaskService.report(taskId, ...)` 调用，`clientRef = "COL:<appKey>:<taskId>:<n>"`（`n` 单调递增）。

- 报工成功 → 清空桶、写 `last_flush_time`、对应信号置 `APPLIED`
- 抛 `QTY_OVERFLOW`（累计超计划）→ 桶清零、信号置 `REJECTED` + `process_msg`，**不死循环**（超产要走工单变更，不能靠设备硬顶）
- 其他异常（任务已完工、工单状态变化）→ 保留桶，信号 `QUEUED`，等定时任务重试；连续失败超过阈值 → `REJECTED`
- 报工成功后**倒冲、批次、谱系、Outbox 全部走原有链路**（`report()` 内部逻辑不改）

### 4.3 定时兜底

`CollectorFlushJob` 每 30 秒扫「有 pending 且超过 `flush_seconds`」的桶并 flush。定时任务没有租户上下文，必须 `InterceptorIgnoreHelper` 跨租户扫描后逐条 `TenantContext.setTenantId(...)`（与 Outbox 投递器同一套写法）。

## 5. 安全

- 请求头：`X-Collector-Key: <appKey>`、`X-Collector-Timestamp: <毫秒>`、`X-Collector-Nonce: <随机串>`、`X-Collector-Sign: HMAC-SHA256(secret, timestamp + "\n" + nonce + "\n" + body)`
- 时间戳窗口 ±5 分钟；nonce 走 Redis `mes:collector:nonce:<appKey>:<nonce>` TTL 10 分钟，重复即拒
- 签名失败一律 `10003`（不区分"签名错"与"设备不存在"，避免枚举）
- 密钥落库 AES-GCM 加密，主密钥 `YICHEN_MES_COLLECTOR_MASTER_SECRET`（与 ERP 开放平台同款做法）；更换主密钥需重置全部设备密钥
- 管理端新建设备时**明文密钥只返回一次**

## 6. 接口与页面

后端（新模块 `yichen-mes-collector`，依赖 common/framework/base/execution）：

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/openapi/collector/signals` | 设备推信号（HMAC 链） |
| GET/POST/PUT | `/api/v1/collector/devices`、`/{id}` | 设备接入配置 CRUD（JWT 链） |
| POST | `/api/v1/collector/devices/{id}/reset-secret` | 重置密钥（明文返回一次） |
| GET | `/api/v1/collector/signals` | 信号流水查询（按设备/状态/时间） |

前端新增一页「设备接入」（`/collector/devices`）：列表（设备、工位、批量、超时、最后信号时间、状态）+ 新建/编辑 + 密钥弹窗（只显示一次）+ 「信号流水」抽屉。

## 7. 测试

- `CollectorSignalTest`（8 例）
  1. `batch_size=5` 攒满自动冲账：1 张报工单、任务累计 +5、5 条信号 `APPLIED`、桶清零
  2. 同 `signalId` 重推 → `DUPLICATE`，桶不重复累加
  3. `SCRAP` 进报废列，与 `COUNT` 分别落 `scrap_qty` / `qualified_qty`
  4. 无 `IN_PROGRESS` 任务 → `UNMATCHED`，不建桶
  5. 超产（任务已 48/50，来 5 件）→ 信号 `REJECTED`、无报工单、桶清零（不死循环）
  6. 首信号超 `flush_seconds` → 下一条信号把积压 2 + 当条 1 = 3 报出去，第 4 件开新窗口留桶
  7. `STATE=DOWN` → 设备 `DOWN` + `DOWNTIME` OPEN；`RUNNING` → 同一条事件变 CLOSED 且有处理结果
  8. 重置密钥 → 密文变化、明文可再次取得
- `CollectorAuthTest`（5 例）：正常签名通过、密钥错、时间戳超窗、nonce 重放、设备停用 → 后四者 `30037` 且不落 `dev_signal`

### 7.1 实现落地差异（实际代码 vs 本设计初稿）

| 设计初稿 | 实际实现 | 原因 |
|---|---|---|
| nonce 用 Redis `SETNX` + TTL | 进程内 `NonceCache`（LinkedHashMap + 5 分钟滚动窗口） | MES 未引入 spring-data-redis；**多实例部署必须换 Redis**，否则重放请求可能落到另一台实例 |
| `flush` 用 `REQUIRES_NEW` 独立事务 | `flush` 不加事务，直接调 `report()`（它自带事务） | `report()` 超产抛 `QTY_OVERFLOW` 时会把外层事务标成 rollback-only，catch 之后提交仍抛 `UnexpectedRollbackException`（本机实测） |
| 停机事件按 description 反查 | `wo_exception_event` 新增 `equipment_id` 列（V21） | 按文本反查不可靠；顺带给停机事件补了设备维度 |

## 8. 验收标准

- `mvn test` 全绿（116 → **129**，新增 13 例）；`npm run build` 通过
- 真机：建设备凭据 → 工单下达并开工 → curl 推 3 条 `COUNT` → 报工单出现、任务累计 +3、末工序触发倒冲；`STATE=DOWN` → 设备 `DOWN` + 停机事件；重推同 `signalId` 不重复报工
- 浏览器：设备接入页新建 → 密钥弹窗 → 信号流水抽屉能看到刚推的信号与处理状态，0 `pageerror`

### 8.1 真机验收记录（2026-12-16）

环境：MES 18081 + PG 15433，前端 5174。造数：厂区 `FAC-M9A` → 车间 `WS-M9A` → 线 `LINE-M9A` → 工位 `ST-M9A` → 设备 `EQ-M9A`；工单 `WO202612160017`（产品 MES-E2E-001，计划 20），唯一工序派给 `EQ-M9A` 并开工。

| 轮次 | 动作 | 结果 |
|---|---|---|
| 1 | 推 2 条 COUNT | 两条均 `QUEUED`（「已计入待报桶」） |
| 2 | 再推 1 条（凑满 batch=3） | `FLUSHED：已生成报工单 WR202612160005` |
| 3 | `STATE=DOWN` | 设备状态 `DOWN`，`DOWNTIME` 事件 OPEN |
| 4 | `STATE=RUNNING` | 设备状态 `RUNNING`，同一事件 CLOSED（`设备恢复（采集上报）`） |
| 5 | 错签名 / 缺头 / 无 token 访问管理端 | `30037 签名不匹配` / `30037 缺少请求头` / `10002 未登录` |

库内核对：`wo_work_report` 1 张（`qualified_qty=3`，`client_ref=COL:<taskId>:<signalId>`，`reported_by` 为空＝设备不是人）、任务累计 3、`dev_counter` 余额 0、5 条信号全 `APPLIED`、设备 `RUNNING`、停机事件 CLOSED。

浏览器回归（`/tmp/pw/browser-m23.cjs`，15 条断言全绿）：菜单出现「设备接入」、列表显示设备/AppKey/「3 件 / 30 秒」、信号抽屉出现 `M9A-` 信号且状态已报工、重置密钥弹窗提示只显示一次、新建表单含绑定设备/批量/超时、工单/BOM/检验三页无错误提示、0 `pageerror`。

## 9. 风险与已知取舍

- **自动报工不经人工复核**：设备计数直接进工单累计。这是 PDC 的常规做法（SAP 工序确认也是自动过账），但现场必须保证「设备只在该任务在制时出脉冲」，否则计数会串到别的工单。一期用 `UNMATCHED` 兜住，不做人工补审。
- **一件一信号 vs 批量**：靠 `batch_size` + `flush_seconds` 平衡实时性与单据量；默认 10 件 / 60 秒。
- **不做设备侧断线补传的排序**：`occurredAt` 只做留痕，处理顺序以到达顺序为准（重传/乱序不重排桶）。
