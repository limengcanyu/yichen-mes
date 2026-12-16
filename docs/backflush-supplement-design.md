# M8-D 倒冲差异补领（Backflush Supplement）设计

> 对标 SAP 的「后置冲销 / 差异补料」与 Oracle WIP「backflush 差异调整」：倒冲当场库存不足只扣到能扣的量，差额不丢账，后续库存到位时按同一工单补扣，累计不超过 BOM 总需求。

## 1. 为什么现在做

M8-C 倒冲已上线，缺料时落 `wo_backflush = PARTIAL` + `BACKFLUSH_SHORTAGE` 异常（真机案例：需 84 实扣 79 差 5）。但 `run(reportId)` 对非 `FAILED` 记录直接返回，人工点「补倒冲」也走同一条路——**PARTIAL 的 5 个缺口在 MES 里再也补不回来**，只能靠线下手工开普通领料单，且不落倒冲留痕。工单的「实际耗用 vs BOM 标准」从此对不平。

## 2. 口径

| 概念 | 定义 |
|------|------|
| 倒冲总需求 | `BomQty.demand(qtyPer, lossRate, 工单计划量, baseQty)`，与领料建议/齐套校验/倒冲同公式 |
| 已倒冲量 | 本工单「`issueType=BACKFLUSH` 且 `ISSUED`」的领料行按物料汇总（含红冲后重新可用的量） |
| 缺口 gap | `倒冲总需求 - 已倒冲量`，≤0 表示无缺口 |
| 本次补领量 | `min(gap, FEFO 实际可分配量)`，库存不足时只补到能补的，记录仍 PARTIAL |

补领只补「整单累计缺口」，不按单次报工的量重算——否则多张报工单各自算一遍会把累计校验绕开。

## 3. 数据（V20）

`wo_backflush` 加两列，不新建表：

```sql
ALTER TABLE wo_backflush ADD COLUMN IF NOT EXISTS supplemented_qty DECIMAL(18,4) DEFAULT 0;
ALTER TABLE wo_backflush ADD COLUMN IF NOT EXISTS last_supplement_time TIMESTAMP;
```

- `supplemented_qty`：该倒冲流水累计补领量（审计口径，便于回答"这 84 是怎么凑齐的"）。
- `issue_id` 语义放宽为**最近一张倒冲领料单**（首次 MB，补领后又生成新 MB 时指向新单），前端列名同步改「领料单」。

## 4. 流程

```
POST /api/v1/execution/backflush/{id}/supplement
  1. 记录存在且 status ∈ {PARTIAL, FAILED}    否则 30036 BACKFLUSH_NO_GAP
  2. 取报工 → 工序任务 → 工单 → BOM（须 ACTIVE）
  3. 逐倒冲行算 gap；全部 ≤0 → 状态置 DONE（历史缺料后已被别的单据补上），返回
  4. 逐行 FEFO 分配 min(gap, 可用)；有任一行分配为 0 且全单无行可分配 → 30032（不落任何单据）
  5. 复用 issueBackflush 建 MB 单（issueType=BACKFLUSH，remark 指向 BF 单号）→ 立即发料
  6. 累加 supplemented_qty、failed→ 状态：gap 补齐 DONE / 仍缺 PARTIAL / 完全补不到 FAILED
  7. 仍缺时更新 message；本次一料未补到才新开异常事件，避免每次点都刷事件
```

单号沿用 `MB` 前缀（仍是倒冲领料单，不引入新单据类型），单头 `remark = 倒冲差异补领：<BF单号>`。

## 5. 错误码

| 码 | 常量 | 场景 |
|----|------|------|
| 30036 | `BACKFLUSH_NO_GAP` | 记录已 DONE，或重算后缺口为 0 |

库存不足不再单独造码：复用了 30032 `MATERIAL_SHORTAGE`，文案带"补领"。

## 6. 接口与前端

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/execution/backflush/{id}/supplement` | 对一条 PARTIAL/FAILED 倒冲流水补领 |

前端（工单页 → 工序抽屉 → 倒冲记录表）：
- `PARTIAL` 行出现「补领」按钮（`FAILED` 仍是「补倒冲」）；
- 补领成功后刷新记录表，状态标签由「部分扣料」变「已扣料」；
- 记录表新增「补领量」列（`supplementedQty`）。

## 7. 测试计划（`BackflushSupplementTest`）

1. 库存补足后补领：PARTIAL 记录 → 补领 5 → 新 MB 单 ISSUED、批次扣减、`supplementedQty=5`、状态 DONE、第二张 Outbox SENT。
2. 库存仍不足：只有 2 → 补领 2，状态仍 PARTIAL、`message` 含「仍缺 3」、`supplementedQty=2`。
3. 已 DONE 记录补领：30036，且不产生新领料单。
4. 完全无库存：30032，记录状态与 `supplementedQty` 不变，无新单。
5. 累计封顶：补领到 DONE 后再补 → 30036，已倒冲量不超过 BOM 总需求（84）。

## 8. 验收标准

- `mvn test` 全绿（102 + 5 = 107）；
- 真机：`BF...0002`（需 84 实扣 79）补足批次后补领 5 → 新 MB 单、记录 DONE、ERP `inv_stock` 同步减少、`MATERIAL_ISSUED` SENT；
- 浏览器：工单抽屉 PARTIAL 行「补领」→ 状态变「已扣料」、补领量列显示 5、0 pageerror。

## 9. 不做

- 不做倒冲"多扣"的负差异回冲（实际耗用 < 标准时的成本下降）：那要动 ERP 成本口径，归到「退料/盘盈亏成本差异」一起做。
- 不引入独立差异单据类型（`BD` 单）：补领本质仍是一次倒冲领料，`MB` 单 + `BF` 流水足够追溯。
- 不做审批流：倒冲与补领都是实物已动的既成事实。
