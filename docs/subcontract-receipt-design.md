# M120 委外收货与成品成本闭合（设计文档）

> 上游：M118（委外工序标记 + ERP 委外单开放契约）、M119（下发与委外发料，已交付）。
> 目标：把「外协厂把件送回来」这一半闭环——收货入库、加工费进成本、与 MES 完工入库不打架。
> 状态：**已实现并真机验收**（2026-12-29）。三点决策已由用户确认（见 §6），真机结论见 §10。

## 1. 现状（动手前已核实的代码事实）

- **ERP 收货侧早已完整**：`SubcontractService.receive(id, SubcontractReceiptRequest)` 已做四件事——
  ① 成品入库 `SUBCON_IN`，单位成本 = `料钱 + 加工费`（料钱按 `pur_subcontract_item.issued_component_amount` 比例摊、**末次收货吸尾差**）；
  ② 凭证 `借 1405 / 贷 1408（组件）/ 贷 2202（加工费）`，金额为 0 的分录不加行；
  ③ 只对加工费生成应付（`ARAP_BIZ_RECEIPT`，到期日 = 收货日 + 供应商账期）；
  ④ 回写 `received_qty` / `received_component_amount`。
- **MES 完工入库是另一条路**：`WO_COMPLETED` → `ErpOpenApiClient.inbound(/open/v1/inventory/inbound)`，数量取 `WorkOrder.producedQty`（= **末工序合格数**，成品口径），成本分项取「材料 / 人工 / 制造费用」。
- **MES 侧没有任何成本表**：`execution` 模块 grep `cost` 只命中批次快照的 `costPrice`。MES 的成本事实全在 ERP，MES 只展示。
- **真机夹具**：`WO202612290001` 的路线 `RT-MKL-E2E` 只有一道工序（seq 10 外协热处理），所以「末工序」= 这道委外工序，可以真机验收。
- **委外单的成品行 = 工单产出物料**：MES 下发时 `items` 只建一行，`materialId = workOrder.productMaterialId`。ERP 收货只能收这一行。

## 2. 关键冲突（本期真正要解的问题）

如果直接「收货 + 完工入库都做」，同一批成品会**入两次账**：

| 动作 | 谁做 | 入到哪 | 数量 |
|---|---|---|---|
| ERP 委外收货 | `receive` | `sub.warehouseId`（真机 = `WH-MES-RAW`） | 收回数量，成本含料+加工费 |
| MES 工单完工入库 | `WO_COMPLETED` | `default-warehouse-id` | `producedQty`（末工序合格数），成本分工序算 |

两者数量都是「这批成品」，仓库不同但物料相同 → 总量虚增，且两边成本口径不一致（一边含加工费、一边不含）。

## 3. 决策

### D1 收货只对「末工序委外」开放

中间工序委外（例如首道热处理后还要继续加工）收回的是**半成品**：ERP 收货会把它按成品口径入到 `WH-MES-RAW`，而 MES 后续工序仍按现场账继续加工，ERP 库存与 MES 现场账立刻打架，且该半成品不会被任何 MES 领料消耗掉（MES 不向 ERP 领半成品）。

本期规则：**只有 `operationSeq == 该工单末工序 seq` 的委外工序允许收货**，其它工序点收货返回 `10001 中间工序委外的收货请在 ERP 处理（M121 支持）`。中间工序的收货 / 库存对冲留 M121，与「退货」「已收未用组件回冲」一起做。

### D2 末工序委外的成品，唯一入库点是 ERP 委外收货

`WO_COMPLETED` 推 ERP 入库时，数量改为 **`producedQty − 该工单委外已收数量`**：
- 二者相等（整单委外）→ 数量为 0 → **跳过入库**，日志与 outbox 摘要写明「产出已由委外收货入库 `SCRxxxx`，跳过重复入库」；
- 部分委外（工单既自制又委外）→ 只入自制那部分。

实现位置：`WorkOrderServiceImpl` 组 payload 时带 `subcontractReceivedQty`（本地台账累加），`WorkOrderCompletedHandler` 里做减法并留痕。**`WorkOrder.producedQty` 不动**——它是「末工序合格数」的事实，报表口径不能因为入库方式变化而漂移。payload 加字段而不是直接改 `producedQty`，是为了出问题时能看出「为什么这次入库数比产出数少」。

### D3 加工费成本不重算

「料钱 + 加工费」的合并、按比例摊、末次吸尾差、凭证与应付，ERP `receive` 已全部实现且有 `SubcontractTest` 21 例守着。MES 侧**不做第二份成本计算**，只把回执里的 `componentCostAmount / processingAmount / totalAmount / receiptNo` 落台账展示。

对标口径：这与 SAP 的「外协 PO 收货时按 `assembly scrap + component consumption` 结转、加工费进 `2202`」一致；差异是本项目不做「外协件单独估价科目」。

### D4 MES 侧新增收货台账 `wo_subcontract_receipt`

一张委外工序可以分多次收货（ERP 支持收到订单数量为止），所以台账是「一次收货一行」，不是「一工序一行」：

```sql
CREATE TABLE wo_subcontract_receipt (
  id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, version INT NOT NULL DEFAULT 0,
  dispatch_id BIGINT NOT NULL,              -- wo_subcontract_dispatch.id
  work_order_id BIGINT NOT NULL, operation_task_id BIGINT NOT NULL, operation_seq INT NOT NULL,
  receipt_date DATE NOT NULL,
  quantity DECIMAL(18,4) NOT NULL,           -- 本次收回数量
  component_cost_amount DECIMAL(18,4) NOT NULL DEFAULT 0,  -- ERP 回执：料钱（我方供料成本）
  processing_amount DECIMAL(18,4) NOT NULL DEFAULT 0,      -- ERP 回执：加工费
  total_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
  erp_receipt_no VARCHAR(32) NOT NULL,       -- SCRxxxx
  status VARCHAR(16) NOT NULL,               -- POSTED（同步调用，无中间态）
  seq_no INT NOT NULL,                       -- 第几次收货（幂等键的一部分）
  created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, deleted BOOLEAN DEFAULT FALSE,
  remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_wo_subcontract_receipt_no ON wo_subcontract_receipt(tenant_id, erp_receipt_no) WHERE deleted = FALSE;
CREATE INDEX idx_wo_subcontract_receipt_order ON wo_subcontract_receipt(work_order_id, deleted);
```

不给 `wo_subcontract_dispatch` 加 `received_qty` 列：收货量 = 台账 `SUM(quantity)`，一处存两处写必然漂。

### D5 收货同步调用，不新增 outbox topic

发料走 outbox 是因为它有**本地副作用**（扣批次、写谱系）必须先落本地账；收货没有本地扣减，只有「外部写 + 落台账」，所以：

- 页面点「收货」→ MES 同步调 ERP `POST /open/v1/purchase/subcontracts/{bizNo}/receipts` → 成功才写台账 → 失败把 ERP 的 `code/message` 原样抛给页面（不吞）。
- 幂等键 `SUBCON_RCPT:{dispatchId}:{seqNo}`，`seqNo = 台账已有行数 + 1`。连点两次（并发或重试）拿到同一个 `seqNo` → ERP 幂等命中回同一张单，台账插入撞唯一索引 → 判为幂等，回既有行而不是报错。
- 前置校验：收货前先查 ERP 待收量（`quantity − receivedQty`），超出同步返回 `10001 收货数量超过订单数量（物料 X 还可收 N）`，不到等 ERP 兜底。

**为什么不复用 `WO_COMPLETED`**：投诉语义不同（一个是成品入库、一个是外协收货），且 D2 要求按「委外已收」扣减完工入库量——两条事件混在一个 topic 里会让 D2 的减法读到还没成功的收货。

### D6 ERP 开放接口：收货写接口 + 待收量

1. `POST /open/v1/purchase/subcontracts/{bizNo}/receipts`（scope `purchase:write`），与 M119 发料同构：
   ```json
   { "idempotencyKey": "...", "receiptDate": "2026-12-29",
     "lines": [{ "materialId": "...", "itemLineNo": 1, "quantity": 4, "batchNo": "B-01", "serialNos": "" }] }
   ```
   `materialId` 定位成品行（本单只一行）；`itemLineNo` 是兜底（一张单将来若多行同物料）。**不暴露 `itemId`**，与发料不暴露 `componentId` 同一条原则。
2. 回体：`{ bizNo, externalNo, receiptNo, postedLines, componentCostAmount, processingAmount, totalAmount, itemPending[], idempotent }`。
3. `SubcontractStatusView.Item` 补 `pendingQty`（= `quantity − receivedQty`），MES 待收量直接用，不再自己减。

### D7 退货与「已收未用组件」回冲切口 M121

`/returns`（把已发未用的组件退回我方）与「中间工序委外收货」一起做：两者都要处理「ERP 库存与 MES 现场账对不平」的同一类问题，分开做会各写一套对冲逻辑。本期只留接口位（不实现，不注册权限码）。

## 4. 链路时序（末工序委外）

```
MES 工单抽屉「委外工序下发」→ ERP 建单（M119）
    ↓
MES 领料页「委外发料」→ ERP 发料（SUBCON_OUT，1405→1408）
    ↓
外协厂送回 → MES 委外区「收货」（数量，默认剩余待收）
    ↓ 同步
ERP receive → SUBCON_IN 入库（单位成本 = 料钱 + 加工费）+ 凭证（1405/1408/2202）+ 应付（加工费）
    ↓ 回执
MES 写 wo_subcontract_receipt（数量 / 料钱 / 加工费 / SCR 单号）
    ↓
MES 报工末工序 → 工单完工 → WO_COMPLETED
    ↓ payload 带 subcontractReceivedQty
handler 算 quantity = producedQty − 委外已收 → 等于 0 则跳过入库并留痕
```

## 5. 测试清单

**ERP `OpenApiSubcontractReceiptTest`（10 例）**

| # | 场景 | 断言 |
|---|---|---|
| T1 | 收货成功（先发 4 件、收 4 件） | `SUBCON_IN` 一条、库存 +4、`componentCostAmount = 已发料钱`、`processingAmount = 4 × 单价`、凭证三行（1405/1408/2202）、应付一条（只加工费）、`receiptNo` 为本次新建 |
| T2 | 分两次收（4 + 6） | 第二次 `componentCost = issued − 已收料钱`（末次吸尾差，不留残）、`receivedQty` 累计 10、`pendingQty` 0 |
| T3 | 超收（待收 6 收 7） | `10001 收货数量超过订单数量（物料 X 还可收 6）`，不留收货单、库存不动 |
| T4 | 单不存在 | `10004` |
| T5 | 单据 `SUBMITTED` 收货 | `30002` |
| T6 | 同幂等键重放 | `idempotent=true`、`SUBCON_IN` 仍一条、`receiptNo` 相同 |
| T7 | 同键不同体 | `40001` |
| T8 | 加工费单价 0（纯包工包料） | 凭证只有两行（1405/1408）、**不生成应付**（坑 60） |
| T9 | 数量 ≤ 0 / 负 | `10001` |
| T10 | 物料不在本单 | `10001 该委外单没有这个成品行` |

**MES `SubcontractReceiptTest`（9 例）**

| # | 场景 | 断言 |
|---|---|---|
| M1 | 末工序委外收货成功 | 台账 1 行、`erpReceiptNo` 为 `SCR` 前缀、金额与回执一致、dispatch 状态不变 |
| M2 | 非末工序委外收货 | `10001 中间工序委外的收货请在 ERP 处理（M121 支持）`，不调 ERP |
| M3 | 超收 | 同步 `10001`，台账 0 行 |
| M4 | ERP 报错（如 `30002`） | 原样抛 `code/message`，台账 0 行 |
| M5 | 幂等键生成 `SUBCON_RCPT:{dispatchId}:{seqNo}` | 第一次 seqNo=1，第二次 seqNo=2 |
| M6 | 重复同一 seqNo（模拟连点） | 台账撞唯一索引 → 回既有行，不报错、不新增 |
| M7 | 完工入库扣减委外已收 | payload `subcontractReceivedQty` = 台账合计；handler 算出 `quantity = producedQty − 已收` |
| M8 | 整单委外（已收 = 产出） | handler 跳过入库并返回「已由委外收货入库」，不调 `inbound` |
| M9 | 无委外工序的工单 | `subcontractReceivedQty = 0`，入库数量与老逻辑一致（回归不破） |

**反向验证（必须实红后恢复）**

- A 去掉 D1 的末工序校验 → M2 红。
- B 去掉 D2 的减法（直接用 `producedQty`）→ M8 红（重复入库）。
- C 把 `processingAmount` 改成 `quantity × 0`（不取单价）→ T1 红。
- D 去掉 T3 的待收量校验 → T3 红。

## 6. 三点决策（已由用户确认，2026-12-29）

1. **【已确认】D1 只做末工序委外收货**：中间工序委外（首道热处理这种）本期只允许在 ERP 手工收货，M121 再做。你接受这个切口吗？（备选：本期全工序都放开，代价是 ERP 库存与 MES 现场账立刻出现半成品双账）
2. **【已确认】D2 完工入库扣减委外已收**：整单委外时 `WO_COMPLETED` 不再推入库（只留痕），意味着「成品入库单号」将来自委外收货单 `SCRxxxx`，MES 工单上看到的入库单号会是 `SCR` 而不是 `IN`。可以接受吗？
3. **【已确认】D5 收货同步调用、不写 outbox**：与分发（outbox）不对称，换来的是「失败立刻可见、不产死信」。确认采用同步？

## 7. 真机验收清单

1. 重打 ERP / MES jar（ERP 有新接口、MES 有 V62），按 ERP → MES 顺序重启，核对 Flyway 最新为 ERP `V98`（本期 ERP 若无迁移则不变）、MES `V62`。
2. MES 工单 `WO202612290001`（seq 10 为末工序且已外协、已发料 10 件、待发 0）→ 委外区「收货」4 件：
   - ERP `pur_subcontract_receipt` 出 `SCR` 单，`component_cost_amount` = 已发料钱、`processing_amount = 4 × 15.8 = 63.2`；
   - `inv_transaction` 出现 `SUBCON_IN` 一条（无 `MES_IN` 叠加）；
   - 凭证 `借 1405 / 贷 1408 / 贷 2202`；`fin_payable` 一条加工费 63.2；
   - 库存 `WH-MES-RAW` 该成品 +4。
3. 再收 6 件：末次收货吸尾差（料钱全摊），`received_qty = 10`、`pendingQty = 0`；再收 1 件 → MES 同步拦「还可收 0」。
4. 报工末工序合格 10 → 工单完工 → 查 outbox 摘要为「产出已由委外收货入库，跳过重复入库」，ERP 库存**不再增加**。
5. 浏览器回归 `node e2e/m120-subcontract-receipt.mjs`（回仓库根跑）：委外区出现「收货」按钮与收货台账（数量/料钱/加工费/SCR 单号），收 4 件后列表与待收量同步。

## 8. 不在本期（M121）

- 中间工序委外收货与半成品库存对冲。
- 委外退货 `/returns`（把已发未用组件退回我方）与「已收未用组件回冲」。
- 「待收量」的批量看板（按供应商汇总未收）——等 M121 一起做，避免两个口径。

## 9. 风险与取舍

- **D2 会让「工单完工入库单号」在不同场景下是 `SCR` 或 `IN`**：报表/对账若按前缀判断入库来源会出错，必须按 `biz_type`（`PURCHASE_SUBCONTRACT_RECEIPT` vs 生产入库）判，不能看单号前缀。
- **D5 同步调用把 ERP 的可用性绑进了 MES 收货操作**：ERP 挂了就收不了货。可接受（收货是低频人工动作，失败立刻重试即可）；若将来要离线收货，再改成 outbox。
- **委外单成品行只有一行**（MES 下发只建一行），若将来一张委外单要收多个物料，`itemLineNo` 必须真的用起来，不能只靠 `materialId`。

## 10. 真机验收结论（2026-12-29）

按 §7 全跑，过程中**发现并修掉 2 个只有真机才暴露的问题**：

1. **跨系统 `materialId` 不同源**：MES 收货原先把 `workOrder.productMaterialId`（MES 的物料 id）当成品行传给 ERP，而 ERP 委外单的 `item.material_id` 存的是 **ERP 自己的物料 id**（两张表各有一套编号）。改为**收货前先按 `externalNo` 回读 ERP 委外单、取它的成品行 `materialId`**，拿不到就直接报错，不用 MES id 兜底——兜底过去会得到 ERP「该委外单没有这个成品行」，把真因藏起来。
2. **早退判断排在配置校验之后**：`WorkOrderCompletedHandler` 原来先校验 `default-warehouse-id` 再算「产出 − 委外已收」，真机上整单委外的工单本该跳过入库，却被「未配置入库仓库」拦成 **DEAD**。仓库配置只在真要入库时才需要，于是把 `quantity <= 0` 的早退提到所有前置校验之前，并补用例 `M10 fullyReceivedSkipsEvenWithoutWarehouse`（先关掉仓库配置再断言仍跳过）。**凡是「本该什么都不做」的分支，都要排在所有前置校验之前。**

实测数据（工单 `WO202612290001`，委外单 `SC202612-010`，组件 10 件全发）：

| 收货 | 数量 | 料钱 | 加工费 | 入库成本 | ERP 收货单 | 凭证 |
|---|---|---|---|---|---|---|
| 第 1 次 | 4 | 22.4324 | 63.20 | 85.6324 | `SCR202612-008` | `PZ20261229-005` 借1405 / 贷1408 22.4324 / 贷2202 63.20 |
| 第 2 次（末次） | 6 | 33.6486 | 94.80 | 128.4486 | `SCR202612-009` | `PZ20261229-006` 同上三行 |

- 料钱合计 **56.0810** = 已发组件成本全额摊完（末次吸尾差），加工费合计 **158.00** = 10 × 15.8；
- 再收 1 件被 MES 同步拦：`收货数量超过待收量（成品物料 2137493902930849793 还可收 0）`；
- ERP 成品 `M-MKL-E2E-1 @ WH-MES-RAW` = 10，**没有第二条 `MES_IN`**；
- 报工 10 件 → 完工 → outbox `WO_COMPLETED` 摘要 `产出已全部由委外收货入库（已收 10.0000），跳过重复入库`，`send_status=SENT`，ERP 库存仍 10；
- 浏览器回归 `node e2e/m120-subcontract-receipt.mjs` **25 例全通过**（含「已收/待收 10/0」「待收时收货按钮出现、收满后收起」「弹窗默认填满待收」「台账金额与 ERP 收货单号」）。

## 11. 留给 M121 的真机数据事实

- 回归夹具额外造了两张委外工单 `WO202612290003` / `WO202612290004`（各 5 件，`SC202612-012` / `-013`），各已收 5 件、加工费应付各 79.00 元，ERP 成品库存因此累计 **20 件**；
- `inv_transaction.SUBCON_IN` 的 `source_biz_no` 为空、`biz_no` 才是收货单号（M118 起的既有行为，按 `biz_no` 可追溯；若要按来源单查，M121 一并补齐）。
