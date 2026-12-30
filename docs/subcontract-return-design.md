# M121 委外退料：已发未用组件退回供应商（回到 ERP 委外退货单）

> 状态：设计待确认（三点待定见 §6）。
> 前置：M118 委外单与组件台账、M119 委外下发与发料、M120 委外收货与完工扣减（均已推送，CI 绿）。

## 1. 现状（动手前已核实的代码事实）

**ERP 侧退货能力是完整的**：
- `SubcontractService.returnComponents(id, SubcontractReturnRequest)` 已实现全套——
  ① 建退货单 `pur_subcontract_return`（单号前缀 `SCT`）+ 明细 `pur_subcontract_return_item`；
  ② **退回我方仓库**：`inventoryService.increase(materialId, sub.warehouseId, batchNo, qty, unitCost, "SUBCON_RET", ...)`，单位成本取「该组件所有发料行的加权单位成本」；
  ③ 凭证 `借 1405 库存商品 / 贷 1408 委外加工物资`（`postVoucher(..., SUBJECT_STOCK, SUBJECT_SUBCO, totalCost, ...)`）；
  ④ 回写 `pur_subcontract_component.returned_qty` 累加、`pur_subcontract_item.issued_qty` 回减。
- **可退量口径在 ERP 侧**：`returnable = issued_qty − returned_qty − consumed`，其中 `consumed = issued × received_qty ÷ quantity`（按已收货比例摊，`HALF_UP` 4 位，夹到 `issued` 以内）。**「已消耗」只有 ERP 知道**——它由收货进度决定，MES 库里没有任何收货中间量。
- **但它是「内部接口」**：`POST /api/v1/purchase/subcontracts/{id}/returns` 只接受 `componentId`（ERP 内部组件 id）与登录态身份，MES 既没有 `componentId`，也没有 ERP 的 token。

**MES 侧的退料能力是有的，但走错了 ERP 通路**：
- `MaterialReturnServiceImpl.post(issueId, req)` 已支持按领料行部分退料（M19 原因字典、M63 序列号逐件、可退量 `已发 − 已退 − 已报废`、批次回补 `consumePort.restoreForIssue`）。
- 它**完全不看 `MaterialIssue.issueScene`**，一律 `writeOutbox(header, lines, "MATERIAL_RETURNED")`；`MaterialReturnHandler` 无条件调 ERP `/open/v1/inventory/inbound`（普通反向入库）。
- `MaterialIssueServiceImpl.reverse`（整单红冲）同样不看 scene，同样推 `MATERIAL_RETURNED`。

**结论（本期要解的真缺陷）**：M119 之后，委外发料已经从「普通出库」改走「ERP 委外发料（`SUBCON_OUT` + 1408）」，但**退料/红冲还留在普通反向入库上**。于是委外发出去的组件一旦退货：
- ERP 记成普通采购入库，**`1408 委外加工物资` 永远挂着这批料**（发的借方没有对应的贷方）；
- `pur_subcontract_component.issued_qty` 不减、`returned_qty` 不增，组件台账显示「已发 10」，实际供应商只留了 8；
- 收货时料钱按 `issued_component_amount` 摊，会把**已退回的料也算进成品成本**（多发一笔料钱）。

真机现状可直接验证：`SC202612-010` 组件 10 件全发、已全收；`SC202612-012/-013`（回归夹具）各发 0 件、组件待发 5。要验本期，造一张「发了 6、收 4、退 2」的单即可让三条缺陷同时可见。

## 2. 关键冲突

1. **谁是「退料」的真值**：MES 有领料单退料记录（车间口径：料废/工艺变更/超领），ERP 有委外退货单（财务口径：1408 回冲）。**同一批料两边都要有记录，但金额与消耗只有 ERP 算得准**。
2. **可退量两边算法不同**：MES `已发 − 已退 − 已报废`（车间池）；ERP `已发 − 已退 − 按收货比例消耗`（财务池）。收货后两者会分叉——MES 认为能退，ERP 会拒。
3. **退料是同步还是异步**：发料走 outbox（M119），收货是同步（M120）。退料是发料的反向，但它的失败要立刻让车间知道（料退不回去，现场物料就挂账）。

## 3. 决策

### D1 复用 MES 领料单退料入口，不新建「委外退料单」

退料仍走 `POST /api/v1/execution/issues/{issueId}/returns`（`MaterialReturn` 表），**不新增单据类型**。理由：
- 业务人员看到的是「这张领料单发了多少、退了多少」，新单据会让同一件事分散在两处；
- `MaterialReturn` 已有原因字典、序列号逐件、批次回补、可退量校验，复用它等于零新增风险；
- 委外与非委外的差别只在「退到哪」——由 `issue.issueScene` 决定，而不是由单据类型决定。

### D2 复用 `MATERIAL_RETURNED` topic，payload 加 `scene` / `subcontractNo`，Handler 分流

与 M119 发料**完全对称**（发料也是 `MATERIAL_ISSUED` + payload `scene` 分流）：

| scene | Handler 行为 |
|---|---|
| `NORMAL` | 现状不变：调 ERP `/open/v1/inventory/inbound`（普通反向入库） |
| `SUBCONTRACT` | 新：调 ERP `/open/v1/purchase/subcontracts/{bizNo}/returns`（委外退货） |

不新增 topic 的理由：新增 topic 要同步改 `OutboxDispatcher` 的白名单、死信运维台、对账看板（`ErpReconcileService`）、巡检脚本五处，而收益只是「名字更贴切」。

**`bizNo` 从哪来**：payload 带 `subcontractNo`（ERP 委外单号 `SCxxxx`），由退料时按领料单的 `subcontractNo` 带出（M119 已在 `wo_material_issue` 落 `subcontract_no`）。

### D3 委外退料是「退回供应商」，MES 本地批次照旧回补

- ERP：`SUBCON_RET` 单 + `借 1405 / 贷 1408`，组件 `returned_qty` 累加、`issued_qty` 回减（ERP 已实现，本期只加开放接口）；
- MES：`consumePort.restoreForIssue` 照旧回补本地批次可用量（MES 批次账是「可用量」，与 ERP 的实物+财务是两套账，M120 收货也是这么分工的）。

### D4 可退量三层校验，MES 不自己算「已消耗」

1. **MES 本地**（已有）：`已发 − 已退 − 已报废`，超了直接 `30027` 拦；
2. **ERP 前置**（新，可选）：退料前读 ERP 组件行拿 `returnableQty`，超了给「ERP 可退 N」的可读提示；
3. **ERP 兜底**：`returnComponents` 自己的 `可退数量` 校验，报错原话带出（`40001` → MES 侧 `ERP 业务错误：…`）。

**MES 绝不算 `consumed`**：它等于「已收货比例 × 已发量」，只有 ERP 有收货进度。M120 的 `resolveFinishedItem` 已经演示了这个模式——跨系统取数一律回读对方。

### D5 整单红冲与按行退料共用同一条通路

委外领料单的 `/reverse`（整单红冲）在 `issue.issueScene = SUBCONTRACT` 时也必须走 ERP 委外退货：每行数量 = `issue_qty − returned_qty`（已退过的不重复退）。否则 1408 同样平不了。红冲后本地批次回补、`issue_line.status = REVERSED` 与现状一致。

### D6 MES 台账镜像「已退量」，真值仍在 ERP

`wo_subcontract_dispatch` 加 `returned_qty`（V63），委外退料成功后累加；页面委外区加「已退」列（与「已收/待收」并列）。**这个数只是镜像**：页面上的「可退」优先显示 ERP 回读的 `returnableQty`，读不到才退回本地 `已发 − 已退`（避免 ERP 不可用时页面一片空）。

## 4. 契约

### 4.1 ERP 新增：委外退货写接口

```
POST /api/v1/open/v1/purchase/subcontracts/{bizNo}/returns      scope  purchase:write
{
  "idempotencyKey": "mes-return-20261230-1",
  "returnDate": "2026-12-30",
  "lines": [
    {"materialId": 2128703411653185538, "quantity": 2, "batchNo": "B-...", "serialNos": null}
  ]
}
→ 200
{
  "bizNo": "SC202612-014",
  "externalNo": "SCD2026120003",
  "returnNo": "SCT202612-002",
  "postedLines": 1,
  "totalCostAmount": 11.2162,
  "components": [
    {"materialId": 2128703411653185538, "materialCode": "MAT-002",
     "issuedQty": 4, "returnedQty": 2, "returnableQty": 0}
  ],
  "idempotent": false
}
```

- **定位键用 `bizNo`**（与 issues / receipts 一致，与查询用 `externalNo` 相反）；
- **组件按 `materialId` 定位**：`returnComponents` 内部收 `componentId`，开放层要新增 `resolveComponent(sub, materialId)` 换算——**不把 ERP 的 `componentId` 泄漏给 MES**（M120 的教训：跨系统 id 不同源）；
- 幂等骨架照 M119/M120（`sys_open_idempotency`：先插 PROCESSING、成功回写 SUCCESS + responseJson、同键不同体 `40001`、处理中 `40002`），`MAX_RETURN_LINES = 200`；
- 要求单据 `APPROVED`（`SUBMITTED` 退货 → `30002`）。

### 4.2 ERP 查询扩展

`SubcontractStatusView.Component` 加两列：

| 字段 | 口径 |
|---|---|
| `returnedQty` | `pur_subcontract_component.returned_qty` |
| `returnableQty` | `issued − returned − consumed`（与 `returnComponents` 同一算法，抽成一个方法共用） |

`consumedQty` 现在是 `private`，本期提取成 `returnableOf(comp, item)` 供两处共用——**同一口径只写一次**，避免「校验用一套、展示用另一套」。

### 4.3 MES 侧

- 退料 payload 扩展（`MaterialReturnedPayload`）：`scene`、`subcontractNo`（`null` 表示普通）；
- `ErpOpenApiClient` 加 `subcontractReturn(bizNo, req)` + `SUBCONTRACT_RETURNS_SUFFIX`；
- `MaterialReturnHandler` 按 `scene` 分流；委外分支幂等键 `SC-RET:{issueDocNo}:{lineNo}`（与普通入库的 `MR:...:RET` 区分，避免两条通路撞同一把键）；
- `SubcontractReceiptService` 旁边新增 `SubcontractReturnService`（或并入现有 `SubcontractDispatchService`）：`recordReturned(dispatchId, qty)` 累加台账 `returned_qty`；
- `SubcontractDispatchView` 加 `returnedQty` / `returnableQty`（后者取 ERP 回读）。

## 5. 链路时序（委外退料）

```
MES 退料弹窗（领料单 issueScene=SUBCONTRACT）
  → POST /execution/issues/{id}/returns
     校验本地可退（已发−已退−已报废）、序列号逐件、批次回补
     落 material_return / _line，issue_line.returned_qty 累加
     写 outbox MATERIAL_RETURNED（payload.scene=SUBCONTRACT, subcontractNo=SC…）
  → OutboxDispatcher → MaterialReturnHandler（异步，失败进死信台账）
     读 ERP 委外单（externalNos）拿组件 returnableQty（前置）
     调 ERP /open/v1/purchase/subcontracts/{bizNo}/returns（幂等键 SC-RET:…）
     ERP：SCT 单 + SUBCON_RET 入库 + 借1405/贷1408 + 组件 issued 回减/returned 累加
     回执写台账 wo_subcontract_dispatch.returned_qty 镜像；last_error 存回执摘要
```

## 6. 三点待确认

1. **D2 退料走 outbox 异步（不是同步）**：与发料对称、失败进死信可重推，代价是「车间点完退料后，ERP 侧可能晚几秒才落单」。接受吗？（备选：学 M120 收货改成同步，失败立刻弹错，但会与发料/退料的 outbox 体系不一致）
2. **收货后只能退「未消耗」部分**：ERP 的 `consumed` 按已收货比例摊（发了 10、收了 4 → 消耗 4，只能退 6）。这个口径会在「只收了一部分、整批要退回」时拦住后 6 件之外的量，属于财务口径正确、车间口径意外。接受吗？（备选：本期只允许「未收货前退料」，收货后一律拒，规则更简单但更死）
3. **退料原因枚举沿用车间口径**（料废 / 工艺变更 / 超领退回 / 其他），委外场景默认 `OVER_ISSUE 超领退回`。不新增「退回供应商」这类原因（它说的是去向、不是原因）。接受吗？

## 7. 迁移

**MES V63**：`ALTER TABLE wo_subcontract_dispatch ADD COLUMN returned_qty DECIMAL(18,4) NOT NULL DEFAULT 0`（只有一列，无新表）。
**ERP 无迁移**：`pur_subcontract_return` / `_item` / `component.returned_qty` / `item.issued_qty` 全部 M118 已建。

## 8. 测试清单

### ERP `OpenApiSubcontractReturnTest`（新，10 例）

- T1 退 2 件成功：`SCT` 单 1 张、`SUBCON_RET` 流水 1 条、库存 +2、凭证 `借1405/贷1408` 金额 = 加权单位成本 × 2、组件 `issued 4 / returned 2`、回执 `returnableQty=0`；
- T2 超可退（退 5）→ `10001 退料数量超过可退数量（… 可退 4）`，不留单；
- T3 **收货后 consumed 抵扣**：可退量 = `已发 − 已退 − consumed`，其中
  `consumed = 已发 × 已收数量 ÷ 订单成品数量`（**按订单成品摊，不是「收几件就消耗几件」**）。
  例：订单成品 10、发 6、收 4 → consumed `6×4÷10 = 2.4`，可退 **3.6**（退 4 被拒、退 3 通过）；
  订单成品 6、发 6、收 4 → consumed `6×4÷6 = 4`，可退 **0**（真机 `WO202612290001` 是成品 10 那种，实测可退 3.6）；
- T4 单不存在 → `10004`；T5 `SUBMITTED` 退货 → `30002`；
- T6 幂等重放（同键同体回同一 `returnNo`、`idempotent=true`）；T7 同键不同体 → `40001`；
- T8 `materialId` 不在本单 → `10001`；T9 数量 ≤ 0 / 空明细 → `10001`；
- T10 查询视图 `Component` 有 `returnedQty/returnableQty` 且与退货后一致。

### MES `SubcontractReturnTest`（新，10 例，已落地）

- M1 委外领料单退 2：落 `material_return`、`issue_line.returned_qty=2`、outbox payload 带
  `scene=SUBCONTRACT` / `subcontractNo` / `materialCode` / `sourceIssueDocNo` / `issueLineId`；
- M2 退超已发量（已发 10 退 11）→ `30027 可退 10`，退料单与事件都不落；
- M3 Handler 分流：`scene=SUBCONTRACT` 调 `/returns` 不调 `/inbound`，幂等键 **`SCS-RET:{退料单号}`**
  （整单一次，不是逐行——逐行会产生多张 SCT，财务对不上「一次退料」）；
- M4 跨系统 id 不同源：领料行存 MES `materialId`，按 `materialCode` 换成 ERP 组件 id 再提交；
- M5 退超 ERP 可退量（已收货消耗的部分）→ MES 侧就拒、不提交 ERP（错误带「可退 3.6」）；
- M6 台账镜像 `wo_subcontract_dispatch.returned_qty` 累加，ERP 幂等命中不重复加；
- M7 退货成本回写**原领料行** `returned_cost_amount`，幂等命中不重复累加（与普通退料同规则）；
- M8 ERP 报错原话带出，镜像与成本都不动；
- M9 委外退料缺 `subcontractNo` → 报「缺少 ERP 委外单号」，不调 ERP；
- M10 普通退料回归守卫：`scene=NORMAL` 仍走 `/inventory/inbound`，幂等键 `MR:{单号}:{行号}:RET`。

### 反向验证（各一条，必须实红后恢复）

- A：`MaterialReturnHandler` 去掉 scene 分流（委外也走 inbound）→ M3 红（`lastReturnRequest` 为 null）；
- B：`SubcontractService.consumedQty` 改 `return ZERO` → T3 红（已做，`expected <0> but was <-1>`，已恢复）；
- C：`MaterialReturnServiceImpl.writeOutbox` 不写 `subcontractNo` → M1 红（M120 已证明「跨系统 id/号缺一个就静默错」）。

## 9. 真机验收清单（按 2026-12-30 实测结果改写）

1. 重打 ERP / MES jar，按 ERP → MES 顺序重启，核对 Flyway **ERP `V99`**（`pur_subcontract_item.returned_component_amount`）、**MES `V63`**。
2. 造一张「发 6」的委外单（`SC202612-015` / `SCD2026120005`，成品 `M-MKL-E2E-1` ×6，组件 `MAT-002` ×6，加工费 15.8）：
   - MES 下发 → 领料单委外发料 6 件 → ERP `SCL202612-015`、`SUBCON_OUT` −6、`1408` 借方 33.6486；
3. 未收货先退 2 件：ERP `SCT202612-002`、`SUBCON_RET` +2、凭证 `借1405/贷1408` 11.2162、库存 `MAT-002 @ WH-MES-RAW` 回补 2。
   **组件口径是 `issued 6 / returned 2`，`issued` 不回减**（与 M44/M51 的「累计量保留、另立冲减量」同源）——本节初稿写的「`issued 4 / returned 2`」是错的，已按实测更正；
4. 收 4 件（`SCR202612-013`）：料钱**按「已发 6 + 已退 2 = 8」当分摊基数**摊（`allocatedBase = issued + returned`，转出上限仍取 `issued − transferred`），料钱 **22.4324**、加工费 63.20、合计 85.6324、`1408` 归零。
   本节初稿写的「按 `issued 4` 摊」会把料钱算成 14.9549、`1408` 残留 7.4775（旧口径现场 `SC202612-014` 就是这样）；
5. 收货后再退 1 件 → **同步**被拦 `30034 物料 MAT-002 本次退 1，ERP 委外单还可退 0（已收货消耗的部分不能再退）`：
   本单成品 6，`consumed = 6×4÷6 = 4`、可退 `6−2−4 = 0`。**这条必须同步拦**，不能等 outbox 处理（本节初稿只做了异步校验，真机表现为「退料成功 + 死信 DEAD」）。
   要演示「部分可退」用成品 10 的单子：`consumed = 6×4÷10 = 2.4`、可退 **3.6**；
6. 浏览器回归 `node e2e/m121-subcontract-return.mjs`（回仓库根跑）**10 OK / 0 FAIL**：委外组件 tag 显示 `MAT-002 待发 0 · 可退 0`、委外表「已退（组件）」列为 `2`、退料弹窗填 1 提交后只出现 error（无 success）、退料台账条数不变、全程零接口错误。截图 `e2e/ui-shots/m121-01…04`（已 gitignore）。

## 9.1 真机暴露的四个缺陷（全部已修，测试锁死）

1. **委外下发报「成品物料不存在」**：MES 把工单的 MES `productMaterialId` 当 ERP 主键传（跨系统 id 不同源，M120 已踩过）。修法双侧：ERP `SubcontractWriteRequest.Item/Component` 加可选 `materialCode`，`resolveMaterialId(id, code, label)` 以 ID 为准、查不到按编码兜底；MES `SubcontractDispatchService.findMesMaterial` 用 `md_material.erp_material_id` 翻译成 ERP id 并带上编码。
2. **委外发料经页面必被拦「还可发 0」**（M119 遗留）：`SubcontractPendingPort` 原来只返回 `Map<Long, BigDecimal>`，页面按 BOM 带出的是 MES id。改成 record `SubcontractPending(byId, byCode)` 双索引，`MaterialIssueServiceImpl.assertSubcontractPending` 先 `byId` 再 `byCode` 兜底。
3. **退料后收货料钱只摊 2/3、`1408` 残留**：`reduceItemIssued` 把 `issued_component_amount` 减净，而收货摊法分母仍是订单数量。修法：ERP **V99** 加 `returned_component_amount`，`reduceItemIssued` 同一 update 里 issued 减 / returned 增，收货摊法改按 `issued + returned` 摊。
4. **超退只在异步 handler 拦 → 退料单已落库、outbox 变 DEAD、两侧库存不一致**：新增 `SubcontractReturnablePort`（execution 定义、openapi 实现，复用 `SubcontractPending` 双索引与 `externalNoOf` 翻译），`MaterialReturnServiceImpl.post` 在落库前按 ERP `returnableQty` 同步挡一次；handler 侧保留校验做并发兜底（M5b 锁这个窗口）。真机复验：同一个领料单再退 1 → `30034`，退料单数不变、`sys_outbox` 无新事件、`issue_line.returned_qty` 不动。

## 10. 不在本期

- **已收成品退回供应商返修**（`SCT` 只覆盖组件，成品退货要另建单 + 反冲成品库存与应付，M122）。
- **中间工序委外收货**（M122，M120 只做末工序）。
- **M119 遗留 17 件死信差额收敛**（`MR202612290002` 7 件 / `MR202612290003` 10 件）：本期不做红冲（红冲会写委外退货，把「MES 已发 ERP 未发」的差变成「退回一笔没发过的料」）。它需要专项对账脚本，M123 单独做。

## 11. 风险与取舍

- **财务口径 vs 车间口径分叉**（D4）：收货后「能退的量」由 ERP 决定，MES 页面必须显示 ERP 的 `returnableQty`，否则车间按本地池退料会反复撞 `40001`。
- **退料仍走异步**（D2）：ERP 不可用时退料单已落本地、事件进 DEAD，短信/看板上要能看见——M110 的死信台账已覆盖，但**页面不提示**，需在退料成功响应里带一句「ERP 落单异步，失败见死信台账」。
- **可退量必须同步校验**（真机缺陷 #4 的教训）：异步校验只能当并发兜底，凡是「本地已经改账、再让 ERP 决定能否做」的路径，都要在落库前问一次 ERP；否则失败时只能留 DEAD + 幽灵单据（真机 `RT202612300003`，已随修复清理）。
- **`returnableOf` 抽方法后是两处共用**：`returnComponents` 的报错文案与查询视图必须一致，测试 T10 就是锁这个。
