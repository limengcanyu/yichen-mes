# M125 完工入库「缺材料分项」收口（RECEIPT_UNSPLIT → 0）

> 目标：把 ERP 生产成本报表里 `RECEIPT_UNSPLIT`（真机 71 笔完工入库中 64 笔无材料分项、涉及 5,958.8474）从「长期挂着的 INFO」变成「可一键收敛到 0」。
> 日期：2026-12-30。上游：M86（完工按材料/工费拆行）、M91（重估回填分项 + 按数量分摊）、M124（委外发料行成本）。

## 1. 现状（动手前已核实的真机事实）

### 1.1 ERP 侧：分项几乎全空

```sql
select count(*), count(*) filter (where material_cost_amount is null and labor_cost_amount is null and overhead_cost_amount is null),
       sum(cost_amount)
from inv_transaction where trans_type='MES_IN' and deleted=false and trans_time >= '2026-12-01';
-- 71 | 64 | 6941.6194（未拆部分 5958.8474）
```

全库 `MES_IN` 只有 7 笔带分项，其中有 2 笔是 `WO202612240004`（`material=100` 各一行，M91 之前「整额重复写」的遗留形态）。

### 1.2 MES 侧：完工事件本身就带不出分项

18 条 `WO_COMPLETED` 事件里 **14 条 `materialCostAmount = null`、7 条 `costPending = true`**。载荷构造在 `WorkOrderServiceImpl#writeOutbox`：成本未归集时**故意不传金额**（`WorkOrderMaterialCostCalculator` 的「半截账比暂估更危险」），由 ERP 按默认价暂估。

### 1.3 关键矛盾：现在算得齐，但事件已经发过了

逐单核对（真机）：

| 工单 | payload `materialCostAmount` | 现在材料净额 | `countUncostedLines` | `finished_cost_amount` |
|---|---|---|---|---|
| WO202612180002 | null / pending | 3.2000 | 0 | 3.2000 |
| WO202612180003 | null / pending | 3.2000 | 0 | 60.0000 |
| WO202612180004 | null / pending | 3.2000 | 0 | null |
| WO202612290001 | null / pending | 56.0810 | 0 | null |

即：**完工那一刻成本还没回写 → 入库按暂估、无分项；事后成本补齐了，但没人再触发一次重估，分项永远空着。**

### 1.4 为什么「事后成本补齐」不会自动补

`FinishedCostRevaluator#tryAutoRevalue`（领料/退料成本回写后自动调）的门槛是：

```java
if (order.getFinishedCostAmount() != null) {
    return Result.skipped("工单 " + workOrderDocNo + " 成品成本已归集");
}
```

只要 `finished_cost_amount` 非空就跳过。而 ERP 的暂估入库会把 `newAmount` 回填成 `finished_cost_amount`，于是**这张工单从此再也不会自动重估**。

同一类的**手工**入口 `revalue(id)` 的判据却是「目标金额与已落定金额**一致**才拒绝」（M22-C-1 修过）。两处判据不一致，是本次的直接缺陷。

### 1.5 ERP 侧其实已经能「只补分项、不动账」

`InvCostAdjustService` 的两条返回路径都会调 `stampBreakdownOnReceipts(...)`，**包括金额一致（`SKIPPED`）那条**：

- 第 141–145 行：`目标金额与已入账金额一致（差额 < 0.01）` 分支里回填分项；
- 第 205–209 行：正常分摊分支回填分项。

含义：**只要 MES 把带分项的重估请求发过来，哪怕金额一分钱不变，ERP 也会把 材料/人工/费用 三列写到 `inv_transaction` 上。** 所以本次不需要改 ERP 的记账逻辑，只需要「让请求发出去」。

## 2. 关键冲突

1. **「金额已一致」≠「没有该做的事」**：MES 的 `finished_cost_amount` 是金额口径，分项完整性是另一个维度。用金额判据去决定「要不要发重估」，必然漏掉「金额对了但分项空」这批。
2. **自动重估不能无限重试**：`tryAutoRevalue` 每次领料/退料回写都会被调，若把它改成「金额一致也重估」，同一张工单会被反复推 `COST_ADJUST`（每次都是 SKIPPED + 回填分项，虽然幂等但把 `inv_cost_adjust` 表刷成噪音）。
3. **MES 自己不知道「ERP 入库缺不缺分项」**：这是 ERP 的流水状态，MES 只能猜。要么问 ERP，要么让 ERP 侧报表给出清单。

## 3. 决策

### D1 自动重估判据对齐手工入口：金额一致才跳

`tryAutoRevalue` 的 `finishedCostAmount != null → skip` 改为 `finishedCostAmount != null && compareTo(target) == 0 → skip`，与 `revalue(id)` 完全同构。这样「完工 pending、事后成本补齐」的工单会被自动补一次账（金额通常会变，因为暂估价≠实算价）。

### D2 新增「分项缺失」判据，由 ERP 提供只读清单

ERP 新增 `GET /open/v1/production/receipt-breakdowns?workOrderNos=`（`SCOPE_production:read`）：

```text
→ [{ workOrderNo, receiptCount, unsplitCount, unsplitAmount, receiptAmount }]
```

只读 `inv_transaction`（`trans_type='MES_IN'`、`biz_type='MES_WORK_ORDER'`），**不改任何账**。MES 拿它决定「哪些工单还需要一次重估」。

### D3 MES 批量收口端点：`POST /api/v1/execution/orders/revalue-cost-gaps`

```text
body: { docNos?: string[], dryRun?: boolean }
→ { scanned, revalued, skipped, failed, unsplitBefore, unsplitAfter, rows: [
     { docNo, action: REVALUE|SKIP|FAIL, reason, amount, unsplitBefore, unsplitAfter } ] }
```

逐单逻辑：

1. 工单必须 `COMPLETED`；
2. `WorkOrderMaterialCostCalculator.evaluate` 必须 `complete()`，否则 `SKIP`（原因：材料成本未归集，N 行未回填）；
3. 目标金额 = 材料 + 人工 + 费用（`amountsOf`，与手工重估同一口径）；
4. 走 `doRevalue(...)`：金额变了就是正常重估（`ADJUSTED`），金额没变就是 `SKIPPED + 回填分项`；
5. `dryRun` 只返回计划，不发请求、不写库。

**不做**：不做「只补分项、不改金额」的旁路——ERP 的 SKIPPED 分支已经就是这个语义，MES 再开一条会变成两个入口（AGENTS 坑 62）。

### D4 不加表、不加迁移

MES 与 ERP 都不需要新表。批量收口是一次性运维动作 + 报表确认，结果不落台账（要留痕就看 ERP 的 `inv_cost_adjust` 里 `status='SKIPPED'/'ADJUSTED'` 的行，本来就有）。

### D5 前端：工单页加「成本收口」入口

`WorkOrder.vue` 顶部加「成本收口」按钮：先 `dryRun=true` 弹清单（可收口 N 张 / 跳过 M 张 + 原因），确认后实跑，结果弹「已重估 X / 跳过 Y / 失败 Z；缺分项 5958.85 → 0」。

不新增路由与菜单（AGENTS 坑 49 的三处改动不必要）。

### D6 与 5001/5002 差额分开处理

真机当前 `wipDiff = -827.9377`（5001 差 −571.0885 + 5002 差 −256.8492），这是「凭证 vs 流水」的口径差，**与分项缺失是两件事**：补分项在金额一致时是 SKIPPED，不产生新凭证，不会改变 5001/5002。该差额另立一期（M126）处理。

## 4. 契约

### 4.1 ERP（新增 1 个只读端点，无迁移）

```text
GET /open/v1/production/receipt-breakdowns?workOrderNos=WO202612180002,WO202612290001
  scope: SCOPE_inventory:read      # 实施修订：原设计写 SCOPE_production:read
→ [{ workOrderNo, receiptCount, unsplitCount, unsplitAmount, receiptAmount }]
```

> **实施修订（为什么不是 `SCOPE_production:read`）**：真机 MES 使用的开放应用
> `ak_b9c280996f3d97e21df52e0c` 的 scopes 是 `base:read,sales:read,inventory:read,inventory:write,purchase:read,purchase:write`，
> 并没有 `production`。新开 scope 会让已发凭据当场 403、还要运维改数据；而这个端点的数据本来就来自
> `inv_transaction`（库存流水），归 `inventory:read` 更贴切。理由已写进 controller 注释。

### 4.2 MES（新增 1 个端点）

```text
POST /api/v1/execution/orders/revalue-cost-gaps
  body { docNos?: string[], dryRun?: boolean }
→ { scanned, revalued, skipped, failed, unsplitBefore, unsplitAfter, rows[] }
```

错误码复用不新增：`30002`（工单状态）、`10001`（参数）。

## 5. 链路时序（收口一次）

```text
用户点「成本收口」
  → MES 取所有 COMPLETED 工单（或指定 docNos）
  → 逐个 evaluate 材料成本：complete?
       ├─ 否 → SKIP（材料未归集，写原因）
       └─ 是 → 调 ERP adjustCost(材料+人工+费用, 分项)
                → ERP：金额一致 → SKIPPED + 回填 inv_transaction 三列
                       金额变了 → 分摊差额 + 回填三列
  → MES 再用 D2 读口复查 unsplitCount
  → 返回 unsplitBefore/After 给前端
```

## 6. 三点已确认（2026-12-30 用户拍板）

1. **ERP 是否接受新增只读端点 `receipt-breakdowns`** → **接受，做只读清单**（不做「MES 盲发大量 SKIPPED 请求」的方案）。
2. **批量入口放工单页还是成本缺口台账页** → **放工单页**（工单维度的动作；台账页是领料单维度）。
3. **历史 64 笔是否全量收口** → **全量扫，算不齐的如实 SKIP 并给原因**（不为「成本本来就是 0」的工单做特例）。

## 7. 迁移

| 仓 | 脚本 |
|---|---|
| ERP | 无 |
| MES | 无 |

## 8. 测试清单

### ERP `OpenApiReceiptBreakdownTest`（新，6 例）

1. 有分项的完工单 → `unsplitCount=0`、`receiptAmount` 等于 `Σ cost_amount`
2. 无分项的完工单 → `unsplitCount` = 行数、`unsplitAmount` = `Σ cost_amount`
3. 同一工单多次入库（逐件）→ `receiptCount` 按行计
4. 未传 `workOrderNos` → 返回空数组（不扫全库）
5. 工单不存在 → 返回 `receiptCount=0` 的行（不抛错）
6. 已逻辑删除的流水不计入

### MES `FinishedCostGapRevalueTest`（新，11 例 · 实施后实际例数）

1. `dryRun` 不发请求、不写库，只返回计划
2. 成本完整 + 金额不一致 → `REVALUE`，`finished_cost_amount` 更新
3. 成本完整 + 金额一致 + ERP 返回 SKIPPED → 计入 `revalued`（因为分项被回填）
4. 材料未归集（有未回填行）→ `SKIP`，原因含行数
5. 材料净额 ≤ 0 → `SKIP`（无领料或全退回）
6. 点名未完工工单 → 仍出现在结果里并给 `SKIP` 原因（不静默消失）
7. `tryAutoRevalue`：`finished_cost_amount` 非空但金额不一致 → 不再跳过（D1 反向验证）
8. 批量中途单张失败 → `failed+1`，其余继续，返回 `rows` 带原因
9. **ERP 抛 `10004`（没有完工入库流水）→ 归 SKIP 而不是 FAIL**，原因点名「去看事件投递」
10. **ERP 清单里 `receiptCount=0` → 预检直接 SKIP，一个请求都不发**（dryRun 计划与实跑结论必须一致）
11. **差额在 1 分钱容差内 → 判「金额已一致」**（与 ERP `MIN_DIFF` 同口径，避免「计划重估 2 张、执行 0 张」）

反向验证（三条，均已实测变红后恢复）：
- 把 D1 判据改回 `finishedCostAmount != null` → 第 7 例红（报「成品成本已与当前归集一致」）
- 把 D3 的 `complete()`/`target == null` 判定删掉 → 第 4、5 例红（`target` 为 null 触发 NPE）
- 把 `receiptCount=0` 预检删掉 → 第 10 例红（`skipped` 期望 1 实际 0）

## 9. 前端

- `WorkOrder.vue`：「成本收口」按钮 → dryRun 弹清单 → 确认实跑 → 结果弹窗（已重估 / 跳过 / 失败 + 缺分项金额前后）。
- 不改菜单、不加路由。

## 10. 真机验收清单（2026-12-30 已执行，逐项实测）

- [x] ERP 新端点对 `WO202612180002` 返回 `unsplitCount=1`（实测 `receiptCount=1 / unsplitCount=1 / unsplitAmount=10.0`）
- [x] MES dryRun 给出可收口清单（实测扫 18 张 COMPLETED，首次预演 11 张 `REVALUE`、7 张 `SKIP`）
- [x] 实跑后抽样的 8 张工单 `material+labor+overhead` 非空且**等于成品成本**（见下方判据修订）
- [x] 金额一致的那些走 SKIPPED：`inv_cost_adjust` 有 `SKIPPED` 行、`inv_transaction.cost_amount` 未变
- [x] `RECEIPT_UNSPLIT` 由 **64 笔 / 5,958.85** 降到 **57 笔 / 5,913.25**（剩 9 行属「成本本来就算不齐」的 5 张工单，按 §6.3 如实 SKIP；另 48 笔的 `biz_no` 是 `MI*/MR*/COST-BUMP` 等非工单来源的历史流水，不在本端点口径内）
- [x] `wipDiff` 仍为 **−827.9377**（未变）：重估使 `wipGl` 与 `wipFlow` 同步下移 139.9388，证明补分项走的是正规记账链路，没有单边动账

### 判据修订（实施中发现原判据写错）

原文写「三列之和 = `cost_amount`」。实测不成立：**ERP 的工单级重估从不改 `inv_transaction.cost_amount`**，
它只写 `inv_cost_adjust` 差额单，`cost_amount` 永远是「完工当时的暂估入库金额」。所以正确判据是：

```text
material + labor + overhead == 成品成本（= cost_amount 合计 + Σ 该工单已生效的 inv_cost_adjust.diff_amount）
                              == MES wo_order.finished_cost_amount
```

实测 8 张逐一对上：`WO202612180002` 63.20、`180003/180004/180005/180006` 各 123.20、
`WO202612160016` 53.1148、`WO202612170004` 39.2570（MES 39.2567，差 0.0003 为 4 位小数舍入）、
`WO202612240004` 两行各 108 合计 216（该工单两行属「整额重复写」遗留形态，按数量分摊后每行各 108）。

## 11. 实施中新增的两条守卫（均由真机抓出来）

1. **`10004` 归 SKIP 而不是 FAIL**：真机第一次实跑有 2 张（`WO202612150001`、`WO202612290001`）报
   「ERP 成本重估失败：工单 … 没有对应的完工入库流水」。这不是我方算错，而是完工事件没送到 ERP——
   归 FAIL 会让人以为「重试几次就好」。改为 `ErrorCode.ERP_DATA_NOT_FOUND` → 批量侧判 SKIP 并点名
   「去看事件投递」。ERP 异常的语义映射放在 `FinishedCostRevaluator.doRevalue` 的 catch 里，单张入口语义不变。
2. **`receiptCount=0` 前置拦掉 + 金额容差 0.01**：dryRun 最初报「将重估 2 张」而实跑 0 张，两个原因——
   dryRun 不知道 ERP 没有该工单的入库行，且本地按精确值比金额而 ERP 按 0.01 容差判 SKIPPED。现在
   dryRun 先用只读清单预检（`receiptCount=0` → SKIP），金额比较用 `AMOUNT_TOLERANCE = 0.01`，
   预演与执行结论完全一致（实测连续两次：预演 0 重估 / 18 跳过，实跑同样）。
