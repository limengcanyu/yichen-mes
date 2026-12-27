# M111 领料出库批次降级与回写（设计）

> 状态：已实现并真机验收（2026-12-27）
> 关联：M67（出库带上 MES 批次与序列号）、M107（领料成本缺口台账）、M110（死信一键重推）、M21-B（成本回写）、M16/M17（ERP 批次与 FEFO）
> 对标：SAP 的「批次确定策略 + 批次替换日志」、Odoo 的 `stock.move.line` 自动分配、用友/金蝶的「批次不指定则按出库策略自动拣批」

---

## 1. 问题

M110 上线后，`MATERIAL_ISSUED` 那 6 条死信（7 行）依旧推不动，重推结果恒定是「ERP 业务错误：库存不足：可用 0，需要 N（同一物料其它批次尚有可用量：批次 C-… 18、批次 DEFAULT 16，请指定批次出库）」。

真机核查（2026-12-27）查明根因不是「没库存」，而是**两套批次号对不上**：

| 领料单 | 物料 | MES 领料行的 `batch_no` | 需要量 | ERP 该仓同物料的实际批次 |
|---|---|---|---|---|
| MB202612160007 | MAT-001 | `MAT-001-20261216-9001` | 20 | `C-…-20261226-0001` 18、`DEFAULT` 16 |
| MB202612160008 | MAT-002 | `MAT-002-20261216-9001` | 10 | `DEFAULT` 138、`C-…-20261226-0001` 19 |
| MB202612170001 | MAT-002 | `MAT-002-20261216-9001` | 5 | 同上 |
| MB202612170002 | MAT-001 / MAT-002 | `…-9001` ×2 | 80 / 50 | 同上 |
| MB202612170003 | MAT-002 | `MAT-002-20261216-9001` | 20 | 同上 |
| MB202612170004 | MAT-002 | `MAT-002-20261216-9001` | 10 | 同上 |

`MAT-00x-20261216-9001` 是 **MES 自己造的批次号**（MES 领料时没有 ERP 批次可选，就按「物料-日期-序号」生成了一个），ERP 的 `inv_stock` 里根本没有这个批次桶，于是无论重推多少次都是「该批可用 0」。

ERP 侧其实早就为这种情况留了口子：`OpenApiWriteService` 的出库分支注释写着「**未传批次时跨批 FIFO 分配（MES 领料单没有批次概念，靠这里兜底）**」，`InventoryService.issue` 里 `batchNo` 为空即跨批扣减并返回 `IssueResult.batchNos()`。问题在于 **MES 从 M67 起强行把自造批次塞了过去**——反而堵住了这条兜底路径。

三个连带问题：

1. **报错把路指错了**：文案说「请指定批次出库」，但这是已审核、已记账的领料单，用户没有地方去改批次；
2. **MES 与 ERP 的批次口径永久分叉**：这条领料行在 MES 显示 `MAT-001-20261216-9001`，ERP 那边如果人工处理，会记到 `DEFAULT` 或 `C-…`，两边对不上，M106 的出入库对账看板就会出现「同单不同批」；
3. **成本回写连带失败**：库存没出库 → `costAmount` 拿不回来 → `issued_cost_amount = 0` → M107 台账里这 7 行一直是「缺口」。

历史线索：M107 真机发现 `inv_transaction` 里 37/45 条 `MES_OUT` 的 `batch_no = 'DEFAULT'` —— 说明「批次对不上」不是这一批单据的偶发，而是长期形态。

## 2. 目标 / 非目标

### 目标

1. **能自愈**：出库时若「MES 指定的批次在 ERP 无可用量」，自动降级为「不指定批次」，由 ERP 按 FIFO 跨批分配（ERP 侧 `InventoryService.issue` 已支持：`batchNo` 为空即跨批，返回 `IssueResult.batchNos()`）；
2. **改完对得上**：把 ERP 实际动到的批次回写 MES 领料行（`batch_no` 换成 ERP 的口径），并在 `remark` 留痕「原 MES 批次 → ERP 批次」，让 M106 对账不再出现「同单不同批」；
3. **失败要说准**：降级后仍不足时，报错必须是「跨 N 个批次可用 X，需要 Y」（这才是真没货），同时保留原批次错误作为背景；
4. **留痕可查**：降级行数写进 Outbox 事件说明（`markSent` 落 `last_error`），运维页「最近结果」直接能看到「批次降级 N 行」。

### 非目标（明确不做）

- **不做 MES ↔ ERP 批次主数据同步**（领料时就能选到 ERP 的真实批次、批次档案双向对齐）——那是另一期（记为 M112 候选），本期只解决「已经错了的单据怎么落地」；
- **不动历史流水**：`inv_transaction` 里已有的 37 条 `DEFAULT` 不追改（M40/M41 的记账白名单已按现状算过账，改流水会让总账对不上）；
- **不做实物批次调整**：降级只解决账面出库，现场实物批次仍需仓库自行对齐（这一点必须在文档和页面提示里说清，不能让人误以为「系统说 DEFAULT 就是 DEFAULT 的货」）；
- **不改 ERP 代码**：ERP 已具备「未指定批次跨批分配 + 返回实际批次」的能力，本期零改动。

## 3. 关键设计

### 3.1 降级判据（五个条件同时满足才降级）

| # | 条件 | 理由 |
|---|---|---|
| 1 | 配置 `yichen.mes.erp.issue-batch-fallback = true`（默认 true） | 保留一把关掉的开关 |
| 2 | 本次请求**带了** `batchNo` | 本来就没批次时，再降级等于重发同一个请求 |
| 3 | 本次请求**没有** `serialNos` | 序列号是实物唯一标识，换批会让「号」与「批」张冠李戴，必须人工处理 |
| 4 | ERP 返回错误码 `30001`（`STOCK_NOT_ENOUGH`） | 其它错误（401、签名、参数、网络超时）降级没有意义 |
| 5 | 尚未降级过 | 每行最多降一次，不递归 |

**判据必须用错误码，不能用 `retryable`**：`30001` 在客户端被归为「可重试」（真机上 6 条死信 `retry_count = 5` 就是证据），而 401/签名错误是不可重试——两者语义不同，「是否可重试」与「是否值得换一种方式再试」是两件事。

### 3.2 降级请求长什么样

- `batchNo = null`（关键：空批次才触发 ERP 的跨批分配）；
- `strategy = FIFO`（显式写死，不跟随物料配置，避免 FEFO 下挑到过期批次引发新问题）；
- **幂等键不变**（仍是 `MR:单号:行号`）：第一次请求已被 ERP 拒绝、库存未动，同键重发安全；若第一次其实是「超时但成功」，同键会被 ERP 幂等拦下（`idempotent = true`），不会重复扣减；
- 其余字段（物料、仓库、数量、externalNo、remark）与第一次完全一致，只在 `remark` 末尾追加「批次降级」。

### 3.3 回写规则

降级成功后（且 `batchNos` 非空）：

1. `wo_material_issue_line.batch_no = batchNos`（跨批时是逗号串，ERP 侧同语义：`sales_delivery_item.batch_no` 也是拼接串）；
2. `wo_material_issue_line.batch_id = null`——跨批没有「单一批次档案」，**必须显式 `set null`**（`updateById` 会跳过 null，AGENTS 坑 16）；
3. `remark` 追加 `[M111] 批次按 ERP 校准：<原 MES 批次> → <ERP 批次>`，超过 500 字符截断；
4. 长度防线：`batch_no` 是 `varchar(64)`，拼接串超出时截断到 64 并在 `remark` 里保留完整值（否则会 insert 报错、整个事件重试到 DEAD）；
5. `batchNos` 为空时**不回写**（ERP 幂等命中时返回的是缓存响应，正常会带批次；这条只是防御——回写空值会把已有批次抹掉）；
6. `remark` 追加要**幂等**：事件重试时同一行会再走一次降级回写，`appendRemark` 必须在 SQL 里判「已含 `[M111]` 就不再追加」（`CASE WHEN remark LIKE '%[M111]%' ...`），否则重试 5 次会攒出 5 段重复文本把 500 字符撑满。

### 3.4 失败语义

降级后再失败 → 抛**新错误**，但消息里带上原批次错误：

```
跨 2 个批次可用 34，需要 80（原批次 MAT-001-20261216-9001 可用 0）
```

这样一眼能分辨两种情形：
- 「全仓也不够」→ 真的没货，要找采购/生产；
- 只有「原批次可用 0」→ 历史数据问题，重推即可（本期修的就是它）。

### 3.5 留痕

`MaterialIssueHandler.handle()` 的返回值会被 `OutboxDispatcher.markSent()` 写进 `sys_outbox.last_error`：

- 无降级：`bizNos=[...]`（现状）；
- 有降级：`bizNos=[...]（批次降级 5 行，已回写 ERP 批次）`。

运维页「最近结果」列直接可见，M110 加的样本视图（`samples.lastError`）也能带出来。

## 4. 改动清单（按模块）

| 模块 | 文件 | 改动 |
|---|---|---|
| `openapi` | `config/ErpIntegrationProperties` | 新增 `issueBatchFallback`（默认 true） |
| `openapi` | `outbox/MaterialIssueHandler` | 抽 `pushLine(...)`：首次带批次 → 失败按 §3.1 判据降级一次 → 成功回写；失败消息按 §3.4 组合 |
| `execution` | `service/MaterialCostRecorder` | 新增 `recordIssuedBatch(lineId, batchNos, mesBatchNo)`（含截断与 remark 追加） |
| `execution` | `mapper/MaterialIssueLineMapper` | 新增 `setBatch`、`appendRemark` 两个 `@Update`（**注意坑 163：SQL 里判不等用 `!=`，不要写 `<>`**） |
| `admin` | `application.yml` | `issue-batch-fallback: ${YICHEN_MES_ERP_ISSUE_BATCH_FALLBACK:true}` |
| 文档 | `docs/DEPLOYMENT.md` §0.2 | 配置清单加一行（缺省 = true 时会发生什么） |
| 前端 | —— | **零改动**（运维页 `last_error` 已有展示；领料单明细页本来就显示 `batch_no`，会自然显示回写后的值） |

## 5. 测试（新类 `IssueBatchFallbackTest`，11 例）

沿用 `CostGapRepushTest` 的 `@TestConfiguration Stub` 范式（`@Primary` 覆盖 `ErpOpenApiClient`，不用 Mockito，AGENTS 坑 26），**且必须 `TenantContext.setTenantId(1L)`**（AGENTS 坑 166）。

1. `batchMismatchFallsBackToFifo`：带 MES 批次 → ERP 返回 30001 → 第二次请求 `batchNo` 为 null 且 `strategy=FIFO`；
2. `fallbackWritesErpBatch`：成功后 `batch_no` 变成 ERP 的 `batchNos`；
3. `fallbackClearsBatchId`：`batch_id` 被清空（显式 set null）；
4. `fallbackKeepsIdempotencyKey`：两次请求幂等键相同；
5. `fallbackAppendsRemark`：`remark` 含「原批次 → ERP 批次」；
6. `noBatchFromStartDoesNotFallback`：本来没批次 → 只调用一次，不降级；
7. `serialLineDoesNotFallback`：带 `serialNos` → 只调用一次，直接失败；
8. `otherErrorCodeDoesNotFallback`：返回 401 → 不降级；
9. `fallbackDisabledByConfig`：开关 false → 不降级；
10. `fallbackFailureMessageKeepsOriginal`：降级后仍不足 → 消息同时含「跨 2 个批次可用 34」与「原批次 … 可用 0」；
11. `remarkAppendIsIdempotent`：连续两次走降级回写，`remark` 里 `[M111]` 只出现一次。

反向验证（两条，必须能红）：
- 把判据里的 `code == 30001` 改成恒 true → 第 6、8 例红；
- 去掉 `batch_id` 的显式 `set null` → 第 3 例红。

## 6. 真机验收（`yichen_mes`，tenant 1）

1. 重打 MES jar（ERP 不动，先 ERP 后 MES 的规矩只在本期改了 ERP 时才需要）；
2. 重启后 `psql` 记录基线：`MATERIAL_ISSUED` DEAD 6 条 / M107 台账缺口 7 行 / `SUM(issued_cost_amount)`；
3. 运维页点「一键重推死信（6）」：
   - 期望 `dispatched ≥ 5`、`stillFailed ≤ 2`；
   - 结果条样本里 MAT-001 那条的原因变成「跨 2 个批次可用 34，需要 80」；
4. 核对 MES：`SELECT batch_no, issued_cost_amount FROM wo_material_issue_line WHERE doc_no IN (...)` —— MAT-002 的 5 行 `batch_no` 变成 `DEFAULT` / `C-…` 拼接串、`issued_cost_amount > 0`；
5. 核对 ERP：`SELECT batch_no, quantity FROM inv_stock WHERE warehouse_id=2132785395342073858 AND material_id=2128703411653185538` —— MAT-002 减少 95；
6. 核对台账：M107「领料成本缺口」页缺口行数下降（从 7 行降到 2 行左右）、`gapQty` 同步下降；
7. `sys_outbox.last_error` 里能看到「批次降级 5 行」。

**验收的硬指标**：MAT-002 那 95 件必须真的变成「已出库 + 有成本 + 批次是 ERP 的」，而不只是「事件变 SENT」。

## 7. 浏览器回归（`e2e/m111-issue-batch-fallback.mjs`）

1. 事件投递页：重推后结果条 `stillFailed` 比之前小、样本里的原因含「跨 2 个批次可用」；
2. 事件投递页：某条 `MATERIAL_ISSUED` 事件的「最近结果」列含「批次降级」；
3. 领料成本缺口页：缺口行数下降、缺口数量下降；
4. 领料单明细（`execution/material-issues`）：受影响单据的批次列显示 ERP 批次（不再出现 `-9001`）；
5. 零 pageerror / 零 `code ≠ 0`。

反向验证：把 `MaterialIssueHandler` 的降级分支注释掉 → 第 1、3、4 项必须红。

## 8. 已知风险与不做的理由

- **风险：降级把「批次管理」变成「有啥出啥」**。这是刻意的取舍——ERP 侧本来就有 `DEFAULT` 兜底桶，且历史 37 条流水已经是这个形态；相比之下「单据永远出不去、成本永远回不来」更糟。开关可关。
- **风险：MES 记账批次 ≠ 实物批次**。用 `remark` + 事件说明留痕，并在 M112（批次主数据同步）里彻底解决；本期不假装一致。
- **不做「自动补库存 / 自动建批次」**：那会在 ERP 无中生有地造出库存，比报错危险得多。

## 9. 实施顺序

1. 本文档确认；
2. `ErpIntegrationProperties` + `application.yml` + `DEPLOYMENT.md`（开关与可发现性）；
3. `MaterialIssueLineMapper.setBatch/appendRemark` + `MaterialCostRecorder.recordIssuedBatch`；
4. `MaterialIssueHandler` 降级分支（§3.1~3.5）；
5. `IssueBatchFallbackTest` 11 例 + 三条反向验证 + 回归 `MaterialCostGapTest` / `CostGapRepushTest` / `OutboxDispatchTest`；
6. 重打 jar → 真机验收（§6）；
7. `e2e/m111-issue-batch-fallback.mjs` + 反向验证；
8. `AGENTS.md` 新增章节与坑、`docs/DEPLOYMENT.md` 同步 → 提交推送 → 查 CI。

## 10. 实测记录（2026-12-27，真机 `yichen_mes` / `yichen_erp`，tenant 1）

### 10.1 重推结果

`POST /api/v1/execution/outbox/repush {}` → `matched 6 / reset 6 / dispatched 5 / stillDead 0 / stillFailed 1`。

唯一失败的是 `MB202612170002`，原因已变成设计想要的形态（不再是「请指定批次出库」）：

```
[M111] 批次降级后仍失败（原批次 MAT-001-20261216-9001 为 MES 自造、ERP 无此批次桶）：
ERP 业务错误：库存不足：跨 1 个批次可用 14，需要 80；
降级前错误：ERP 业务错误：库存不足：可用 0，需要 80（同一物料其它批次尚有可用量：批次 C-2128703411397332993-20261226-0001 14，请指定批次出库）
```

**可用量为什么是 14 而不是设计时的 34**：降级出库本身就是消耗，MAT-001 先出了 `MB202612160007` 的 20 件（DEFAULT 16 + C-… 4），剩 14；再要 80 确实不够。这反过来证明降级真的扣了库存，不是「改了状态」。

### 10.2 5 行回写（原 7 行里能自愈的）

| 单据 | 行 | 原批次（MES 自造） | 回写后批次 | batch_id | 成本 |
|------|----|--------------------|-----------|----------|------|
| MB202612160007 | 1 | MAT-001-20261216-9001 | `DEFAULT,C-2128703411397332993-20261226-0001` | NULL | 1175.7120 |
| MB202612160008 | 1 | MAT-002-20261216-9001 | `DEFAULT` | NULL | 56.0810 |
| MB202612170001 | 1 | MAT-002-20261216-9001 | `DEFAULT` | NULL | 28.0405 |
| MB202612170003 | 1 | MAT-002-20261216-9001 | `DEFAULT` | NULL | 112.1620 |
| MB202612170004 | 1 | MAT-002-20261216-9001 | `DEFAULT` | NULL | 56.0810 |
| MB202612170002 | 1、2 | 未动 | 未动 | 未动 | 0（事件失败在行 1，行 2 没推） |

`remark` 全部留下 `[M111] 批次按 ERP 校准：<原> → <ERP>`。

### 10.3 ERP 侧交叉核对（批次串必须与真实扣减一致）

- `MAT-001`（2128703411397332993）：出 20 = `DEFAULT` 16 件（1155.7120）+ `C-…20261226-0001` 4 件（20.0000），合计 **1175.7120**，与 MES 行成本**一分不差**；该批 `DEFAULT` 归零、`C-…` 由 18 降为 14。回写的批次串 `DEFAULT,C-…` 正是这个顺序。
- `MAT-002`（2128703411653185538）：出 45 = 10 + 5 + 20 + 10，全部 `DEFAULT`（138 → 93）；`C-…` 19 未动。回写的批次串就是 `DEFAULT`。

这条是最硬的验收证据：**MES 记的批次串 = ERP 实际扣减的批次桶，金额也逐笔对得上**。

### 10.4 测试与回归

- `IssueBatchFallbackTest` 11 例全绿；
- 反向验证三条，各自只红预期的那一例：错误码判据改成恒 `true` → `otherErrorCodeDoesNotFallback` 红；去掉「本次带了批次」判据 → `noBatchFromStartDoesNotFallback` 红；`setBatch` 去掉 `batch_id = NULL` → `fallbackClearsBatchId` 红；
- 回归：`MaterialCostTest`(5) / `MaterialCostGapTest`(13) / `CostGapRepushTest`(10) / `OutboxDispatchTest`(9) / `OutboxDeadLetterTest`(9)，合计 46 例全绿；
- e2e `m111-issue-batch-fallback.mjs` 7 项全绿；反向（把 `M111_MES_BATCH` 设成 `DEFAULT`，即「断言一个实际存在的值不应出现」）红 1 项。

### 10.5 仍然存在的 2 行缺口

`MB202612170002` 行 1（MAT-001 80 件）与行 2（MAT-002 50 件）仍是成本 0：前者的真实约束是**全仓只有 14 件**，属于「真没货」，不是本期能修的问题——要么补料，要么作废重开。行 2 因为同一事件先撞行 1 而没被推送，补料后重推会一起走。
