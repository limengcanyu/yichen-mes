# 委外工序下发与发料设计（M119）

> 前置：M118 已交付「工序可标委外（五列）+ ERP 委外单开放建单/查询」。本期把「委外单下发」与「按工序发料」接通，收货与成本回写留到 M120。
> 目标：中小离散制造最常见的委外形态——**我方供料、外协厂只做工序、按件付加工费**。

## 1. 现状与三条已核实的事实

| 事实 | 证据 |
|------|------|
| ERP 的委外发料自己就出库并记账：`SubcontractService.issue` 调 `inventoryService.issueForLine(..., "SUBCON_OUT", ...)`，且 `SUBCON_OUT / SUBCON_IN` 已在 ERP `BOOKED_TRANS_TYPES` 白名单 | `SubcontractTest` 第 411 行断言「差额不应变化」 |
| MES 普通领料是「本地扣批次 + outbox → ERP `/open/v1/inventory/outbound`（`MES_OUT` 流水）+ ERP 记账」 | `MaterialIssueServiceImpl.issue` → `MaterialIssueHandler.outbound` |
| 组件能挂到工序：`BomLine.operationSeq`；领料行能挂到工序：`MaterialIssueLine.operationTaskId` | 两个实体字段 |

由此推出两条硬约束：**① 委外发料绝不能既走 `/inventory/outbound` 又走委外单发料**（ERP 会双扣库存、双记 1405）；**② MES 本地的现场账该扣还是要扣**，否则现场账与总账从这一天起对不上。

## 2. 决策

### D1 下发是「手动按钮」，不是 `release` 自动
`release` 是工单核心动作，不该被外部系统可用性拖死（ERP 抖动时 `release` 失败会把整张工单卡在 `SCHEDULED`）。改成工单详情页「下发委外」按钮：读该工单所有 `is_outsourced=true` 的任务，逐条调 ERP 建单（`create` + `submit`），结果落本地台账。失败只影响这一条，可重试。

### D2 委外单的组件来自「该工序的 BOM 行」
按 `BomLine.operationSeq == 该工序 seq` 归集，`qtyPer` 直接作为 `qtyPerUnit`。若该工序没有专属组件行（`operation_seq` 全为空或都不等于该 seq）→ **不拦，生成无组件委外单**（外协包工包料的合法形态），页面给黄字提示「本工序未挂组件，按纯加工费委外」。这一条与 SAP 的「外协 BOM 行挂工序」同口径，但不做「组件从父件反推」的猜测。

### D3 发料按工序归集，不做整单齐发
只发该工序的组件，量上限两道：MES 侧 ≤ 该工序需求量（工单量 × `qtyPer` ×（1+损耗率）），ERP 侧 ≤ 委外单组件待发量。整单齐发会让「同一物料同时供两道工序」时无法判断哪一份属于外协厂，退料时也归不回工序——这是 M118 遗留的未决问题，本期定为**按工序**。

### D4 发料只调 ERP 委外发料，不走 outbound
MES 侧：本地扣批次（现场账，与普通领料一致）+ 写 outbox。**实现上不新增 topic**：仍发 `MATERIAL_ISSUED`，`MaterialIssuedPayload` 加 `scene` / `subcontractNo` 两个字段，`MaterialIssueHandler` 按 `scene` 分流——`NORMAL` 走 `outbound`，`SUBCONTRACT` 调 **ERP 委外单发料接口**（ERP 内部完成 `SUBCON_OUT` 出库与 1405 记账），**不调 `/inventory/outbound`**。

> 复盘：原设计写「新 topic `mes.subcontract.issued` + 新 handler」，落地时改成「同 topic + scene 分流」。理由是 outbox 的重试、死信、幂等、对账看板全部按 topic 统计，多开一个 topic 等于把这四套再抄一遍；而 `MATERIAL_ISSUED` 的语义本来是「领料已发」，委外发料是它的子形态，用 scene 区分更贴事实。

### D5 复用领料单，不新建表
`wo_material_issue` 加 `issue_scene`（`NORMAL` / `SUBCONTRACT`）+ `subcontract_no`（ERP 委外单号）。理由：批次扣减、序列号、退料、红冲、outbox 全已实现；新建一张表意味着把这五条链路各抄一遍。代价是领料列表要多一个「场景」列与筛选，可接受。
`MaterialIssueHandler` 按 payload 里的 `scene` 分流：`NORMAL` → `outbound`，`SUBCONTRACT` → `subcontractIssue`。

### D6 ERP 侧扩两个开放接口
1. **查询接口补组件明细**（M118 的 `GET /open/v1/purchase/subcontracts` 只回 `componentCount`，MES 发料要按物料算待发量）。
2. **新增委外发料** `POST /open/v1/purchase/subcontracts/{bizNo}/issues`，scope `purchase:write`。
   组件匹配口径：**按 `materialId` 匹配**，不把 ERP 内部组件 id 泄漏给 MES——id 一旦跨系统，ERP 重建单据就会失配。
   原设计留了「同一物料在委外单里出现多行 → 要求传 `componentLineNo` 精确定位」的分支，落地后是**防御死代码**：ERP `SubcontractService.validate` 在建单阶段就禁止「同一成品行下组件物料重复」，发料时不可能出现同物料多行（已在 `resolveComponent` 里注释说明，`componentLineNo` 字段保留但只做校验提示）。

## 3. 表结构（MES V61）

```sql
-- 工单 × 委外工序 × ERP 委外单 的下发台账（一工序一条，幂等键唯一）
CREATE TABLE wo_subcontract_dispatch (
  id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, doc_no VARCHAR(32), version INT NOT NULL DEFAULT 0,
  work_order_id BIGINT NOT NULL, operation_task_id BIGINT NOT NULL, operation_seq INT NOT NULL,
  supplier_id BIGINT NOT NULL, supplier_name VARCHAR(128),
  external_no VARCHAR(64) NOT NULL,      -- 传给 ERP 的 externalNo = 工单号-工序号
  biz_no VARCHAR(32),                    -- ERP 回的单号 SCxxxx
  status VARCHAR(16) NOT NULL,           -- DISPATCHED / FAILED / CLOSED
  component_count INT NOT NULL DEFAULT 0, total_processing_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
  last_error VARCHAR(500), dispatched_at TIMESTAMP,
  created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE,
  remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_wo_subcontract_dispatch_task ON wo_subcontract_dispatch(tenant_id, operation_task_id) WHERE deleted = FALSE;

ALTER TABLE wo_material_issue ADD COLUMN issue_scene VARCHAR(16) NOT NULL DEFAULT 'NORMAL';
ALTER TABLE wo_material_issue ADD COLUMN subcontract_no VARCHAR(32);
```

`external_no` 取 `工单号-工序序号`（如 `WO202612280001-10`），既满足 ERP 的 `externalNo` 语义，又让「同一工单重下发给同一工序」天然命中业务键查重（M118 已实现 `(external_no, source_ref)` 双查重，`source_ref` 继续用**工单 id**）。

## 4. 契约

### 4.1 ERP 查询接口补组件（对 M118 的 `GET /open/v1/purchase/subcontracts` 增量）
```json
{ "externalNo": "SC-E2E-M118-1", "bizNo": "SC202612-009", "status": "APPROVED",
  "items": [{ "lineNo": 1, "materialId": "...", "quantity": 10, "receivedQty": 0,
              "components": [{ "lineNo": 1, "materialId": "...", "materialCode": "MAT-001",
                               "qtyPerUnit": 1, "requiredQty": 10, "issuedQty": 0, "pendingQty": 10 }] }] }
```

### 4.2 ERP 委外发料（新增）
`POST /api/v1/open/v1/purchase/subcontracts/{bizNo}/issues`，scope `purchase:write`
```json
{ "idempotencyKey": "m119-issue-<uuid>", "issueDate": "2026-12-29",
  "lines": [{ "materialId": "...", "componentLineNo": 1, "quantity": 4, "batchNo": "B-01" }] }
```
回体：`{ "bizNo": "SC202612-009", "issueNo": "SCL202612-001", "postedLines": 1, "totalCostAmount": 42.0, "componentPending": [{ "materialId": "...", "pendingQty": 6 }], "idempotent": false }`

幂等键落 `sys_open_idempotency`（复用 M24-G/M118 同一张表）；重复键回缓存、同键不同体 `40001`。
**业务校验**：`quantity` 必须 > 0；超过 `pendingQty` 回 `10001 超出待发量（待发 6）`；委外单必须是 `APPROVED`（`SubcontractService.issue` 走的是 `requireApproved`，`SUBMITTED`/`CLOSED` 回 `30002`）。发料单号沿既有前缀 `SCL` + 期间。

### 4.3 MES 侧接口
- `POST /api/v1/execution/orders/{id}/subcontracts/dispatch` → 逐工序下发，回 `[{operationSeq, bizNo, status, message}]`
- `GET /api/v1/execution/orders/{id}/subcontracts` → 台账（含组件数、加工费合计、失败原因）
- `POST /api/v1/execution/subcontract-issues`（创建委外发料单，明细行挂 `operationTaskId`）与 `POST /{id}/issue`（审核发料）——沿用领料单的两段式，只是 `issue_scene=SUBCONTRACT`

## 5. 测试计划（MES `SubcontractDispatchTest` / ERP `OpenApiSubcontractIssueTest`）

| # | 用例 | 断言 |
|---|------|------|
| T1 | 下发一张含 1 道委外工序的工单 | 台账 1 条 `DISPATCHED`，ERP 侧有 `SC` 单，`componentCount` = 该工序 BOM 行数 |
| T2 | 重复下发同一工序 | 台账仍 1 条，ERP 不新建单（业务键命中），`status` 不回退 |
| T3 | 工序未挂组件 | 仍下发成功，`componentCount=0`，接口回提示文案 |
| T4 | 非委外工序不下发 | 台账只含 `is_outsourced=true` 的任务 |
| T5 | 发料量 > 工序需求量 | `10001`，本地批次不扣 |
| T6 | 发料量 > ERP 待发量 | ERP 回 `10001 超出待发量`，outbox 事件落 `FAILED` 可重推 |
| T7 | 发料成功 | 本地批次减、`wo_material_issue.status=ISSUED`、ERP `SUBCON_OUT` 一条、组件 `issuedQty` 增加、1405 减少 |
| T8 | 同一发料单重推 outbox | ERP 幂等，`SUBCON_OUT` 仍一条 |
| T9 | 委外发料**不**写 `MES_OUT` | `inv_transaction` 里该物料只有 `SUBCON_OUT`，没有 `MES_OUT`（D4 的反向锁） |
| T10 | 委外单 `CLOSED` 后发料 | `30002` |
| T11 | 无组件委外单发料 | `10001 该委外单没有组件行` |

**反向验证（必须实红后恢复）**
- A 把 `SubcontractIssueHandler` 改成仍调 `outbound` → T9 红（出现 `MES_OUT`）、T7 的组件 `issuedQty` 不增。
- B 去掉 MES 侧「发料量 ≤ 工序需求量」校验 → T5 红。
- C 下发台账去掉 `operation_task_id` 唯一键 → T2 红（台账 2 条）。
- D ERP 发料不校验 `pendingQty` → T6 红（超发成功）。

## 6. 真机验收清单

1. 重打 ERP、MES jar，按 ERP → MES 重启；核对 `select version from flyway_schema_history` 最新为 ERP **`V98`**（M119 没有新 ERP 迁移，只加接口与 DTO）、MES `V61`。
2. 工单页下发委外：`WO202612280001` 的 OP10（M118 已建委外工序）→ 台账出现 `SC` 单号；再点一次不新增。
3. 建委外发料单：明细为该工序组件，审核发料 → `psql` 查 `wo_material_issue.issue_scene='SUBCONTRACT'`；ERP `inv_transaction` 出现 `SUBCON_OUT` 且无 `MES_OUT`；`pur_subcontract_component.issued_qty` 增加；`open/v1/purchase/subcontracts` 查询 `pendingQty` 减少。
4. 超发一次：数量 > 待发量 → 页面报 `超出待发量`，本地批次未扣。
5. 浏览器回归 `node e2e/m119-subcontract-dispatch.mjs`（回仓库根跑，21 例）：工单抽屉的委外下发区 → 委外单表（ERP 单号 / 已下发 / 待发 0）→ 领料页场景切换（切委外出现「ERP 委外单」与「委外工序」列，切回普通消失）。

## 7. 不在本期（M120）

委外收货（`/receipts`）与「加工费进成本」：收货时把加工费按件摊进工单成本、成品入库成本、以及 1405/5001 的结转；退货（`/returns`）与「已收未用组件」回冲同批处理。

## 8. 风险与取舍

- **D5 复用领料单**会让「领料」与「委外发料」共用一张表，报表口径必须按 `issue_scene` 拆开（MES 领料统计、ERP 对账事件都要认这一列）。若后续出现「委外发料需要独立审批流」，再拆表。
- **D4 让 ERP 成为委外发料的库房权威**：MES 本地批次账是现场账，若 ERP 发料失败而本地已扣，靠 outbox 重推收敛；期间两边不一致，页面必须显式展示 `FAILED` 与失败原因（复用 M110 死信台）。
- **`external_no = 工单号-工序序号`**：若工单号允许改（当前不允许），映射会漂移；这条写进 AGENTS 的约束里。

## 9. 真机验收踩到的坑与修复（M119 落地后补记）

主链路已跑通：MES 下发 → ERP `SC202612-010`（`APPROVED`，组件待发 10）；MES 委外发料 `MR202612290001` 4 件 → ERP `SCL202612-010` `POSTED`、成本 22.4324、库存 108→104、台账只有 `SUBCON_OUT`、凭证 `PZ20261229-001`（借 1408 / 贷 1405）。以下六条是这轮踩出来的：

1. **`sourceType` 只接受 `MES_WO`，MES 曾经发 `WRO`**：首轮下发全 FAILED，`error_msg` 是「来源类型只接受 MES_WO」。已把 `ErpSubcontractWriteRequest` 的字段默认值、`SubcontractDispatchService.send` 与测试断言一起改成 `MES_WO`。**「子系统的类型码对不上 ERP 白名单」这类错误只在真机出现，单测里两边都用自己的常量，一定对得上。**
2. **ERP 查询接口只认 `externalNo`，不认 `bizNo`**：MES 页面给用户看的是 ERP 单号（`SC202612-010` = bizNo），但 `GET /subcontracts?externalNos=` 只按 externalNo（`SCD2026120001`）过滤。第一版直接把页面上的 SC 号传过去 → 查不到 → 空 Map → **待发量校验被静默跳过**，超发照样发出去并进 DEAD。修法：`SubcontractPendingPortImpl.externalNoOf()` 先用 `wo_subcontract_dispatch` 的 `erp_biz_no` 反查本地 `doc_no`，再查 ERP；查不到就原样返回（让 ERP 兜底）。**判据：跨系统「按号码查单据」时，先确认对面认的是哪个号段，别拿展示号当查询键。**
3. **发料成功但 `error_msg` 没清掉，页面一直显示上次失败原因**：`record.setErrorMsg(null)` 被 `updateById` 跳过（ERP 坑 16 / 本仓同款）。改成成功后 `lambdaUpdate().set(errorMsg, null).set(updatedTime, now)` 显式清。
4. **超发拦截提示里出现「物料 null」**：`Map<Long, String> codes` 用 `putIfAbsent(id, line.getMaterialCode())`，而页面的最小入参只有 `materialId`——`getOrDefault` 在 key 存在但 value 为 null 时不触发默认值。改成落 `materialLabel(line)`（已有兜底 helper：code 为空用 id）。单测原先「自带 materialCode」，断言抓不到，已补 `UPDATE wo_material_issue_line SET material_code = NULL` 模拟真机入参，并加「提示里不能含 null」的断言（反向验证实红）。
5. **ERP 发料回执 `issueNo` 返回的是最旧的那张单**：`SubcontractView.issues` 是「`issue_date desc, id desc`」，`OpenApiSubcontractService.latestIssueNo` 却取 `get(size-1)` → 拿到最旧。真机第二次发料（新建 `SCL202612-011`）回执写的是 `SCL202612-010`。修法两条一起做：`SubcontractView` 加 `lastIssueNo`，`SubcontractService.issue` 显式回填本次单号、开放接口优先用它；兜底 `latestIssueNo` 改成取 `get(0)`。**凡「列表 + 取最后一条当最新」的写法，都要先确认 SQL 的排序方向。**
6. **`sys_outbox` 有 `send_status` 与 `status` 两列，`status` 是死列**（全为默认 `NEW`，代码与索引都用 `send_status`）：排障时按 `status` 查会得出「所有事件都没发」的错误结论。未清理，先记账；同类「同名不同义/一列多义」的冗余列在排查前先 grep 一遍谁在用。另外 outbox **成功也会把回执摘要写进 `last_error`**（如 `issueNo=SCL202612-010，postedLines=1`），页面别把它当失败原因展示。
