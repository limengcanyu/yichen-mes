# 倒冲负差异与工单用料差异（M8-E）

> 对齐 SAP 生产订单「组件差异（component scrap / usage variance）」与 Odoo MRP「Consumed vs Expected」：标准需求固定，实耗由领料/倒冲/退料共同决定，差额作为用料差异呈现，**不反过来改需求**。

## 1. 问题

倒冲按「产出 × BOM 单位用量（含损耗率）」在末工序报工后扣料。若现场实际耗用低于标准（损耗没那么大、批次良率更高、或操作员按实际用量取料），账面就会「多扣」——这批料实际没进产品。

现有能力只到「能把料退回去」：`POST /execution/issues/{id}/returns` 对任何 `ISSUED` 领料单按行退料，倒冲生成的 `MB` 单同样适用，Outbox 带 `sourceIssueDocNo = MB 单号`，ERP 按原发料价回冲（M7-D 成本口径）。缺的是三件事：

1. **口径没有锁死**：退料后「已倒冲量」到底减不减？减了会让后续报工把退掉的量再扣回来，等于把已确认的少耗抹平。
2. **差异不可见**：工单上看不到「应耗 / 已扣 / 已退 / 净耗 / 差异」，谁超耗谁少耗全靠人算。
3. **整单红冲与部分退料语义混着**：两者都会把料退回，但一个是「这笔倒冲作废」，一个是「确认这批料少耗」，行为不同却长得一样。

## 2. 口径（锁死）

| 动作 | 单据状态 | 已倒冲量（累计，补领缺口的分母） | 净耗用（成本口径） |
|------|----------|--------------------------------|--------------------|
| 倒冲发料 | `MB` 单 `ISSUED` | +issueQty | +issueQty |
| 部分退料（负差异） | 仍 `ISSUED`，行 `returned_qty` 累加 | −qty（M18 起按净额） | −qty |
| 整单红冲（倒冲作废） | `REVERSED` | −issueQty（整单不再计入） | −issueQty |
| 差异补领 | 新建 `MB` 单 `ISSUED` | +补领量 | +补领量 |

**为什么部分退料要减少「已倒冲量」（M18 修正，本文档首版结论为「不变」，已废弃）**：

- 首版担心「退料让缺口重开 → 补领把刚退的料补回去 → 少耗确认不下来」。这个担心忽略了更常见的场景：工单还没完，料退回仓库，剩余产量仍然要投料。
- 缺口不重开就等于系统认为料还在线上，不再提示补领 —— 线边实际没料、系统却显示齐备，属于**隐形缺料**，比「多提醒一次补领」糟得多。
- 因此 M18 起统一为净额口径：`BackflushGapCalculator` 算 `Σ(已领 − 已退)`，倒冲封顶、手工领料额度、完工缺口校验三处共用一份。退料确实会重开缺口，这是期望行为；补领是人的决定，不是系统的自动动作。
- 整单红冲是另一件事——「这次倒冲本身是错的（BOM 选错、报工报错）」，作废后本来就该允许重新倒冲。

两条路径互斥且已有保护：已有退料记录的领料单不能整单红冲（`30035`）。

**退料原因（M19）**：退料行带 `return_reason`（料废 / 工艺变更 / 超领退回 / 其他），用来区分「真实的料废损失」和「只是余料退回」。原因**不影响净额与差异计算**，只让差异视图能按原因拆开看谁在退料（整单 `returnedByReason` + 行级同名数组，顺序固定 料废→工艺变更→超领退回→其他，数量 0 的不出现）。设计见 `docs/material-return-reason-design.md`。

**生产报废（M20）**：料在线上坏了 → 报废单 `SC` 只做账（写 `SCRAP` 谱系边 + 累加行 `scrapped_qty`），**不动批次余量、不推 ERP、不改净耗**。差异视图因此多一个独立维度：整单 `scrappedByReason` + 行级 `scrappedQty` / `scrappedByReason`，计划外领料行也带 `scrappedQty`。为什么报废不减净耗：净耗 = 已发 − 已退 是「投了多少料」，报废是「投进去的料废了多少」，把报废扣进净耗会把损失美化成「少耗」，差异反而变小。退料与报废共用可处理池 `已发 − 已退 − 已报废`。设计见 `docs/material-scrap-design.md`。

## 3. 改动

### 3.1 用料差异视图（新接口）

`GET /api/v1/execution/orders/{id}/material-variance`

```json
{
  "orderId": "…", "orderDocNo": "WO202612160015", "planQty": 4,
  "bomCode": "BOM-MES-E2E", "bomVersion": "1.1",
  "lines": [
    { "materialId": "…", "materialCode": "MAT-001", "demandQty": 8.4,
      "issuedQty": 8, "returnedQty": 1, "netQty": 7, "variance": -1.4,
      "backflush": true, "verdict": "UNDER" }
  ],
  "extraLines": [
    { "materialId": "…", "materialCode": "MAT-009", "issuedQty": 2, "returnedQty": 0, "netQty": 2 }
  ]
}
```

- `lines`：按 **ACTIVE BOM 组件**逐行，需求走 `BomQty.demand`，与领料建议/齐套/倒冲同一公式。
- `extraLines`：工单领了但 BOM 里没有的物料（计划外领料），不计差异只列出来。
- `variance = netQty − demandQty`：`> 0` 超耗（`OVER`）、`< 0` 少耗/负差异（`UNDER`）、`0` 相符（`MATCH`）。
- **实现后发现的口径事实**：领料侧已有「累计发料 ≤ 需求」封顶（`30026 MATERIAL_ISSUE_OVER_REQUIRED`），所以 BOM 组件的差异正常**只会 ≤ 0**；`OVER` 只可能出现在「领料后需求被下调」（BOM 变更/计划量改小）的历史数据上，保留该分支只为把异常显式暴露出来，不做自动平账。
- 统计口径只取 `ISSUED` 的领料单（`REVERSED`/`CANCELED` 不计），行取 `issueQty` 与 `returnedQty`。
- 无 BOM 时 `bomCode/bomVersion` 为空，`lines` 为空，全部进 `extraLines`。

### 3.2 倒冲记录补三个量

`wo_backflush` 不新增列，`BackflushRecord` 加三个 `@TableField(exist = false)` 查询字段：`issuedQty / returnedQty / netQty`，由 `listByWorkOrder` 按 `issueId` 汇总领料行回填，页面直接展示「已扣 / 已退 / 净耗」。

### 3.3 前端

- 工单抽屉：倒冲记录表加「已扣 / 已退 / 净耗」三列；新增「用料差异」区块（表 + 差异标签，超耗红、少耗绿、相符灰），打开抽屉时与倒冲记录一起加载。
- 领料详情退料对话框：`倒冲` 来源的单加一句提示「退料减少净耗用并释放倒冲额度（M18 起），未清缺口会拦完工」。

### 3.4 ERP 侧

不改。退料入账已按 `sourceBizNo` 取原发料单价回冲（`docs/material-return-cost-design.md`）。

## 4. 测试

`MaterialVarianceTest`（MES，新增 3 例）：

1. **标准即实耗**：BOM 1.1（MAT-001 用量 2 + 5% 损耗）工单计划 10，倒冲扣 21 → `demand=21 / issued=21 / net=21 / variance=0 / verdict=MATCH`。
2. **部分退料 = 负差异且缺口按净额重开**（M18 改名 `partialReturnReopensGapByNetQty`）：同一工单退 2 → `net=19`、`variance=−2`、`UNDER`；倒冲记录 `issuedQty=21 / returnedQty=2 / netQty=19`；差异补领按净额算缺口，能补回 2 而不是抛 `30036`。
3. **BOM 外领料单列 + 超领被拦**：手工领一个 BOM 外物料 → 出现在 `extraLines`、不进 `lines`；再对 BOM 组件手工领超量 → 抛 `30026`，被拒的领料不落账、差异仍为 `MATCH`。

已有回归：`MaterialReturnTest` 5 例、`BackflushSupplementTest` 5 例必须仍全绿。M19 另加 `ReturnReasonTest` 4 例（原因落库 / 默认其他 / 非法码拒绝 / 差异按原因拆分）；M20 加 `MaterialScrapTest` 6 例（报废不动批次与库存 / 原因默认与非法码 / 超量 30040 / 与退料共用池 / 冲销与重复冲销 / 差异按报废原因拆分）。

## 5. 验收标准

- MES `mvn test` 全绿（M20 后 196）；前端 `npm run build` 通过。
- 真机：在已倒冲的工单上对 `MB` 单退 1 件 → 用料差异显示 `净耗 = 已扣 − 1`、差异为负；之后差异补领按净额正常补回；ERP 退料行 `cost_amount` 按原发料单价入账。
- 浏览器：工单抽屉出现「用料差异」表与差异标签、倒冲记录出现已退/净耗列，M19 起差异区上方出现「退料按原因」摘要、M20 起再出现「报废按原因」摘要与「已报废」列，0 个 `pageerror`。

## 6. 不做

- 不做自动「按实际耗用反算 BOM 用量」：标准用量是工程口径，反算会让主数据被生产数据污染。
- 不把差异做成凭证：用量差异要到成本核算（标准成本/差异分摊）才有意义，属 ERP 下一阶段。
- 不做跨工单差异汇总报表：先有单工单口径，报表等成本模块。
- 不给倒冲单做「整单红冲」按钮之外的批量作废：一次报工一次倒冲，语义已经够细。

## 7. M21-B 追加：金额字段（2026-12-17）

差异视图在原数量口径上新增金额，口径见 `docs/material-cost-design.md`：

- 整单：`costed`、`totalIssuedCost`、`totalReturnedCost`、`totalNetCost`、`totalVarianceCost`、`totalScrappedCost`。
- 行级：`issuedCostAmount`、`returnedCostAmount`、`netCostAmount`、`unitCost`、`varianceCostAmount`、`scrappedCostAmount`；计划外行（`extraLines`）随 `Extra` 一起带三个成本字段。
- **数量口径不变**：净耗仍是 已发 − 已退，报废不减净耗；金额只是把同一批数量乘上行单位成本，属于**估算**（真实过账金额以 ERP 流水为准）。
- **`costed=false` 时金额不可信**：`unitCost` 必须是 null 而不是 0，否则「单价 0 元」会被当成真值。
