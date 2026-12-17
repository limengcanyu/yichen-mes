# M20 生产报废单（料废报废）设计

> 对标 SAP 生产订单报废（movement type 551 报废出库 / 552 冲销）、Oracle WIP component scrap、用友「材料报废单」、Odoo MRP `Scrap`。只对齐中小企业核心动作：**领出来的料坏了，记账为消耗，不回可用库存**。

## 1. 问题

现在 MES 里料「用不完」和料「用坏了」走的是同一个动作——退料（`POST /execution/issues/{id}/returns`）。M19 给它加了原因，`MATERIAL_DEFECT`（料废）看上去已经能表达「料坏了」，但实操里两者后果完全不同：

| 场景 | 料在哪里 | 正确做法 |
|------|----------|----------|
| 少用/多领，料还是好的 | 回到可用库存 | 退料：回补批次，推 ERP 入库，冲减净耗 |
| 料坏了、不能再投 | 消失（报废） | 报废：批次不回补，不推 ERP，净投不变 |

把坏料按退料处理，等于把不能用的料算成可用库存：MES 批次余量虚增、ERP 原料仓入库一笔坏料，账实都不对。**M20 补的就是「报废」这个缺失的结局**。

## 2. 口径（锁死）

| 动作 | 批次台账 `remaining_qty` | 谱系边 | ERP 库存 | `wo_material_issue_line` | 净投料（`已发 − 已退`） |
|------|--------------------------|--------|----------|--------------------------|------------------------|
| 发料 | −qty | `CONSUME` | 原料仓 −qty（`MES_OUT`） | `issue_qty` | +qty |
| 退料（M19） | +qty | `RETURN` | 原料仓 +qty（`MES_IN`，按原价） | `returned_qty` +qty | −qty |
| 报废（M20） | **不变** | `SCRAP` | **不动**（原因见 §3.2） | `scrapped_qty` +qty | **不变** |
| 报废冲销（对标 552） | **不变** | `SCRAP_REVERSE` | 不动 | `scrapped_qty` −qty | 不变 |

**为什么报废不能动批次余量**：批次台账的 `remaining_qty` 是「这个批次还有多少可用」，料在发料那一刻就已经从这里扣走了，实体在车间。报废是「车间这批料没了」，对可用量没有影响——再扣一次就是把同一批料扣两遍。更硬的理由：发料把批次扣到 0 时状态已经变 `CONSUMED`，报废若走 `consume()` 会直接抛「批次已消耗，不可再投入生产」——料废了却报不出废，功能不可用。所以报废只写谱系边（追溯「哪个批次的多少量报废在哪个工单」），不动数量、不动状态。

三条不变量：

1. **可退量与可报废量共用一个池**：`可处理量 = issue_qty − returned_qty − scrapped_qty`。退料与报废互相看得见，否则先报废 2 再退 9（实发 10）就超退了。已有退料校验必须同步减去 `scrapped_qty`。
2. **报废不减净投料**：报废的料确实被消耗了，只是没产出合格品。若把它从净投里扣掉，用料差异会从「少耗」方向走反（实际是额外的量耗在这一批上），等于把损失美化成节约。
3. **行状态不改**：`ISSUED / PARTIAL_RETURNED / RETURNED` 表达的是「发料—退回」的关系，报废是消耗的另一种结局，只累加数量。列表用「已退 / 已报废 / 可退」三列呈现，不新增 `PARTIAL_SCRAPPED` 这类会与退回状态交叉的状态。

## 3. 边界

### 3.1 做

- 报废单 `wo_material_scrap` + 行（单号 `SC + yyyyMMdd + 4 位`），一次过账（无草稿），状态 `SCRAPPED → REVERSED`。
- 写 `SCRAP` 谱系边（不动批次余量/状态），追溯里能查到「这批料报废在哪个工单」。
- 报废原因字典（4 码，见 §4.2），强制落在行上。
- 报废冲销（录错时反向：写 `SCRAP_REVERSE` 边 + 减 `scrapped_qty` + `status=REVERSED`），对标 SAP 552。
- 用料差异视图补 `scrappedQty`（行级）与 `scrappedByReason`（整单 + 行级）。
- 前端：领料详情「报废记录」区 + 「报废」弹窗 + 明细/冲销；工单差异区加「已报废」与「报废按原因」。

### 3.2 不做（明确理由）

- **不推 ERP 库存出库**：ERP 没有线边仓/在制仓，料在发料时已经从原料仓扣过一次（`MES_OUT`）。报废再推一次出库就是双扣；推入库则是把坏料当可用库存。真正缺的是 ERP 的生产成本归集与差异分摊，等成本模块一起做（记入待办），不在库存层硬凑。
- **不生成凭证**：连生产领料出库目前都只走库存流水、不记账（收入/成本只在销售出库与采购入库记）。单给报废配一笔「废品损失」凭证会造成科目口径分裂。
- **不做工序报废（成品报废）**：报工里的 `scrapQty` 已经是工序报废数量，报废件从未入库、不需要库存过账。
- **不做报废入库/回用**：回用等于把报废当退料，语义打架。
- **不做审批流、不做报废金额**：金额要成本单价，属成本模块；`qty` 即可支撑后续损失报表。
- **不做独立「报废单」列表页**：先挂在领料详情里（进去就能看到这单报废了什么），独立页与损失分析一起做。

## 4. 数据（V27）

### 4.1 表

```sql
-- 头：wo_material_scrap(id, tenant_id, doc_no, version, work_order_id, work_order_doc_no,
--                      issue_id, issue_doc_no, scrap_time, scrapped_by, status, 审计列, remark)
-- 行：wo_material_scrap_line(id, tenant_id, doc_no, version, scrap_id, line_no, issue_line_id,
--                      material_id, material_code, batch_id, batch_no, qty, scrap_reason, 审计列, remark)
-- 领料行补列：wo_material_issue_line.scrapped_qty DECIMAL(18,4) DEFAULT 0
```

索引：`idx_wo_material_scrap_issue(issue_id) WHERE deleted = FALSE`、`idx_wo_material_scrap_line_scrap(scrap_id) WHERE deleted = FALSE`、`idx_wo_material_scrap_order(tenant_id, work_order_id)`（工单差异一次 `in` 取退料/报废时用）。

明细表同样带 `doc_no / status / version / 审计列 / remark`：继承 `BaseEntity` 的列一个都不能少（踩坑 15/56）。

### 4.2 原因码（`ScrapReasons`，4 码）

| 码 | 中文 | 语义 |
|----|------|------|
| `MATERIAL_DEFECT` | 来料不良 | 料本身有问题，无法投料 |
| `PROCESS_DEFECT` | 加工损坏 | 加工/搬运过程中损坏 |
| `TEST_CONSUME` | 试验消耗 | 调试、试制、破坏性检验 |
| `OTHER` | 其他 | 兜底，不传默认此值 |

**不复用 M19 的 `ReturnReasons`**：退料的「料废」是「料有问题，退回仓库/供应商」，报废的「来料不良」是「料废了，不能再用」。码表重叠但场景不同，共用会把两套语义绑死——以后退料加「超期退回」、报废加「设备故障」时必然打架。码表仍只在后端维护一份，前端拉 `GET /api/v1/execution/scrap-reasons`。

## 5. 写入

`POST /api/v1/execution/issues/{id}/scraps`，入参与退料同构（`remark` + `lines[{issueLineId, qty, reason, remark}]`）。

1. 领料单必须存在且 `ISSUED`（与退料一致，红冲后不能再报废）。
2. **先整体校验，任何一行不合法都不落任何副作用**：行属于该单、行已发放、`qty > 0`、`qty ≤ 可处理量`、原因合法（非法码文案点名物料与可选范围）。
3. 建头 + 逐行：**写 `SCRAP` 谱系边**（`inputBatchId` = 领料行批次，`qty`、`workOrderId`、`operationTaskId`，备注记 `报废 <SC 单号> <原因中文>`）→ 落行 → `scrapped_qty` 条件更新。领料行没有批次（手工领料不选批次）时跳过谱系边，只记单据与数量。
4. `scrapped_qty` 用条件更新兜并发（两张报废单同时提交时先到先得）：
   `UPDATE ... SET scrapped_qty = COALESCE(scrapped_qty,0) + #{qty} WHERE id = #{lineId} AND COALESCE(scrapped_qty,0) + #{qty} <= issue_qty - COALESCE(returned_qty,0)`；更新 0 行 → 抛 `30040` 让整单回滚。右式**只减已退**，不要再减 `scrapped_qty`（那是被更新的同一列，写成 `2×scrapped + qty ≤ …` 会把正常请求拒掉）。
5. **不写 Outbox**（不推 ERP，见 §3.2）。

报废冲销 `POST /api/v1/execution/scraps/{id}/reverse`：仅 `SCRAPPED` → 逐行写 `SCRAP_REVERSE` 边（同一批次、同一数量，备注「报废冲销 <SC 单号>」，追溯里正反对消看得见）→ `scrapped_qty` 减回（`UPDATE ... SET scrapped_qty = scrapped_qty - #{qty} WHERE id = ? AND scrapped_qty >= #{qty}`，0 行则说明已被别的动作改过，抛 `30040` 回滚）→ `status=REVERSED`。冲销不新建单据，原单留痕；批次余量与 ERP 均不动。

## 6. 读取

- `GET /api/v1/execution/issues/{id}/scraps`：该领料单的报废单列表（新到旧）。
- `GET /api/v1/execution/scraps/{id}`：`{header, lines}`，行上补 `scrapReasonLabel`（读取时映射，不落库）。
- `GET /api/v1/execution/scrap-reasons`：4 个选项。
- 领料详情 `MaterialIssueLine` 补展示字段：`scrappedQty`（库列）、`returnable` 语义改为 `issue_qty − returned − scrapped`（前端已有 `returnableOf`，改一处）。
- 用料差异 `MaterialVarianceView`：行加 `scrappedQty`；整单与行级加 `scrappedByReason`（顺序 来料不良→加工损坏→试验消耗→其他，0 不出现）。**`netQty` 不变**（`issued − returned`）。

## 7. 接口一览

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/v1/execution/issues/{id}/scraps` | 报废过账（按领料行） |
| GET | `/api/v1/execution/issues/{id}/scraps` | 该单报废记录 |
| GET | `/api/v1/execution/scraps/{id}` | 报废单明细 |
| POST | `/api/v1/execution/scraps/{id}/reverse` | 报废冲销 |
| GET | `/api/v1/execution/scrap-reasons` | 原因字典 |

权限沿用 `exe:material:issue`（报废是领料的后续动作，不新增权限码，避免与菜单权限矩阵一起膨胀）。

## 8. 前端

- **领料详情抽屉**：明细表加「已报废」列；`可退` 改口径；新增「报废记录」区块（单号 / 时间 / 原因摘要 / 明细 / 冲销），`ISSUED` 且有可处理量时显示「报废」按钮。
- **报废弹窗**：物料编码 / 批次号 / 已发 / 可处理 / 报废数量 / 报废原因（默认「其他」，四选项）/ 备注。可处理量为 0 的行禁填。
- **报废明细弹窗**：行号 / 物料 / 批次 / 数量 / 原因（中文）/ 备注。
- **冲销**：二次确认，提示「回补批次、数量退回可处理池，原单置已冲销」。
- **工单差异区**：表加「已报废」列；有报废时上方与「退料按原因」并排显示「报废按原因：来料不良 2」。

## 9. 测试计划（新增 `MaterialScrapTest`，6 例）

1. `scrapLeavesBatchAndStockUntouched`：报废 2 → 行 `qty/reason/label` 正确、`issue_line.scrapped_qty=2`、**批次余量与状态不变**、`tr_genealogy_edge` 落一条 `SCRAP` 边、**不写 Outbox**。
2. `scrapReasonDefaultsToOther` / 非法码：不传 → `OTHER`；`BAD_CODE` → `10001` 且不落任何单（`scrap`/`scrap_line`/`scrapped_qty` 都不变）。
3. `scrapExceedsAvailable`：可处理 = 已发 − 已退 − 已报废，超量 → `30040` 且整单回滚。
4. `scrapSharesPoolWithReturn`：先报废 3 再退 8（实发 10）→ 退料被 `30034` 拒绝；先退 3 再报废 8 → 报废被 `30040` 拒绝。
5. `scrapReverseRestores`：冲销 → `scrapped_qty` 归零、`status=REVERSED`、写 `SCRAP_REVERSE` 边、批次余量始终不变；再冲销 → 状态不合法（`30001`）。
6. `varianceShowsScrappedByReason`：报废 2（来料不良）+ 1（加工损坏）→ 行 `scrappedQty=3`、整单 `scrappedByReason` 两组有序、`netQty` 仍 = 已发 − 已退。

回归面：`MaterialReturnTest`(5)、`MaterialVarianceTest`(3)、`NetConsumptionTest`(6)、`ReturnReasonTest`(4)、`HttpE2ETest`(8)。

## 10. 风险与后续

- **报废与退料先做哪个是人的判断**，系统只能校验池子够不够；不做「倒冲单不能报废」的额外限制（倒冲单退料已有语义，报废同样成立）。
- **冲销没有次数限制**（冲销后不能再冲销，但不能阻止「报废→冲销→再报废」的循环），带来的只是多条留痕，账不会错。
- 后续接成本模块时，报废单是天然的「废品损失」数据源（按 `qty × 移动加权单价` 归集），届时再接 ERP 凭证，而不是现在硬造一个出库。
- 下一步候选：报废损失报表（按工单/物料/原因汇总数量与金额）、独立「生产报废」列表页、线边仓（SAP 里 551 的真正落点，需要 ERP 配合，先不做）。
