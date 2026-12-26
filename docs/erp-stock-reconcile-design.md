# MES ↔ ERP 出入库对账看板设计（M106）

> 目标：在一张页面上回答三个问题——**MES 发生的领料/退料/完工，哪些还没到 ERP？到了的数量金额对不对？ERP 记了账没有？**
> 涉及两仓：MES 出页面与服务（主），ERP 出一个开放查询接口 + 一个索引（辅）。

---

## 1. 问题

MES 的跨系统出口只有 `sys_outbox` 一条路（发料 `MATERIAL_ISSUED`、退料 `MATERIAL_RETURNED`、完工 `WO_COMPLETED`、质检 `INSPECTION_DECIDED`），投递失败会退避重试、最终 `DEAD`。现状：

- **没人看得见整体**：`Outbox` 运维页只能按状态/topic/keyword 看**单条事件**，看不到「本月 82 张领料单里有 3 张没到 ERP」这种结论；
- **`sys_outbox.doc_no` 三个写入点根本没设**（工单完工、领料、退料；只有质检设了）——事件与业务单据在库里没有可索引的关联列，`keyword` 只能 `payload LIKE`。这是本轮要一并修的真实缺陷；
- **到了 ERP 之后对不对没人核**：数量口径（ERP 出库流水是负数）、金额（ERP 回传成本后 MES 才落 `issued_cost`）、凭证（M41 白名单类型应逐笔记账）三处都可能静默偏离；
- **ERP 侧没有按业务单号查流水的开放接口**：`/open/v1/inventory/*` 只有 stocks / stock-summary / costs / serials，全部按物料维度，查不到「这张领料单在 ERP 落了什么」。

结果是账实不符只能靠人肉：翻 outbox、翻 ERP 库存流水、翻凭证三张表对着看。

## 2. 范围

**做**：单据级对账（一张单一行结论）+ 六种差异码 + 事件层/流水层/凭证层三段串联 + 只读页面。

**不做**：
- **不做自动修复**。差异只报，修复走既有路径：`Outbox` 页重投、ERP 补账接口、人工改单。自动修复会把「校验目标当输入」（坑 73 的教训），且对账页一旦能写库就得自己再造一套事务边界；
- 不做金额级重算（MES 侧金额是 ERP 回传的成本，两边各算一次必然舍入出两个数；这里只判「有没有、是不是 0」）；
- 不做物料级/批次级钻取（第一期先回答「哪张单不对」，行级差异留给详情抽屉显示原始流水）；
- 不引入对账快照表（见 §4.4）。

## 3. 关联键（最关键的一节）

跨系统对账成立的前提是两侧有同一个键。链路实测如下：

```
MES 单据 ──outbox(payload.docNo/issueDocNo)──→ ERP /open/v1/inventory/{inbound,outbound}
                                                   ├─ sys_open_idempotency(api, app_key, idem_key) → id
                                                   ├─ inv_transaction(biz_type='MES_WORK_ORDER', biz_id=id, biz_no=externalNo)
                                                   └─ fin_voucher(biz_type='PROD_RECEIPT'/'PROD_ISSUE', biz_id=id, biz_no=externalNo)
```

| 对账层 | 关联键 | 说明 |
|---|---|---|
| MES 单据 ↔ outbox 事件 | `wo_*.doc_no` = `sys_outbox.doc_no` | **需先修 §6 的缺陷**，否则这层不成立 |
| outbox 事件 ↔ ERP 流水 | `sys_outbox.doc_no` = `inv_transaction.biz_no` | `biz_no` 就是推送时的 `externalNo`，MES 侧传的是单据号本身 |
| ERP 流水 ↔ 凭证 | `inv_transaction.biz_id` = `fin_voucher.biz_id`（且 biz_type 成对） | `biz_id` 是幂等记录 id，同一次推送的流水与凭证必然同值 |

**两个坑要写在设计里，避免实现时走偏**：

1. **退回单的 `biz_no` 是退料单号，不是原领料单号**。`MaterialReturnHandler` 里 `externalNo = payload.issueDocNo`（退料单号），`sourceBizNo = 原领料单号` 落到 `inv_transaction.source_biz_no`。所以对账一律用 `biz_no`，**不要**拿 `source_biz_no` 当关联键（它是「退的是哪张单」的溯源信息）。
2. **`INSPECTION_DECIDED` 不产生库存流水**。它只搬库存状态（合格→非限制），对账口径里要显式排除，否则每一张质检单都会被报成「ERP 无流水」的假差异。

## 4. 口径与算法

### 4.1 取数范围

- **MES 侧单据**：按「业务发生时间」落在 `[from, to]`，状态取「已过账」集合：
  - `wo_material_issue`：`ISSUED`、`REVERSED`（草稿/作废不推 ERP，不算差异）
  - `wo_material_return`：`RETURNED`
  - `wo_order`：`COMPLETED`（`producedQty > 0`）
- **MES 侧事件**：`sys_outbox where doc_no in (:单据号)`，按单号取**全部**事件——同一单号天然会有多条：领料单红冲时又写一条 `MATERIAL_RETURNED`（`doc_no` 仍是原领料单号），工单分批完工会写多条 `WO_COMPLETED`。判定规则是「该单号的所有事件都 SENT 才算到达」，任一条非 SENT 即报 `EVENT_PENDING`（并带上最先出问题那条的状态）。
- **ERP 侧流水**：批量调新增开放接口，单批 ≤ 100 个单号（见 §5）。
- 单次扫描上限 **2000 张单**，超了直接 `10001` 让用户缩范围——比分页后每页重算更诚实（分页会让「合计」在不同页之间漂移，坑 64）。

### 4.2 三段串联

对每张单：

```
单据 ──有事件吗？──否──→ EVENT_MISSING
        │是
        ├─事件 NEW/FAILED/DEAD？──是──→ EVENT_PENDING（带事件状态与 lastError）
        │否（SENT）
        └─ERP 有流水吗？──否──→ ERP_TX_MISSING
                │有
                ├ Σ流水数量 ≠ 单据数量（出库取绝对值）？──是──→ QTY_MISMATCH
                │否
                ├ 单据有金额、Σ流水金额 = 0？──是──→ AMOUNT_MISSING
                │否
                ├ 流水应记账（MES_IN/MES_OUT）但无凭证？──是──→ VOUCHER_MISSING
                │否
                └ OK
```

**一张单只报一个码**，按上表顺序取第一个命中项。同一张单同时缺凭证又金额为 0 时只报 `AMOUNT_MISSING`——因为金额为 0 通常正是没有凭证的原因，报两条会让人以为有两个独立问题。

### 4.3 数量与金额的口径

| 单据类型 | 期望数量 | ERP 侧比较值 | 备注 |
|---|---|---|---|
| 领料 `ISSUED` | `Σ issue_qty` | `\|Σ inv_transaction.quantity\|` | ERP 出库流水 `quantity` 为负，取绝对值 |
| 领料 `REVERSED`（整单红冲） | **0** | `Σ quantity`（出库负 + 回冲正） | 红冲后净额必须归零；按 `issue_qty` 比会 100% 误报 `QTY_MISMATCH` |
| 退料 `RETURNED` | `Σ return_qty` | `Σ quantity` | 退料在 ERP 是入库（正数） |
| 完工 `COMPLETED` | `wo_order.produced_qty`（累计） | `Σ quantity` | 一张工单可分多次完工，取累计 |

**「领料单 REVERSED → 期望 0」是这份口径里最容易被写错的一条**：整单红冲走的是 `MaterialIssueServiceImpl.reverse()`，它写的是 `MATERIAL_RETURNED` 事件但 `payload.issueDocNo` 仍是**原领料单号**（幂等键加 `:RET` 后缀区分）。于是同一个 `doc_no` 在 ERP 侧同时有出库行与入库行，Σ 应为 0。若照「按 `issue_qty` 比 `|Σ|`」写，红冲过的单子全部变成数量不符。

金额只判「是否为 0」，不比绝对值：MES 的 `issued_cost` 是 ERP 回传值，ERP 的 `cost_amount` 是记账值，两边都源自同一笔流水，重算只会引入舍入差（坑 42）。

### 4.4 为什么不建对账快照表

快照表引入第三份数据，**它自己也需要对账**：单据改了、事件重投了、ERP 补账了，快照就成了过期结论，且没有任何机制能保证它被刷新。本设计全部实时计算，代价是一次请求要打 ERP，靠「单批 100 单号 + 2000 单上限」把耗时控住。

例外情形（本期不做，写在这里备查）：若将来日报需要「每天 00:00 的对账结论」，那时才落地快照并明确「快照不可改，只追加」。

## 5. ERP 侧新增（yichen-erp）

### 5.1 开放查询接口

```
GET /api/v1/open/v1/inventory/transactions?bizNos=MR202612260001,MR202612260002
权限：SCOPE_inventory:read（与 /inventory/stocks 同级）
```

响应（行级，按 `biz_no` 分组由调用方聚合）：

```json
[
  {"bizNo":"MR202612260001","transType":"MES_OUT","materialId":"...","quantity":-10.0000,
   "costAmount":120.5000,"bizType":"MES_WORK_ORDER","voucherNo":"PZ20261226-301","voucherBizType":"PROD_ISSUE"}
]
```

- 只返回 `biz_type = 'MES_WORK_ORDER'` 的流水——开放接口不该把内部单据（采购/销售）的流水暴露给 MES；
- `bizNos` 单批上限 100，超了 `10001`；空值时返回空数组而不是全表（防止误调用拉爆）。

### 5.1.1 凭证号怎么拿（架构约束）

`openapi` 模块**不依赖 finance**（业务模块之间不互相依赖，AGENTS §3），查不到 `fin_voucher`。两个方案里选 SPI：

- ❌ 给 `openapi` 加 `yichen-erp-finance` 依赖：破坏模块约束，还会把整条财务链路拖进开放平台上下文；
- ✅ 在 `yichen-erp-common` 加轻量 SPI：

```java
public interface VoucherLookupPort {
    /** key = bizId，value = 凭证号；同一 bizId 有多张（红冲后重记）时取 POSTED 的第一张 */
    Map<Long, String> findVoucherNos(String bizType, Collection<Long> bizIds);
}
```

finance 侧一个实现（`biz_type + biz_id in (...)`、`status='POSTED'`），openapi 侧用 `ObjectProvider<VoucherLookupPort>` **懒取**（与 `ProductionVoucherPort` 同款，坑 29：构造注入会形成天然构造环）。拿不到实现时 `voucherNo` 全为 null——那时 `VOUCHER_MISSING` 会是假差异，所以单体部署必须带 finance 模块；单模块切片测试里该列为空是预期行为。

### 5.2 索引

`inv_transaction.biz_no` 现在没有索引，按单号批量查会全表扫。新增迁移 **V93**：

```sql
CREATE INDEX idx_inv_trans_biz_no ON inv_transaction (tenant_id, biz_no);
```

## 6. MES 侧前置缺陷修复

### 6.1 `sys_outbox.doc_no` 三个写入点没设

实测：`WorkOrderServiceImpl:634`、`MaterialIssueServiceImpl:463`、`MaterialReturnServiceImpl:241` 都只设了 `topic/payload/sendStatus/retryCount`，`docNo` 为 null；只有 `InspectionServiceImpl:213` 设了。

**影响**：① 对账第一层关联不成立；② `Outbox` 运维页的 `keyword` 只能靠 `payload LIKE`，模糊匹配会把 `MR202612260001` 和 `MR202612260011` 一起捞出来；③ 无法按单号加索引。

**修法**：四处写入点统一补 `event.setDocNo(<业务单号>)`：
- 完工入库 → `order.getDocNo()`
- 领料 → `header.getDocNo()`
- 退料 → `header.getDocNo()`
- 质检 → 已经是 `order.getDocNo()`

### 6.2 索引

迁移 **V55**（MES 当前最大 V54）：

```sql
CREATE INDEX IF NOT EXISTS idx_outbox_doc_no ON sys_outbox (tenant_id, doc_no, topic);
```

### 6.3 历史数据

存量事件 `doc_no` 为空，不回填：`payload` 是 JSON，回填要写一段一次性脚本解析、且无法覆盖所有历史 topic 形态。对账看板遇到历史事件时按「`doc_no` 为空 → 用 payload 里的单号兜底」处理？**不兜底**——直接在页面上给出提示「N 条历史事件无单号，不计入对账」，把口径写清楚比偷偷兜底更可信（与坑 41「过滤只影响展示、汇总一律全量」同一类诚实原则）。

## 7. 接口（MES）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/report/erp-reconcile` | 参数 `from` / `to`（必填）/ `docType`（可选 `ISSUE`/`RETURN`/`COMPLETE`）/ `diffOnly`（默认 true） |

响应：

```json
{"from":"2026-12-01","to":"2026-12-31",
 "erpReachable":true,
 "scannedDocs":82,"scannedEvents":84,"legacyEvents":3,
 "summary":{"issueCount":60,"returnCount":4,"completeCount":18,
            "okCount":79,"diffCount":3,
            "byCode":{"EVENT_MISSING":1,"EVENT_PENDING":1,"QTY_MISMATCH":1}},
 "rows":[{"docNo":"MR202612260003","docType":"ISSUE","docDate":"2026-12-26","workOrderDocNo":"WO202612260001",
          "mesQty":10.0000,"eventStatus":"SENT","erpQty":8.0000,"erpAmount":96.0000,
          "voucherNos":["PZ20261226-301"],"diffCode":"QTY_MISMATCH","diffNote":"MES 10 / ERP 8"}]}
```

- `erpReachable=false` 时：事件层结论照常给（`EVENT_MISSING` / `EVENT_PENDING` 可判），流水层与凭证层**不下结论**（`diffCode` 置 `ERP_UNREACHABLE`），页面用黄色提示而不是红条——ERP 挂了不是账错了；
- `diffOnly=true` 只返回非 OK 行（页面默认），`false` 返回全部（用于导出与排查）。

错误码：`10001` 参数（区间缺失/倒挂/超 2000 单）、ERP 不可达不抛错（降级为 `erpReachable=false`）。

## 8. 前端

新增页面 `/report/erp-reconcile`「ERP 对账」，挂在「报表分析」菜单下：

- 顶部：日期区间（默认本月，快捷「本月/上月」，**右端点 cap 到今天**——坑 68）、单据类型下拉、只看差异开关、查询按钮；
- 四张统计块：扫描单据数 / 一致数 / 差异数 / 历史无单号事件数；
- 差异码分布（小标签：`未生成事件 1 / 未送达 1 / 数量不符 1`），点标签过滤表格；
- 表格列：单据号、类型、业务日期、工单号、MES 数量、事件状态、ERP 数量、ERP 金额、凭证号、差异码、说明；
- 行点开抽屉：文档给原始 ERP 流水行（transType / quantity / costAmount / voucherNo），不在列表里堆。
- ERP 不可达时页面顶部黄条：「ERP 暂不可达，仅显示事件层结论」，统计块里流水层留空。

### 8.1 新增一个菜单 = 三处同改（MES 版）

**MES 的侧栏同样是手写的**（`src/views/layout/Index.vue` 里的 `el-sub-menu`，与 ERP 坑 49 完全同款），所以落地清单是三处，漏一处就是「页面能路由到、用户点不到」：

1. `sys_permission` 插一行（接口/前端 `hasPermission` 用）：id=**70**（MES 库当前 `max(id)=69`）、`parent_id=60`、`code='rpt:erp-reconcile'`、`type='MENU'`、`path='/report/erp-reconcile'`、`sort_no=5`；同时 `sys_role_permission` 绑 ADMIN（`role_id=1`），行 id=**70269**（当前 `max(id)=70268`）；
2. `src/router/index.ts` 加路由，`meta.title='ERP 对账'`；
3. `src/views/layout/Index.vue` 报表分析子菜单下加 `<el-menu-item v-if="hasPermission('rpt:erp-reconcile')" index="/report/erp-reconcile">ERP 对账</el-menu-item>`。

以上三处全部写进 **V55** 同一批（权限行与索引同属一个迁移，避免两个迁移号来回改）。

> 与 ERP 坑 48 的差异：MES 这个库的 id 是「人工小整数」（60~69），不像 ERP 已到 200+。写死 70 之前先 `SELECT MAX(id) FROM sys_permission` 核一遍，与本文档核对；一旦库里已有人占了 70，改用动态取号。

## 9. 测试与验收

### 9.1 MES 服务层（`ErpReconcileTest`，本机真实 PostgreSQL + Testcontainers）

ERP 侧用 `@TestConfiguration` 注册一个假的 `ErpTransactionQueryPort`（**不用 Mockito**，坑 26），按单号返回预设流水：

1. 全部一致 → `diffCount=0`，`okCount=N`；
2. 单据已发料、无事件 → `EVENT_MISSING`；
3. 事件 `FAILED` → `EVENT_PENDING`，`diffNote` 带 lastError；
4. 事件 `SENT`、ERP 无流水 → `ERP_TX_MISSING`；
5. 数量不符（MES 10 / ERP 8）→ `QTY_MISMATCH`；
6. 金额为 0 → `AMOUNT_MISSING`；
7. 无凭证 → `VOUCHER_MISSING`；
8. 一张单同时「金额 0 + 无凭证」→ 只报 `AMOUNT_MISSING`（断言只有一行）；
9. 质检事件不计入对账（`INSPECTION_DECIDED` 单据不出现在结果里）；
10. 退料单用退料单号关联（不是原领料单号）；
11. **领料单整单红冲 → 期望净量 0**：同一 `doc_no` 有 `MATERIAL_ISSUED` 与 `MATERIAL_RETURNED` 两条事件、ERP 有出库行与回冲行，Σ=0 → `OK`（不是 `QTY_MISMATCH`）；
12. 同一单号多条事件、其中一条 `FAILED` → `EVENT_PENDING`；
13. ERP 不可达 → `erpReachable=false`，流水层不出结论、事件层照常；
14. 区间超 2000 单 → `10001`；
15. `diffOnly=false` 返回全部行。

### 9.2 outbox 单号（`OutboxDocNoTest`）

16. 发料 → 事件 `doc_no` = 领料单号；
17. 完工 → 事件 `doc_no` = 工单号；
18. 退料 → 事件 `doc_no` = 退料单号；
19. `Outbox` 运维页按单号 keyword 精确命中（不再 `payload LIKE` 带出相邻单号）。

### 9.3 ERP 侧（`OpenApiTransactionTest`）

20. 按 `bizNos` 返回行级流水，带 `voucherNo`；
21. 只返回 `biz_type='MES_WORK_ORDER'` 的流水（采购入库流水不出现）；
22. `bizNos` 超 100 → `10001`；空 → 空数组。

### 9.4 真机验收

- 本机 ERP 18080 + MES 18090 都起，MES 侧发一张领料单 → 等投递 → 对账页该单 `OK`，凭证号与 ERP 侧 `fin_voucher` 一致；
- 手工把事件改 `FAILED` → 对账页报 `EVENT_PENDING`，页面上重投 → 变 `OK`；
- 关掉 ERP（停进程）→ 对账页黄条 + 事件层结论仍在；
- 浏览器逐项点：区间切换、只看差异、标签过滤、抽屉原始流水，断言无 pageerror。

### 9.5 浏览器回归

`e2e/m106-erp-reconcile.mjs`（13 项，真机实测 13 OK / 0 FAIL）：

1. 侧栏「报表分析」子菜单展开后能看到「ERP 对账」入口（**子菜单默认收起，直接抓 `.el-menu` 的 innerText 拿不到子项**——坑 49）；
2. 页面标题含「MES ↔ ERP 出入库对账」，汇总卡「扫描单据 / 差异」渲染；
3. 默认打开「只看差异」开关；
4. 默认视图（本月区间）出现「缺事件」差异标签、差异分布区、以及「历史事件没带单号」提示；
5. 关掉「只看差异」后出现结论「一致」的行，今天这笔领料单 `MR202612260001` 在表里、带出 ERP 凭证号 `PZ20261226`、MES / ERP 数量（3 / -3）都渲染；
6. 无 `pageerror`、无 `console.error`、无接口 `code≠0`。

反向验证：把 `views/layout/Index.vue` 的菜单项改 `v-if="false"` 重跑 → 第 1 条变红（其余仍绿），恢复后 13 项全绿。这证明脚本守得住「页面能路由到、但用户点不到」这个最容易漏的坑。

## 10. 交付顺序

1. ERP：V93 索引迁移 + 开放查询接口 + `OpenApiTransactionTest`；
2. MES：outbox 补 `doc_no`（4 处）+ 索引迁移 + `OutboxDocNoTest`；
3. MES：`ErpTransactionQueryPort` + `ErpReconcileService` + 控制器 + `ErpReconcileTest`；
4. MES 前端页面 + e2e；
5. 真机验收（两系统同起）、浏览器回归；
6. 文档同步（两仓 AGENTS 坑清单 + progress-log）、提交推送、查 CI。

## 11. 已知不做与备查

- **`INSPECTION_DECIDED` 的对账**：它搬库存状态（`inv_stock.status`），要核就得比对四个状态桶的数量。本期不做——状态转移有 `inv_status_transfer` 单据可查，等真有「状态对不上」的实例再说；
- **成本口径对账**：MES `issued_cost` = ERP `cost_amount` 是回传值，理论上必然相等；若 M21-B 那次回写成败（handler 里 `try/catch` 只 warn 不重试），MES 侧会是空值。本期只判「ERP 金额为 0」，**MES 金额为空**这一情形在详情里显示为 `—`，不报警——它是「成本没回写」的问题，归 M107 的「成本回写补齐」处理；
- **ERP 侧白名单**：`MES_IN/MES_OUT` 已在 `BOOKED_TRANS_TYPES` 里（坑 40/47），所以 `VOUCHER_MISSING` 正常应为 0；一旦报出来，说明有人把类型从白名单删了或记账抛错被吞了，这正是这条规则的价值。

## 12. 交付记录（2026-12-26）

**ERP 侧**（`yichen-erp`）：`V93__inv_trans_biz_no_index.sql`、`VoucherLookupPort`（common SPI）、`VoucherLookupServiceImpl`（finance）、`OpenApiTransactionView`、`OpenApiTransactionService`、`OpenApiController` 新端点、`OpenApiTransactionTest` 8 例。

**MES 侧**：三处 outbox 写入点补 `doc_no`（工单 / 领料含红冲 / 退料）、`V55__erp_reconcile.sql`（索引 + 动态取号插 `rpt:erp-reconcile` + 绑 ADMIN）、`openapi/mapper/ErpReconcileQueryMapper`、`openapi/reconcile/` 下 8 个类、`ErpReconcileTest` 20 例；`MaterialIssueFlowTest` / `MaterialReturnTest` / `WorkOrderFlowTest` 补 `doc_no` 断言（四类 39 例全绿）；前端 `api/report.ts` + `views/report/ErpReconcile.vue` + 路由 + 手写菜单（`npm run build` 含 `vue-tsc` 与 id 精度门禁全过）。

**真机链路**：开放平台新建应用（scope 含 `inventory:read`）→ MES 用 6 个 `YICHEN_MES_ERP_*` 变量重启 → `POST /execution/issues` 建 `MR202612260001`（2 + 1 = 3）→ `/issue` 发料 → outbox `doc_no` 正确落库 → ERP 产出两条 `MES_OUT` 流水与两张凭证 → 对账 `docs=1 / events=1 / okCount=1 / diffCount=0`。

**真机踩到并修掉的问题**
1. 设计假设 `biz_type` 恒为 `MES_WORK_ORDER` 是错的：出库领料写的是 `MES_ISSUE`，第一版把已成功推送的领料单全报成 `ERP_TX_MISSING`（ERP 坑 212 / MES 坑 156）；
2. 仓储包路径：`@MapperScan("**.mapper")` 要求 Mapper 必须放 `com.yichen.mes.<模块>.mapper`，放业务包里上下文起不来、只报 `NoSuchBeanDefinitionException`（MES 坑 155）；
3. MES 批次号与 ERP 批次号体系不同，跨系统推送会因「ERP 侧批次无库存」失败——验收时在 ERP 侧按 MES 批次号插了库存行，这是**业务侧要处理的主数据对齐问题**，不在本期范围；
4. 历史 72 条 outbox 事件 `doc_no` 为空，页面显式提示「历史事件没带单号」，不做静默回填。

**截图**：`e2e/m106-erp-reconcile.png`（默认只看差异）、`e2e/m106-erp-reconcile-all.png`（关掉只看差异后的「一致」行与凭证号）。
