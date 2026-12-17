# M21-B 领料成本落库与金额视图

> 所属里程碑：M21 用料成本归集。上游是 ERP 侧 `docs/openapi-cost-readback-design.md`（M21-A 已上线）。
> 本文件覆盖 MES 侧：成本字段、投递成功回写、历史回填、差异视图金额。

## 1. 问题

M21-A 之后 ERP 每次出库/入库都会回传 `unitCost` / `costAmount`，但 MES 收到就丢了——`wo_material_issue_line` 只有 `issue_qty / returned_qty / scrapped_qty`，没有任何金额列。结果是：

- 工单差异只知道「多耗 3 件」，不知道「多耗 30 块」；
- 报废 `scrapped_qty` 只是件数，损失金额无从呈现；
- 想做生产领料记账与差异分摊（M21-C），先得有金额。

## 2. 口径（锁死）

1. **金额只来自 ERP 的过账回传**，MES 不自建标准价、不做移动加权。MES 侧所有金额都能追溯到一次 ERP 出库/入库。
2. **回写是覆盖不是累加**：ERP 幂等键 `MR:领料单:行:…` 唯一对应「该行这次出库」，重试会命中幂等返回同一金额。若写成累加，重投一次金额就翻倍——这是本组件最容易踩的坑。
3. **已发成本 = ERP 出库 `costAmount`**，记为 `issued_cost_amount`（正数）。
4. **已退成本 = ERP 退料入库 `costAmount`**，记为 `returned_cost_amount`（正数）。ERP 已按原出库单价回冲，所以「净耗成本 = 已发 − 已退」在跨期成本变动下依然自洽。
5. **净耗成本 = 已发成本 − 已退成本**。
6. **单位成本是派生的**：`unitCost = issued_cost_amount / issue_qty`（该行加权均价，跨批时 ERP 已给加权结果）。数量为 0 时给 `null` 而不是 0，前端显示「—」。
7. **差异金额 / 报废金额是估算**，用 `数量 × unitCost` 得出，UI 上必须标「估算」——它们不是 ERP 记过账的数字，只是把件数差异折算成钱，给人一个量级感。真账在 M21-C 的凭证里。
8. **成本缺失 ≠ 0**：历史单（M21-B 之前发料）`issued_cost_amount` 为 0 但 `issue_qty > 0`，视图给 `costed=false` 并整体不显示金额，避免把「没回填」渲染成「零成本」。回填后自然变 true。

## 3. 改动

### 3.1 表（V28）

`wo_material_issue_line` 加两列：

| 列 | 含义 |
|----|------|
| `issued_cost_amount DECIMAL(18,4) DEFAULT 0` | 已发成本（ERP 出库回传） |
| `returned_cost_amount DECIMAL(18,4) DEFAULT 0` | 已退成本（ERP 退料入库回传，退料行按 `issue_line_id` 归到原领料行） |

不新建表：金额天然属于领料行，另建「成本表」只会多一个同步点。

### 3.2 回写（openapi 模块）

- `MaterialIssuedPayload.Line` / `MaterialReturnedPayload.Line` 加 `issueLineId`（新字段；老载荷为空时按「单据号 + 行号」反查，兼容已入队事件）。
- `MaterialIssueHandler`：每行出库成功后 `setIssuedCost(response.getCostAmount(), lineId)`。
- `MaterialReturnHandler`：每行入库成功后 `addReturnedCost(response.getCostAmount(), issueLineId)`——注意这里是**按行累加**（同一原领料行可能被多张退料单分次退），所以用 `returned_cost_amount + #{amount}`，而 `issued_cost_amount` 用覆盖（一行只出库一次）。
- 回写失败不阻断投递成功判定，但要打 WARN 并把 `issueLineId` 记进日志（成本可事后用回填接口补，不能因为回写失败让库存出库被重试）。

### 3.3 历史回填

`POST /api/v1/execution/issues/backfill-cost`，body `{ "docNos": ["MB202612170004", ...] }`（上限 50）：

- 对每个领料单号调 ERP `GET /open/v1/inventory/costs?bizNos=`，按 `materialId + batchNo` 对齐到行，`SET issued_cost_amount`；
- 退料单号同样处理，按 `issue_line_id` 归到原领料行累加 `returned_cost_amount`；
- 返回 `{requested, priced, missing: [...]}`，`missing` 是没查到流水的单号（可能从未推送成功），交给人工决定是否重推。
- 幂等：重复调用同一单只覆盖同值，不会翻倍（走覆盖语义，不累加）。

### 3.4 视图（execution 模块）

`MaterialVarianceView` 增：

- 整单级：`costed`（全部有成本才 true）、`totalIssuedCost`、`totalReturnedCost`、`totalNetCost`、`totalVarianceCost`（估算）、`totalScrappedCost`（估算）
- 行级 `Line`：`issuedCostAmount`、`returnedCostAmount`、`netCostAmount`、`unitCost`、`varianceCostAmount`、`scrappedCostAmount`
- `Extra`：`issuedCostAmount`、`returnedCostAmount`、`netCostAmount`

### 3.5 前端

- 领料详情（`MaterialIssue.vue`）：明细表加「已发成本」「已退成本」两列（合计放表尾），列宽先算总宽，宁压别叠（踩坑：13 列 + `fixed` 会遮挡）。
- 工单抽屉差异区（`WorkOrder.vue`）：汇总行加「净耗成本 / 差异金额（估算）/ 报废损失（估算）」，行表加「净耗成本」列；`costed=false` 时这些位置显示「未回填」（不显示 ¥0）。
- 金额格式化统一走既有 `money()`。

## 4. 测试（MES，新增 `MaterialCostTest`）

1. **出库回写**：发料 → handler 成功 → `issued_cost_amount` 等于 ERP 响应 `costAmount`。
2. **重放不翻倍**：同一 Outbox 事件重复投递（ERP 幂等命中）→ 金额仍是首次值。
3. **退料累加**：同一原领料行两次退料 → `returned_cost_amount` 是两次之和，`netCost = issued − returned`。
4. **视图派生**：净耗成本、单位成本、差异金额（估算）、报废金额（估算）数值正确；`issue_qty=0` 时 `unitCost` 为 null。
5. **未回填标记**：历史行（金额 0）→ `costed=false`，金额字段不出现在展示口径里。

## 5. 验收标准

- MES `mvn -q clean package` 全绿（+5 例）。
- 真机：真实发料 → ERP 出库 → `wo_material_issue_line.issued_cost_amount` 有值且与 ERP `cost_amount` 一致；退料后 `returned_cost_amount` 增长；工单差异视图出现净耗成本与估算差异金额。
- 浏览器：领料详情、工单抽屉逐项点过，无报错、无列遮挡。

## 6. 不做

- 不做生产领料记账凭证、不做差异分摊、不做期间成本（M21-C）。
- 不把成本推到 `tr_batch` 或谱系边（那会把 MES 变成第二个成本账）。
- 不做前端成本报表页（现有列表加列即可，报表放 M21-C 之后）。

## 7. 实现与验收记录（2026-12-17 完成）

**落地文件**：`V28__material_cost.sql`、`MaterialIssueLine`（+2 列）、`MaterialIssueLineMapper`（`setIssuedCost` 覆盖 / `addReturnedCost` 累加）、`MaterialCostRecorder`、`MaterialCostBackfillService`、`MaterialCostController`、`ErpCostDto`、`ErpOpenApiClient.fetchCosts`、`StockWriteResponse`（+`batchNos/unitCost/costAmount`）、`MaterialIssueHandler` / `MaterialReturnHandler` 回写、`MaterialVarianceView` / `MaterialVarianceServiceImpl` 金额派生，测试 `MaterialCostTest`（5 例）。

**真机链**：`WO202612170005` 计划 2 → 下达 → 手工领料 `MR202612170001` 发 `MAT-002` 2 件 → ERP `-2.0000 / 6.4000 / 余额 5` → MES 行 `issued_cost_amount 6.4000`；两次各退 1 件 → `returned_cost_amount 3.2000 → 6.4000`（累加）；`material-variance` 整单 `costed=true / totalNetCost 3.20 / totalVarianceCost -6.40`。回填：已回填 `skipped`、无 ERP 流水 `missing`、51 单号 `10001`、清零后 `priced=1` 恢复 6.4000。

**口径再确认（实现时补的两点）**：
- 回写失败只 WARN 不重投：出库已经成功，把事件判 DEAD 会诱发 ERP 侧重复出库查询噪音，金额靠回填补。
- 退料回填「该行已 >0 跳过」而不是「按 RT 单号去重」：MES 没有保存 RT→成本 的明细关联，跳过重算比重复累加安全。

**前端**：领料详情成本列（已发/已退两行）+ 表尾只合计成本列；工单差异区三个金额（净耗 / 差异估算 / 报废估算）+ 行级净耗成本与差异金额；`costed=false` 一律显示「未回填」。负数按会计写法 `-¥6.40`。
