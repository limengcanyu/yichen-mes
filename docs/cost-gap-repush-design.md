# 成本缺口一键重推 DEAD 事件（M108）

> 上游：M107「领料成本缺口台账与一键补齐」（`docs/material-cost-gap-design.md`）。
> 本文只解决 M107 明确留下的那一半：**缺口行的事件状态是 `DEAD` 时，ERP 根本没有流水可补**。

## 1. 问题

M107 真机收尾时的实测结果（同库同一天）：

- 台账 23 行缺口 → 一键补齐后剩 7 行，`pricedLines=15`（含 10 行批次兜底）、`missingDocs` 6 张；
- 再补一次：`pricedLines=0`、`gapLinesAfter` 仍是 7 —— 补齐这条路已经走到头了；
- 剩下 7 行的 `eventState` **全是 `DEAD`**：`MATERIAL_ISSUED` 事件投递失败进了死信，ERP 侧压根没收到出库请求，自然没有成本可回读。

也就是说 M107 只给了「诊断」，没给这 7 行的「处置动作」。用户在缺口页看到的是一条走不通的路：补也补不了、又不知道去哪儿补。

## 2. 现状盘点（先看有什么，再决定造不造）

| 能力 | 现状 | 位置 |
|---|---|---|
| 事件重投 | **已有**：把 `FAILED/DEAD` 重置为 `NEW`，清 `retry_count` 与 `next_retry_at`，保留 `last_error` | `OutboxOpsServiceImpl#reset` / `retry` / `retryBatch`（上限 50 条） |
| 投递调度 | **已有**：`@Scheduled` 每 5 秒扫 `NEW/FAILED`，按退避重投，超次转 `DEAD` | `OutboxDispatcher#scheduledDispatch` / `dispatchOnce` |
| 手动触发投递 | **已有**：`dispatchOnce()` 可被同步调用，内部有 `AtomicBoolean` 防重入 | 同上 |
| 事件表按单号查 | **已有**：M106/M107 起 `sys_outbox.doc_no` 已回填（V56） | `sys_outbox.doc_no` |
| 页面入口 | 独立「Outbox 运维」页可重投，但**要从缺口页跳走、还要自己找事件 id** | `views/.../Outbox*` |

结论：**不新造重投机制**。M108 只在缺口台账上补一个「按业务单号重推 DEAD 事件」的动作，把两条页面串成一条链。

## 3. 安全前提：重推不会重复扣 ERP 库存

这是本设计唯一必须论证清楚的点，否则「一键重推」等于「一键重复出库」。

证据链：

1. MES 推送领料事件时，幂等键是**按行、且只由业务单号推导**：
   `MaterialIssueHandler`：`request.setIdempotencyKey("MR:" + issueDocNo + ":" + lineNo)`——同一领料单的同一行，永远算出同一个键；退料是 `MR:{issueDocNo}:{lineNo}:RET`，完工是 `WO:{docNo}:FIN`（`MaterialReturnHandler` / `WorkOrderCompletedHandler`）。
2. ERP 开放平台的幂等语义（`OpenApiIdempotencySupport`）：
   - 同 `appKey + idemKey + 请求指纹` 且历史 `SUCCESS` → **回放缓存结果，不再变动库存**；
   - 同键不同指纹 → 抛 `40001`（防止幂等键被挪用）；
   - 首次 → 写 `PROCESSING`，唯一索引冲突按 `40002` 处理。
3. 重投用的是 **`sys_outbox.payload` 里落库的原始快照**，请求体一字不改 → 请求指纹不变 → 命中第 2 条的第一种情形。

所以「ERP 已处理但响应丢了」这种 DEAD（最典型的一种）重投后会幂等回放、拿回成功的响应，MES 侧状态转 `SENT`，随后 M107 补齐就能拿到成本。**这正是 outbox + 幂等键的设计意图**，不是新发明的路子。

反过来，如果 ERP 侧真的拒了（物料不存在、仓库没配、数量非法），重投仍然失败，`last_error` 会刷新成同一个错——这恰好是「该去修主数据」的信号，比静默留着 DEAD 有用。

**已知不覆盖**：红冲后重建同单号、同行的新事件（键相同、数量不同）会让 ERP 抛 `40001`。这属于「同一业务单据被重建」的语义问题，MES 侧目前用新单号规避（红冲会换单号），不在本次范围。

## 4. 接口

`POST /api/v1/execution/issues/cost-gaps/repush`

权限：沿用 `exe:material:issue`（与缺口台账同权限，不新增权限码——省掉 AGENTS 坑 49 的三处同改）。

请求体（可空）：

```json
{ "docNos": ["MB202612160007"] }
```

- `docNos` 省略/空 → 从台账取「**有缺口且事件状态为 DEAD**」的单号（上限 50 张，超出置 `truncated`）；
- 显式传入 → 只处理这些单号（仍上限 50 张，超出抛 `10001`）。

返回：

```json
{
  "requestedDocs": 6,
  "eventsReset": 3,
  "eventsSkipped": 3,
  "dispatched": 3,
  "docsWithoutEvent": ["MB202612170004"],
  "truncated": false,
  "gapLinesAfter": 7
}
```

- `eventsReset`：实际从 `FAILED/DEAD` 重置为 `NEW` 的事件条数（同一单号多条事件会各算一条）；
- `eventsSkipped`：命中了单号但状态不是 `FAILED/DEAD`（例如已经是 `SENT`，或正在 `NEW` 重试中），交给 `retryBatch` 的 skipped 语义；
- `dispatched`：重置后**同步触发一轮投递**，本轮成功投递的条数（受 `yichen.mes.erp.enabled` 控制；关闭时为 0，事件仍在 `NEW` 等调度器）；
- `docsWithoutEvent`：台账里有缺口、但 `sys_outbox` 里没有对应 `MATERIAL_ISSUED` 事件的单号（历史数据没留事件，只能重开单/手工处理）——**必须报出来**，否则用户以为点了全处理了；
- `gapLinesAfter`：重推并投递后再查一次缺口行数，唯一的收敛证明（与 M107 一致）。

实现要点：

- 事件筛选条件：`topic = 'MATERIAL_ISSUED' AND doc_no IN (...) AND send_status IN ('FAILED','DEAD') AND deleted = FALSE`，**只取 id**，交给 `OutboxOpsService.retryBatch` 重置（复用，不重写状态机）；
- 上限 50 条**事件**（不是 50 张单）：一张单可能多行、但 `MATERIAL_ISSUED` 事件是**单据级**一条（payload 内含所有行），所以事件数 ≤ 单数；
- 同步投递调 `OutboxDispatcher#dispatchOnce()`：它顺带会投掉别的 pending 事件，属于「多干不算错」，但接口返回的 `dispatched` 是本轮全部成功条数，不是「我重置的那几条」——文档与前端文案都要写清这一点，别让用户误判。

## 5. 前端

缺口页（`views/execution/CostGap.vue`）在「一键补齐」旁加次按钮「重推 DEAD 事件」：

- 仅当 `records` 里存在 `eventState === 'DEAD'` 的行时可用（否则置灰 + tooltip「台账里没有 DEAD 事件」）；
- 点击 → 二次确认（`ElMessageBox`，文案说清「只重投 MATERIAL_ISSUED，ERP 侧按行幂等，不会重复扣库存」）；
- 结果 alert 扩展：`重置 N 条事件、本轮投递成功 M 条`，`docsWithoutEvent` 非空时单列一条警告（这些单要人工处理），末尾再报 `剩余缺口`；
- 完成后自动 `load(1)` 刷新台账（此时 DEAD 行应变成 `SENT`，成本可由「一键补齐」补上）。

## 6. 测试清单（`CostGapRepushTest`）

1. 只重推 `DEAD`：台账里 `SENT` 的单号不被重置（`send_status` 保持 `SENT`），`eventsSkipped` 计数正确；
2. 只重推**台账里的**单号：库里另有一条不在台账（无缺口）的 `DEAD` 事件，不被触碰；
3. 重置后 `retry_count = 0`、`next_retry_at = NULL`、`last_error` 保留（下次投递覆盖，便于对照）；
4. 不传 `docNos` → 自动取台账 DEAD 单号；51 张 → `truncated = true`、只处理 50 张；
5. 显式传 51 张 → `10001`；
6. 台账有缺口但无 `MATERIAL_ISSUED` 事件 → 进 `docsWithoutEvent`，不算失败；
7. 关闭 ERP 集成（`yichen.mes.erp.enabled=false`）：`dispatched = 0`，事件仍是 `NEW`（等调度器），接口不报错；
8. 事件投递成功后（用 `@Primary` 子类替身让 `dispatch` 成功）：`gapLinesAfter` 在成本补齐后下降——把 M107 的补齐与本接口串成一条用例。

`MaterialCostTest` 的经验：替身要替换 `ErpOpenApiClient` 而不是 Mockito（AGENTS 坑 26）。

## 7. 不做与备查

- **不做自动重推**：定时把 DEAD 全量重置等于「无限重试」，会把真错误（物料不存在）刷成日志噪音，也会掩盖主数据问题。重推必须是人的动作；
- **不做「重推次数」上限**：每次重置都是人点的，重复点同一条在幂等保护下无害（第二次 `eventsReset=0`）；
- **不改 `OutboxOpsService`**：它的 `retryBatch` 已经有跳过脏数据、上限 50、保留 `lastError` 的语义，改它会影响「Outbox 运维」页；
- **不覆盖完工入库（`WO_COMPLETED`）的 DEAD**：完工成本缺口是另一条线（M76 的 `RECEIPT_UNSPLIT`），单独一期做；本期只认 `MATERIAL_ISSUED`。

## 8. 真机验收（2026-12-27，同一库）

起点：M107 收尾现场，`gapLines=7 / gapDocs=6 / gapQty=195`，7 行 `eventState` 全 `DEAD`。

### 8.1 第一次点击 —— 抓到一个真缺陷

`POST /cost-gaps/repush {}` 返回：

```json
{ "requestedDocs": 6, "eventsReset": 6, "dispatched": 0, "gapLinesAfter": "0" }
```

**`gapLinesAfter = 0` 是错的**：psql 直接查 `wo_material_issue_line.issued_cost_amount`，7 行仍然全是 `0.0000`。

根因：`OutboxDispatcher.dispatch()` 的 `finally` 里无条件 `TenantContext.clear()`。
调度线程调用它时没有租户上下文，清空无害；但 M108 让它在 **HTTP 请求线程**里同步执行（`dispatchOnce()`），
于是请求线程的租户（真机是 1）被清掉，紧接着的 `currentGapLines()` 在租户 0 下查询，
查不到任何行 → 报「缺口 0」。

为什么 10 个单测全绿却没抓到：MES 的集成测试数据默认都在 `tenant_id = 0`，
清空后仍然是 0，查询照旧命中。**只有真实租户（1）才暴露**。

修法（`OutboxDispatcher`）：进来先保存 `previousTenant`，`finally` 里恢复原值而不是清空。
新增用例 `CostGapRepushTest.tenantContextSurvivesSyncDispatch`（数据造在 tenant 1、让投递失败），
反向验证：把恢复逻辑改回 `clear()` → `expected: <1> but was: <null>` 变红。

修复后同一请求返回 `gapLinesAfter = "7"`，与 psql 一致。

### 8.2 重推改变了失败原因的性质（本轮最有价值的观察）

重推前 6 条 DEAD 的 `last_error`：

| 单号 | 原错误 |
|---|---|
| MB202612160007 / 0008 | `无法连接 ERP（.../inventory/outbound）：I/O error` |
| MB202612170001 / 0004 | `库存不足：跨 1 个批次可用 4，需要 5 / 10` |
| MB202612170002 / 0003 | `未配置 yichen.mes.erp.default-issue-warehouse-id，无法出库` |

重推并投递后（`eventsReset=6`、`dispatched=0`、耗时约 1 秒），6 条全部变成：

```
ERP 业务错误：库存不足：可用 0，需要 N（同一物料其它批次尚有可用量：批次 DEFAULT 138、批次 C-2128703411397332...）
```

也就是说：

- 前两类（连接失败 2 张、配置缺失 2 张）是**环境性 DEAD**——重推后它们不再报这两类错，说明环境已恢复，事件真正到达了 ERP；
- 剩下的是**数据性 DEAD**——MES 出库指定了具体批次（`C-2128703...`），该批次在 ERP 里可用量为 0；
  而 ERP 明确提示「同一物料其它批次尚有可用量」（`DEFAULT` 批次 138）。

结论：**重推的价值不是「一定成功」，而是把「环境性失败」和「数据性失败」分开**。
环境修好后一推就过；数据问题会稳定复现同一条业务错误，那就该去补库存/改批次，而不是反复点按钮。
这也是本轮给台账补 `eventError`（前端悬停死信标签可看）的直接原因：否则用户点完只看到「还是红的」，无从下手。

### 8.3 页面与脚本

- 台账新增「死信标签悬停下划线 + tooltip 显示 ERP 拒绝原因」，失败时结果条明示「本轮投递**全部失败**」；
- `node e2e/m108-cost-gap-repush.mjs` —— **11/11 通过**（页面/按钮/死信行/按钮可用性/tooltip 原因/幂等弹窗/结果条/剩余行数与表格一致/全部失败提示/零 pageerror/零接口 code≠0）；
- 反向验证：把按钮改成 `v-if="false"` → 第 2 条 `[FAIL] 存在「重推死信」按钮` 并中断（1 通过 / 2 失败）。

剩余 7 行缺口仍是数据问题（批次库存不足），按 §7 的边界不属本期，留给业务侧处理。

## 9. 测试实况

`CostGapRepushTest` **10 例全绿**，`MaterialCostGapTest` 13 例未受影响（合计 23 例）：

1. `onlyDeadAndFailedAreReset` —— SENT/NEW 不动（反向验证：去掉 SQL 里的状态过滤 → `skipped expected 0 but was 2` 变红）
2. `failedIsRetryable`
3. `otherDocsUntouched` —— 库里的其它 DEAD 不被顺手改
4. `resetClearsBackoffKeepsLastError`
5. `defaultsToDeadDocsInLedger`
6. `limitIsEnforced` —— 显式 51 张 → `10001`；不传单号 51 张 → `truncated`
7. `docWithoutEventIsReported`
8. `disabledIntegrationLeavesEventsNew`（含「失败原因要带到台账」断言）
9. `repushThenDispatchClosesGap` —— 重推 → 投递 → 成本回写 → 缺口归零；再点一次 `eventsReset=0` 且不重复投递
10. `tenantContextSurvivesSyncDispatch` —— §8.1 的回归护栏

## 10. 已知不做（本期收口）

- 不按「父批次/任意可用批次」自动改批次出库：那是库存策略变更（会影响成本归集），得单独设计；
- 不做「重推 + 自动补齐」一步到底：补成本的成败取决于 ERP 是否真的过账，混在一起会让结果条说不清哪一步失败；
- 完工入库（`WO_COMPLETED`）的死信重推留给生产成本那一期（M76 的 `RECEIPT_UNSPLIT`）。
