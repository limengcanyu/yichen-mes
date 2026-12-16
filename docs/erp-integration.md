# ERP 对接契约（yichen-erp ↔ yichen-mes）

> 定义易宸 MES 与易宸 ERP 的集成边界、接口契约、字段映射与一致性策略。
> 设计依据：对 `yichen-erp` 实际代码与 Flyway 迁移脚本的核对（2026-12-04）。

---

## 1. 集成原则

1. **不共享数据库**：两系统各有独立 PostgreSQL 实例（ERP 15432 / MES 15433），只通过 REST API 交换数据；
2. **职责边界**：ERP 管「订什么、何时交、花多少钱」，MES 管「怎么做、做得怎样」；
3. **单向依赖**：MES 主动拉 ERP 主数据，ERP 不反向查 MES（避免循环依赖）；MES 主动推执行结果给 ERP；
4. **版本化契约**：所有接口带 `/v1` 前缀，字段变更走新增接口而非修改；
5. **最终一致**：跨系统写入通过 Outbox + 重试，不要求分布式事务；
6. **可降级**：ERP 不可用时，MES 用本地缓存主数据继续运行，恢复后补同步。

---

## 2. ERP 现状核对（重要）

> 集成方案必须基于 ERP 真实进度，以下是核对结果。

### 2.1 已落地（可直接对接）

| ERP 能力 | 实际接口 / 表 | 状态 |
|---|---|---|
| 物料主数据 | `GET/POST/PUT/DELETE /api/v1/base/materials`，表 `base_material` | ✅ 已实现 |
| 客户主数据 | `/api/v1/base/customers`，表 `base_customer` | ✅ 已实现 |
| 供应商主数据 | `/api/v1/base/suppliers`，表 `base_supplier` | ✅ 已实现 |
| 统一响应 | `Result<T> = {code, message, data, traceId}`，`code=0` 成功 | ✅ 已实现 |
| 认证 | JWT（`AuthController`） | ✅ 已实现 |
| 租户 | `tenant_id` + MyBatis-Plus 拦截器 | ✅ 已实现 |

### 2.2 尚未落地（需 ERP 先实现，MES 预留适配）

| ERP 能力 | MES 需要 | 当前状态 | 临时方案 |
|---|---|---|---|
| 生产订单 | 下发生产任务 | `openapi` 模块为空 | MES 手工录入 `sourceOrderNo` |
| 制造 BOM | 工艺路线绑定 | 无表 | MES 自建 BOM（标记 `source=MANUAL`） |
| 库存台账 | 完工入库、物料消耗回写 | 空壳 | 出库流水存 MES `outbox`，待 ERP 就绪补推 |
| 采购入库 | 来料批次来源 | 空壳 | 手工登记来料批次 |

> **结论**：一期（M0~M5）MES 与 ERP 的对接 = **物料/客户/供应商主数据同步**；生产订单与库存回写属于二期（M6~M7），依赖 ERP 侧模块落地，不要提前硬接。

---

## 3. 集成架构

```
┌─────────────┐                    ┌─────────────┐
│ yichen-erp  │                    │ yichen-mes  │
│             │  ①主数据拉取       │             │
│ base_*      │ ────────────────→  │ 本地缓存表   │
│             │  (定时/手动)       │ mes_biz_partner│
│             │                    │             │
│ 生产订单     │  ②订单下发(二期)   │ 工单         │
│ 库存台账     │ ←────────────────  │ 完工/消耗    │
│             │  ③执行回写(二期)   │  (Outbox)    │
└─────────────┘                    └─────────────┘
```

### 3.1 主数据同步（一期，MES 主动拉）

**触发方式**：定时（默认每 30 分钟）+ 手动按钮 + 按需查（物料详情兜底）。

**接口**（复用 ERP 现有接口，无需 ERP 改动）：

```
GET /api/v1/base/materials?pageNum=1&pageSize=200&keyword=
GET /api/v1/base/suppliers?pageNum=1&pageSize=200
GET /api/v1/base/customers?pageNum=1&pageSize=200
```

鉴权头：`Authorization: Bearer <JWT>`（专用集成账号，只读权限）。

**同步策略**：

| 项 | 规则 |
|---|---|
| 增量识别 | 按 `updatedTime` > 上次同步水位；ERP 列表接口当前未开放该参数，一期先全量分页拉取比对 |
| 冲突处理 | ERP 为准，覆盖 MES 本地缓存；本地有未关联单据时告警而非覆盖 |
| 删除处理 | ERP 返回的集合与本地差集 → 标记本地 `DISABLED`，不物理删除 |
| 失败重试 | 指数退避（1min/5min/15min），连续失败 5 次告警 |
| 水位记录 | `mes_integration_sync_log`（`sync_type`, `last_watermark`, `status`, `records`, `error_msg`） |

**字段映射：物料**

| ERP `base_material` | MES 本地缓存 | 说明 |
|---|---|---|
| `id` | `erp_material_id` | 保留 ERP 主键，业务引用用此 ID |
| `code` | `code` | 租户内唯一，同步冲突键 |
| `name` | `name` | |
| `spec` | `spec` | 规格 |
| `unit` | `unit` | 单位 |
| `category` | `category` | 类别 |
| `status` | `status` | `ENABLED` → MES 可用 |
| `purchase_price` / `sale_price` | 不同步 | 价格属 ERP 财务域，MES 不缓存 |
| `tenant_id` | `tenant_id` | 租户映射保持一致（见 §5） |

> MES 侧表名：`mes_biz_material_cache`、`mes_biz_supplier_cache`、`mes_biz_customer_cache`。业务表只存 `erp_material_id` 外键，不复制物料全字段。

### 3.2 生产订单下发（二期，ERP → MES）

**前置条件**：ERP 实现生产订单模块并开放以下接口（MES 侧先定义契约，ERP 按契约实现）：

```
GET /api/v1/openapi/production-orders?status=RELEASED&updatedTimeAfter={ts}&pageNum=1&pageSize=100
```

**响应字段契约**：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "records": [{
      "orderNo": "MO20261204001",
      "productCode": "MP-001",
      "productName": "输出轴",
      "planQty": 100,
      "unit": "件",
      "dueDate": "2026-12-10T00:00:00Z",
      "priority": 1,
      "bomVersion": "1.0",
      "routingCode": "RT-MP-001",
      "updatedTime": "2026-12-04T10:00:00Z"
    }],
    "total": 1
  },
  "traceId": "..."
}
```

**MES 侧接收**：`POST /api/v1/openapi/mes/production-orders`（ERP 推送，备选模式）或 MES 定时拉取（默认）。以 `orderNo` 幂等；创建工单时按 `routingCode` 匹配 MES 工艺路线，匹配失败进入异常池人工处理。

### 3.3 执行结果回写（二期，MES → ERP）

**Outbox 事件类型**：

| 事件 | 触发 | 载荷摘要 | ERP 目标（待实现） |
|---|---|---|---|
| `WORK_ORDER_COMPLETED` | 工单 `CLOSED` | `orderNo`, `productCode`, `qty`, `batchNo`, `finishedAt` | 生产订单完工 / 成品入库 |
| `MATERIAL_CONSUMED` | 报工确认 | `orderNo`, `materialCode`, `batchNo`, `qty`, `stationCode` | 库存出库 / 成本归集 |
| `INSPECTION_FAILED` | 检验 `FAIL` | `orderNo`, `defectCode`, `qty` | 质量模块（如有） |

**投递机制**：

1. 业务事务内写 `mes_outbox_event`（`event_id`, `event_type`, `payload`, `status=NEW`, `created_at`）；
2. 独立投递器轮询 `NEW` 事件，HTTP POST 到 ERP，成功后标记 `SENT`，失败标记 `FAILED` 并计数；
3. 重试 3 次后进入 `DEAD`，触发告警；提供管理页面手动重放；
4. 幂等键：事件 ID（ERP 侧需按 `eventId` 去重）。

---

## 4. 接口约定

### 4.1 统一响应

沿用 ERP 的 `Result<T>` 结构，MES 对外接口返回同样格式：

| 字段 | 说明 |
|---|---|
| `code` | `0` 成功，非 0 错误（MES 错误码段见规划文档） |
| `message` | 描述，错误时为用户可读原因 |
| `data` | 业务数据 |
| `traceId` | 链路追踪 ID，日志与响应保持一致 |

### 4.2 鉴权

- 集成账号独立（`erp-integration` / `mes-integration`），只授予必要端点权限；
- JWT 有效期 2 小时，过期自动刷新；
- 凭据存环境变量或配置中心，**禁止提交到仓库**。

### 4.3 幂等

| 入口 | 幂等键 | 冲突行为 |
|---|---|---|
| MES 接收生产订单 | `orderNo` | 已存在则返回现有工单，不重复创建 |
| ERP 接收执行回写 | `eventId` | 已处理则直接返回成功 |
| MES 主数据同步 | `erp_material_id` + `code` | 存在则更新，不存在则插入 |
| 报工提交 | `operationTaskId` + `idempotencyKey` | 返回原报工单 |

幂等键最终由数据库唯一索引兜底，应用层判断只是优化。

### 4.4 错误码（集成段 40000+）

| 码 | 含义 | 处理 |
|---|---|---|
| 40001 | ERP 认证失败 | 刷新 token 重试一次 |
| 40002 | ERP 不可用 / 超时 | 退避重试，MES 降级运行 |
| 40003 | 数据不存在 | 进入异常池，人工处理 |
| 40004 | 版本冲突 | 重新拉取后重试 |
| 40005 | 幂等冲突 | 按幂等规则返回 |

---

## 5. 租户与多工厂映射

| 场景 | 规则 |
|---|---|
| 单租户单工厂（一期默认） | `erp.tenant_id = 1`，`mes.tenant_id = 1`，一一对应 |
| 多租户 | 通过 `mes_integration_tenant_map(erp_tenant_id, mes_tenant_id)` 显式映射 |
| 多工厂 | ERP 组织 `sys_org` → MES `FactoryModel`，按 `org.code` 匹配 |
| 隔离 | 同步任务按租户分别执行，禁止跨租户写入 |

---

## 6. 落地清单

### 一期（M0~M5，现在就能做）

- [ ] MES `yichen-mes-openapi` 模块：`ErpClient`（物料/供应商/客户拉取，JWT 刷新）
- [ ] 本地缓存表 + Flyway 迁移 + 同步日志表
- [ ] 定时任务（30 分钟）与手动同步接口
- [ ] 同步失败告警与降级（用缓存继续运行）
- [ ] 与 ERP 的集成账号配置（文档化，不提交凭据）

### 二期（M6~M7，依赖 ERP 模块）

- [ ] 推动 ERP 实现生产订单模块并开放 `GET /api/v1/openapi/production-orders`
- [ ] MES 接收订单 → 工单转换，含路由匹配失败异常池
- [ ] Outbox 表与投递器，事件载荷契约冻结
- [ ] ERP 侧实现 `eventId` 幂等接收
- [ ] 库存模块落地后，补推物料消耗与成品入库

---

## 7. 待确认

1. ERP 侧是否愿意为集成新增 `updatedTimeAfter` 查询参数（避免全量拉取）？
2. 生产订单模块在 ERP 的排期——决定 MES 二期接口冻结时间；
3. 集成账号的权限边界（只读主数据 / 是否允许 ERP 推送订单到 MES）；
4. 多租户映射是否一期就需要，还是等首个多租户客户出现。

---

## 8. 实现方案：MES 完工入库回写（M7-A，2026-12-15）

> 前置结论：**ERP 侧已就绪，无需改动**。`yichen-erp` V16 已提供
> `POST /api/v1/open/v1/inventory/inbound`（scope `inventory:write`，请求体 `idempotencyKey` 幂等，
> HMAC-SHA256 签名链），本次只在 MES 侧补「签名客户端 + Outbox 投递器」。

### 8.1 链路

```
工单完工(complete) ─┬─ 状态机校验 + producedQty 汇总（同一本地事务）
                    └─ sys_outbox 写入 WO_COMPLETED（NEW）
                                  │
         OutboxDispatcher（每 5s 轮询 NEW / FAILED，单批 50 条）
                                  │  tenant_id → TenantContext
                                  ▼
                    ErpOpenApiClient（HMAC 签名，RestClient）
                                  │
             ERP: OpenApiSignatureFilter → OpenApiWriteService
                                  │
                   inv_stock 增加 + inv_transaction(MES_IN) + 幂等记录
                                  ▼
                    SENT（记录 sent_at）/ FAILED（retry_count+1, last_error）
```

### 8.2 报文字段映射（WO_COMPLETED → StockWriteRequest）

| Outbox payload | 来源字段 | ERP 字段 | 说明 |
|---|---|---|---|
| `docNo` | `wo_order.doc_no` | `externalNo` | 写入库存流水 `biz_no` 便于反查 |
| `productMaterialId` | `wo_order.product_material_id` | `materialId` | 一期引用 ERP 物料 ID（本地缓存口径） |
| `producedQty` | `wo_order.produced_qty` | `quantity` | 末工序合格数汇总；≤0 时跳过并标记 SENT |
| — | 配置 `yichen.mes.erp.default-warehouse-id` | `warehouseId` | MES 无仓库概念，先单仓映射 |
| — | 配置 `yichen.mes.erp.default-inbound-price` | `price` | 可空；空则 ERP 记 0 成本，BOM 落地后再回传实际成本 |

幂等键：`WO:<docNo>:FIN`（符合 ERP `^[A-Za-z0-9_.:-]{4,128}$`）。
同一工单重复完工/重投递不会重复入库；内容变化（如数量被改）会命中 ERP `40001` 幂等冲突，**不重试**、直接置 `DEAD` 并记 `last_error`。

### 8.3 投递语义

- 只投 `WO_COMPLETED`；其他 topic 保持 `NEW` 不动（留给后续消费者）。
- 成功（HTTP 200 且 `code=0`，含幂等命中 `idempotent=true`）→ `SENT` + `sent_at`。
- 失败 → `retry_count+1`、`status=FAILED`、`last_error` 截断 500 字；超过 5 次置 `DEAD`（不再自动重试）。
- 幂等冲突 `40001` / 参数错误 `10001` 属**不可恢复错误**，首次即 `DEAD`，避免无意义重试。
- 轮询任务用 `AtomicBoolean` 防重叠；异常只记日志，不影响主业务。

### 8.4 配置项（`yichen.mes.erp.*`）

| 配置 | 默认 | 说明 |
|---|---|---|
| `enabled` | `false` | 未配置凭据时保持关闭，MES 独立运行不受影响 |
| `base-url` | `http://127.0.0.1:18080` | 只填 scheme+host+port，不含 `/api/v1` |
| `app-key` / `app-secret` | 空 | 只走环境变量 `YICHEN_MES_ERP_APP_KEY/SECRET`，不入库不入仓 |
| `default-warehouse-id` | 空 | ERP 成品仓 ID；为空时投递直接失败并提示配置 |
| `default-inbound-price` | 空 | 见 8.2 |
| `dispatch-interval-ms` | `5000` | 轮询间隔 |
| `max-retry` | `5` | 超过转 `DEAD` |
| `timeout-ms` | `5000` | 连接/读取超时 |

### 8.5 表结构变更（V11）

`sys_outbox` 增两列：`last_error VARCHAR(500)`（最近一次失败原因）、`next_retry_at TIMESTAMP`（指数退避的下次可投递时间，避免故障期打爆 ERP）。
同步更新 `yichen-mes-admin/src/test/resources/schema.sql`。

### 8.6 本期不做

- ~~领料出库回写~~：已实现（M7-B），见第 9 章；
- **ERP → MES 生产订单下发**：ERP 侧无生产订单模块，继续 `sourceType=MANUAL`；
- **主数据拉取**：物料缓存表 `mes_material_cache` 属独立组件，单独一期做。

---

## 9. 实现方案：MES 领料发料 → ERP 出库（M7-B）

设计与业务规则见 `docs/material-issue-design.md`，本节只记实现与运行口径。

### 9.1 链路

```
领料单 DRAFT --issue--> 同一事务：扣来料批次(写谱系边) + sys_outbox(MATERIAL_ISSUED)
                              ↓ 轮询
                     MaterialIssueHandler 逐行 POST /api/v1/open/v1/inventory/outbound
```

- 主题 `MATERIAL_ISSUED`，载荷 `{issueDocNo, workOrderDocNo, lines:[{lineNo, materialId, quantity, batchNo}]}`；
- 一行一次调用：幂等键 `MR:<issueDocNo>:<lineNo>`，`externalNo` = 领料单号，备注带工单号与批次号；
- 仓库取 `default-issue-warehouse-id`（原料仓），与成品仓 `default-warehouse-id` 分开；
- 部分成功：整条事件标 `FAILED` 重试，已成功行被 ERP 幂等拦下，最终一致；
- 出库不传 `price`，成本按 ERP 移动加权。

### 9.5 红冲（退料）→ ERP 反向入库（M7-D）

设计与规则见 `docs/material-return-design.md`。

```
领料单 ISSUED --reverse--> 同一事务：回补来料批次(写 RETURN 边) + sys_outbox(MATERIAL_RETURNED)
                                ↓ 轮询
                      MaterialReturnHandler 逐行 POST /api/v1/open/v1/inventory/inbound
```

- 主题 `MATERIAL_RETURNED`，载荷与 `MATERIAL_ISSUED` 同构；
- 幂等键 `MR:<issueDocNo>:<lineNo>:RET`（与出库键区分，重投不会互相顶掉）；
- 仓库仍取 `default-issue-warehouse-id`：从哪个仓出就从哪个仓回；
- **不传 `price`**：MES 不知道 ERP 成本。ERP 侧 `inventory/inbound` 的语义是"未传价格则沿用该物料在该仓库的当前结存成本"，避免按 0 入账稀释移动加权成本。

### 9.2 模块边界

`execution` 不能依赖 `trace`（trace 已依赖 execution），因此执行域只声明 `MaterialConsumePort`，由 trace 的 `MaterialConsumePortImpl` 实现：校验批次属于该物料（30027）后调用 `BatchService.consume`。

### 9.3 配置新增

| 配置 | 环境变量 | 说明 |
|---|---|---|
| `default-issue-warehouse-id` | `YICHEN_MES_ERP_ISSUE_WAREHOUSE_ID` | 原料仓 ID；为空时领料投递直接失败 |

### 9.4 联调证据（2026-12-15）

- ERP 原料仓 `WH-MES-RAW` 播种 100 → MES 发料 12 → ERP 结存 88，流水 `biz_type=MES_ISSUE`、`biz_no=MR202612150001`、`quantity=-12`；
- MES 批次 40 → 28，谱系边类型 `CONSUME`；
- 重复发料：MES 侧 30025 拦截，批次不再扣减；
- 重投验证：把 Outbox 置回 `NEW` 重推，ERP 返回 `idempotent=true`、结存仍 88、MR 流水仍 1 条。

## 10. 实现方案：物料主数据拉取（M7-C）

此前 MES 完全没有物料表，领料页让用户手填 19 位 ERP 物料 ID，现场不可用；ERP 侧 `GET /api/v1/open/v1/base/materials`（scope `base:read`）一直无人消费。

**方向**：单向拉取，ERP 是唯一权威，MES 只落只读快照 `md_material`（`erp_material_id` 为业务唯一键），单据仍引用 ERP 物料 ID，不改写主数据。

**同步**：`updatedTimeAfter` 水位增量（首次全量），一页 200 条一个事务，翻页使用固定水位，ERP 逻辑删除的记录本地同步删除；定时 10 分钟 + 手动 `POST /api/v1/base/materials/sync`，失败只记日志不影响主业务。

**联调结果**：定时与手动同步均通过，MES 缓存条数与 ERP 存活物料一致（10 条，13 条已删除被接口过滤）；领料页改为远程搜索下拉，发料后 ERP 流水 `biz_no=MR202612150008`、`quantity=-3` 正常生成。

细节见 `docs/material-cache-design.md` 第 9 章。

## 11. 实现方案：结存查询（M8-B2，反向读）

领料建议要显示"够不够"，MES 需要按物料读 ERP 结存。方向与物料主数据相同（ERP 权威、MES 只读），但不落库——库存随时变，缓存反而误导。

**接口**：`GET /api/v1/open/v1/inventory/stocks?pageNum&pageSize&materialId&warehouseId`，**scope `inventory:read`**，返回 `OpenPage<InvStock>`。

**scope 是易漏点**：MES 开放应用最初只授了 `inventory:write,base:read`（回写够用），新增读能力后必须先补库：
```sql
UPDATE sys_open_app SET scopes = scopes || ',inventory:read' WHERE app_key = '<MES 的 appKey>';
```
否则签名与路径都正确，却返回「无权限访问」，排查时容易误判成签名问题。

**代码落位**：执行域只声明 `execution.stock.MaterialStockPort` 端口，`openapi.adapter.ErpMaterialStockAdapter` 实现（`ErpOpenApiClient.fetchStock` → 按 `defaultIssueWarehouseId` 过滤取首条）。契约：**未启用 / 超时 / 无记录 / 无权限一律返回 null**，前端显示"库存未知"，绝不把 null 当 0 报缺料。

**依赖顺序**：ERP 的开放接口签名校验依赖 Redis（nonce 去重）。Redis 不在线时 ERP 对所有开放接口回 503「签名校验服务暂不可用」；若 ERP 进程早于 Redis 启动过，Lettuce 不会自愈，**必须重启 ERP**。联调顺序：`yc-redis` + `yichen-postgres` → ERP(18080) → MES(18081)。

## 12. 实现方案：采购执行状态回查（M12-A，按需读）

MES 推完请购单后不知道后续进展，页面需要「PR 审了没 → 转 PO 没 → 到了多少」。

**接口**：`GET /api/v1/open/v1/purchase/requisitions/status?docNos=PR…,PR…`，**scope `purchase:read`**，最多 20 个单号，返回：

| 字段 | 说明 |
|---|---|
| `docNo` | PR 单号（回显） |
| `status` | PR 状态；查不到给 `MISSING`（被删或跨租户），与「未转单」区分 |
| `orderNo` / `orderStatus` | 转出的 PO 单号与状态，未转单为 null |
| `requestedQty` | PR 全部行数量合计 |
| `receivedQty` | 对应 PO 中**同物料**行 `received_qty` 合计（部分转单也不会错配） |
| `closed` | 是否已关闭 |

**scope 同款坑**：MES 应用要补 `purchase:read`（M11-B 补的是 `purchase:write`），否则 403：
```sql
UPDATE sys_open_app SET scopes = scopes || ',purchase:read'
 WHERE app_key = '<MES 的 appKey>' AND scopes NOT LIKE '%purchase:read%';
```

**签名坑（GET 带逗号）**：签名串里的 query 值按 `URLEncoder` 编码，逗号必须写成 `%2C`。手工用脚本验证时若传裸逗号，会得到 401「签名不匹配」，看起来像密钥错。Java 客户端 `canonicalQuery` 已自动编码，只有手工联调要注意。

**契约**：只读、可降级。执行域声明 `execution.procurement.RequisitionProgressPort`，`openapi.adapter.ErpRequisitionProgressAdapter` 实现；未启用集成注入 Noop（空进度），调用异常由 `PurchaseRequisitionPushService.recent(limit, withErp)` 捕获后只写 `progressError`，列表照常返回。**不落库**——状态以 ERP 为权威，避免两份真相。细节见 `docs/requisition-progress-design.md`。

## 13. 实现方案：采购在途回读（M12-B，按需读）

净需求只扣结存会导致「昨天推过 PR、今天再推一次」的重复采购，因此 MES 算建议采购量时要再扣一层**在途**。

**接口**：`GET /api/v1/open/v1/purchase/in-transit?materialIds=1,2,3`，**scope `purchase:read`**，最多 50 个物料，只返回有在途的物料：

| 字段 | 口径 |
|---|---|
| `purchaseOrderQty` | `purchase_order.status=APPROVED` 且行 `quantity > received_qty` 的差额合计 |
| `requisitionQty` | `pur_requisition.status ∈ (SUBMITTED, APPROVED)` 的行数量合计（未转单；已转单交给 PO，不重复） |
| `inTransitQty` | 上两者相加 |
| `openOrderCount` | 涉及采购订单张数 |

**「没返回」不等于 0**：接口只回有在途的物料，所以 MES 侧必须把「接口失败」与「确实没有在途」分开。`RequirementPlanServiceImpl` 在端口抛异常时给每行打 `inTransitUnknown`、结果打 `inTransitUnknownCount`，`netQty` 置 null，且 `push` 过滤掉这些行——**宁可少推，不可重复买**。真机验证：临时摘掉 `purchase:read` → 页面行变「在途未知」、建议采购量为空；恢复 scope 后立刻回到 `314 / 100`。

**已到货不重复算**：到货入库后数量已进 ERP 结存（`inv_stock`），在途只统计未收货差额。所以齐套校验保持只按结存判断（在途不能放工单进车间）。细节见 `docs/in-transit-supply-design.md`。
