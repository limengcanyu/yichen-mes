# M122 发料死信差额收敛：本地红冲（不推 ERP）+ 死信台账撤销入口

> 目标：把 M119 遗留的「MES 说已发、ERP 从未记账」的 17 件差额收敛掉，且**不允许**再往 ERP 推一笔它没收到过的退货。
> 范围严格限定「发料」这一类死信；倒冲批次缺失（`MB202612170002`）不在本期（§9）。

## 1. 现状与真机证据（动手前已核实）

真机 `sys_outbox` 现存死信 3 条：

| doc_no | topic | send_status | last_error（截断） |
|---|---|---|---|
| `MR202612290002` | `MATERIAL_ISSUED` | DEAD | 发料数量超过应发数量（物料 MAT-002 包装纸箱 还可发 6） |
| `MR202612290003` | `MATERIAL_ISSUED` | DEAD | 同上（还可发 6） |
| `MB202612170002` | `MATERIAL_ISSUED` | DEAD | 批次降级后仍失败（原批次 `MAT-001-20261216-9001` 为 MES 自造、ERP 无此批次桶）：库存不足 可用 14 需要 80 |

两张委外单的事实（`wo_material_issue` / `wo_material_issue_line`）：

- 都是 `issue_scene=SUBCONTRACT`、`subcontract_no=SC202612-010`、`status=ISSUED`、**`batch_id` 为空**；
- `MR202612290002`：`MAT-002` **7** 件；`MR202612290003`：`MAT-002` **10** 件 —— 合计 **17 件**。

ERP 侧 `SC202612-010` 的组件账：`issued_component_amount = 56.0810`（= 10 件 × 5.6081）、`received_qty = 10`、`received_component_amount = 56.0810`，即**这张委外单的料已经由另一张领料单发满并全部收货**。所以 ERP 拒的不是「id 认不出」，而是**真的超发**（`还可发 6`）——这两张 MES 单在业务上是重复发料。

MES 侧码事实（决定收敛方式的三条）：

1. **委外发料没有批次 → MES 不扣库存**：`MaterialIssueServiceImpl.issue` 只有在 `line.batchId != null && serialNos 为空` 时才调 `consumePort.consumeForIssue(...)`；这两行 `batch_no` / `batch_id` 全空，`tr_batch` 里也没有它们的流水。也就是说这 17 件**在 MES 的批次账上从未被扣过**，要还原的只是「单据已发 + 已发数量」这一层口径。
2. **整单红冲会推 `MATERIAL_RETURNED`**：`reverse(id)` 末尾 `writeOutbox(header, lines, TOPIC_MATERIAL_RETURNED)`，而 `writeOutbox` 会写 `scene` / `subcontractNo`（M121 刚加的分流字段）。这意味着委外场景红冲会被路由到 ERP `…/subcontracts/{bizNo}/returns`，ERP 按 `returnable = issued − consumed − returned = 10 − 10 − 0 = 0` 再次拒绝 → **DEAD 换一条新的，差额没消、还多一条死信**。
3. **成本缺口台账按 `h.status = 'ISSUED'` 过滤**（`MaterialCostGapQueryMapper.GAP_WHERE`），红冲成 `REVERSED` 后这些行自动退出台账；M106 对账看板同理（只比「已发」与 ERP 流水）。**这正是我们要的效果**：撤销后差额自然归零，不需要手工改台账。

## 2. 关键冲突

- **「红冲」在本系统一直是「通知 ERP 一起冲」**，而这里要的是「ERP 从来不知道，所以别通知它」。同一个动作两种语义，必须靠证据区分，不能靠人记。
- **判据只能来自 outbox**：领料单表没有 `erp_issue_no`，`send_status = SENT` 是「ERP 真的接单了」的唯一本地证据。
- **死信台账（M110）目前只有「重推」，没有「放弃」**：超发的单重推一万次也还是超发，必须有一条「承认它是错单、本地撤掉、事件归档」的出口。

## 3. 决策

- **D1 判据：`reverse(id)` 自己判断要不要通知 ERP。** 取 `sys_outbox` 中 `doc_no = 本单号 AND topic = 'MATERIAL_ISSUED'` 的**最新一条**（`ORDER BY id DESC LIMIT 1`）：
  - `send_status = 'SENT'` → ERP 已记账 → **老行为不变**（红冲 + 推 `MATERIAL_RETURNED`）；
  - 其余（`NEW` / `FAILED` / `DEAD` / 查不到）→ ERP 未记账 → **只本地红冲，不写 outbox**，并在 `reverse` 的返回里标 `erpNotified=false`、原因写「原发料未过账，仅本地红冲」。
  - 为什么不用「领料单加 `erp_issue_no`」：那要改 handler 回写 + 加迁移，而当前判据已足够（见 §3 D1 的边界）；等 M123 做对账时再补权威字段。
- **D2 新端点走运维侧，不挂业务页。** `POST /api/v1/execution/outbox/{id}/revoke-local`：仅 `topic='MATERIAL_ISSUED'` 且 `send_status ∈ {NEW, FAILED, DEAD}` 可调；行为 = 以 payload 里的 `issueDocNo` 找到领料单 → 调 `reverseLocal(issueId, reason)` → 成功后把该 outbox 行置 **`IGNORED`**，`last_error` 保留原错误 + 追加「已本地撤销」，`remark` 记操作人和原因。
  - 放在死信台账而不是领料单页：这是差错处理动作，业务页上点「红冲」应该永远等于「通知 ERP」。
- **D3 `IGNORED` 是第五态，只做归档。** 调度器只捞 `NEW` / `FAILED`（现状不动）；`summary()` 的「待处理」不含它，另给一个 `ignored` 计数；`repush` 的 DEAD 选集也不含它。前端状态字典 + 筛选下拉各加一项。
- **D4 撤销只放开 `MATERIAL_ISSUED`。** `MATERIAL_RETURNED`（退货/红冲失败）与 `WO_COMPLETED`（完工入库失败）撤销语义完全不同——退货失败要「撤回退货单」、完工失败要「撤回完工」，都得先设计补偿链。本期一律拒，报 `30048`（`OUTBOX_REVOKE_REJECTED`）并说明「该类事件暂不支持撤销」。
- **D5 红冲是普通业务动作，撤销是运维动作，两者入口分开**：业务页「红冲」按钮仍在（自动判定是否通知 ERP，见 D1）；死信台账的「撤销本地单据」是二次确认后的运维动作，且**只做一件事**：把错单撤掉、把那条死信归档。

## 4. 契约

### 4.1 `POST /api/v1/execution/outbox/{id}/revoke-local`

权限沿用 `exe:material:issue`（与死信台账同一页，避开 ERP 坑 49 的「新增菜单三处改」）。

body：`{reason}`（必填，≤200 字，落到 outbox `remark` 与领料单 `remark` 的追加行）

回：`{outboxId, issueDocNo, issueId, reversed:true, erpNotified:false, status:"IGNORED"}`

失败码：
- `10004` 事件不存在；
- `30048`（`OUTBOX_REVOKE_REJECTED`）topic 不是 `MATERIAL_ISSUED` / `send_status` 已是 `SENT` 或 `IGNORED`；
- `30002`（`MATERIAL_ISSUE_STATUS_ERROR`）领料单状态不是 `ISSUED`（已红冲过）；
- `30035`（`MATERIAL_RETURN_CONFLICT`）该单已有退料记录（与红冲同一守卫）；
- `30048` 事件载荷没有 `issueDocNo`、或按单号找不到领料单；
- `30035` 已有退料记录（与现有 `reverse` 的互斥规则一致）。

### 4.2 `reverse(id)` 返回值

`MaterialIssueService.reverse` 现返回 `void`，改为返回 `MaterialIssueReverseResult{reversed, erpNotified, reason}`；现有调用方（控制器）忽略新旧字段即可，不破坏契约。

## 5. 时序（撤销一条发料死信）

```
运维点「撤销本地单据」 → 二次确认
  → OutboxOpsService.revokeLocal(id)
      → 校验 topic / send_status / 领料单状态 / 无退料记录
      → MaterialIssueService.reverseLocal(issueId, reason)   [同一事务]
          → 行/单据置 REVERSED、写 reverse_time / reversed_by / remark
          → 不写 outbox（关键）
      → outbox.send_status = IGNORED、last_error 追加「已本地撤销：<reason>」
  → 页面刷新：死信列表该行变「已撤销」、待处理计数 -1
```

## 6. 三点待确认（**2026-12-30 用户回复「继续」= 全部采纳，已按此实现**）

1. **判据用 outbox 最新一条 `MATERIAL_ISSUED` 的 `send_status`**（D1），本期不加 `erp_issue_no` 列。代价：如果 ERP 真的收了但本地 outbox 状态被人工改坏（如 `repush` 中途 kill 留下的 `NEW`），撤销会误判成「ERP 没记账」。可接受，因为撤销前有二次确认 + 台账留痕。
2. **`IGNORED` 作为第五态**（D3），`summary` 单列 `ignored`、不计入待处理。另一种做法是把撤销后的事件直接 `deleted=true`，眼不见为净——不建议，死信是要留痕的。
3. **本期只撤 `MATERIAL_ISSUED`**（D4），`MB202612170002`（倒冲批次不存在，MAT-001 80 / MAT-002 50）不动，留 M123。

## 7. 迁移

**无 Flyway 迁移**：`sys_outbox.send_status` 是 `varchar(16)` 且无 CHECK 约束，`IGNORED`（7 字符）直接可用。MES 仍为 **V63**，ERP 不动（**V99**）。

## 8. 测试清单（`MaterialIssueReverseLocalTest`，新建）

| # | 用例 | 断言 |
|---|---|---|
| N1 | 发料 DEAD 后红冲 | 单据 `REVERSED`；**不产生** `MATERIAL_RETURNED` 事件（outbox 计数不变） |
| N2 | 发料 SENT 后红冲 | 仍产生 `MATERIAL_RETURNED`（老行为回归），`scene` / `subcontractNo` 保留 |
| N3 | 委外发料 DEAD 后红冲 | 不产生事件；不触发 M121 的 `SubcontractReturnablePort` 校验（不调 ERP） |
| N4 | 死信撤销入口 happy path | outbox `IGNORED`、`last_error` 含「已本地撤销」、`remark` 有原因；领料单 `REVERSED` |
| N5 | 撤销已 `SENT` 的事件 | `30048`「该事件已过账…」 |
| N6 | 撤销 `MATERIAL_RETURNED` 死信 | `30048`「主题 MATERIAL_RETURNED 暂不支持…」 |
| N7 | 撤销有退料记录的领料单 | `30035`（与 `reverse` 同口径） |
| N8 | 撤销后 `repush` | 不会把 `IGNORED` 重新捞回（选集只含 DEAD/FAILED） |
| N9 | 撤销后成本缺口台账 | 该领料行不再出现在缺口页（`status='ISSUED'` 过滤生效） |
| N10 | 撤销后对账看板 MES 侧 | 不再计入「MES 已发」（同 N9 口径） |

| N11 | 撤销后 M106 对账看板 | 该单判 `OK`、`eventStatus=IGNORED`、**不送 ERP 查流水**、不计入 `diffCount`（见 §11.2：第一版漏了这一层，真机把 2 条从 `EVENT_PENDING` 挪成了 `ERP_TX_MISSING`） |

反向验证实做（全部实红后恢复，无 `if (false)` 残留）：把 D1 的判据改成「永远通知 ERP」→ N1、N3 红；把撤销入口的 topic 校验改成 `if (false)` → N6 红；把 `repush` 选集加上 `IGNORED` → N8 红（`matched=1`）。

## 9. 不在本期

- **`MB202612170002`（倒冲批次不存在）**：这是「MES 自造批次号、ERP 无此桶」的另一类问题，撤销等于承认 80/50 件的倒冲全错；需要先判「这批料到底发了没有」，再决定是补建批次还是撤销。M123。
- **`erp_issue_no` 回写**（权威判据）：M123 与对账口径一起做。
- **退货 / 完工失败事件的撤销**：补偿链不同，M124 起另议。

## 10. 真机验收清单

1. 重打 MES jar（ERP 不动），重启，核对 Flyway 仍 `V63`。
2. 死信台账页看到 3 条 DEAD（`MR202612290002` / `-003` / `MB202612170002`），后者的「撤销本地单据」按钮不出现（topic 允许但会被 §4.1 的「领料单状态」或业务规则拦？——**按 D4 只放开 `MATERIAL_ISSUED`，MB 也是 `MATERIAL_ISSUED`，所以按钮会出现**；MB 的撤销留 M123，页面不做区分，真机只操作前两条）。
3. 撤销 `MR202612290002`：outbox 变 `IGNORED`、领料单 `REVERSED`、`tr_batch` 无变化（本来没扣）、缺口台账该行消失。
4. 撤销 `MR202612290003`：同上。**合计 17 件从「MES 已发」口径消失**。
5. M106 对账看板：两张单被判 `OK`（`eventStatus=IGNORED`），`diffCount 13→11`、`okCount 33→35`、`EVENT_PENDING 3→1`、`ERP_TX_MISSING` 维持 4；ERP `pur_subcontract` / `fin_voucher` / `inv_transaction` **一行都不变**（核对前后快照）。
6. 浏览器回归：死信台账「撤销本地单据」按钮 → 弹窗二次确认 → 状态列变「已撤销」、`summary.ignored=2`、死信计数 3→1；领料单页两张单变「已红冲」。

## 11. 实测结果（2026-12-30 真机）

### 11.1 撤销两条（`MR202612290002` 7 件 + `MR202612290003` 10 件 = 17 件 MAT-002）

| 项 | 撤销前 | 撤销后 |
|---|---|---|
| outbox（两行） | `DEAD` | `IGNORED`；`last_error` 保留原错并追加「已本地撤销：<原因>」；`remark=撤销本地单据：<原因>` |
| 领料单 | `ISSUED` / `reverse_time=null` | `REVERSED` + `reverse_time`；`remark` 追加「撤销：<原因>」 |
| 领料行 | `ISSUED` / 已发 7、10 | `REVERSED`（`returned_qty` 仍 0，本来没退过） |
| `MATERIAL_RETURNED` 事件 | — | **0 条**（关键：不再把「ERP 没收到过的料」退回去） |
| 成本缺口台账 | 各 1 行 | 各 0 行（`status='ISSUED'` 过滤自动退出） |
| ERP `inv_transaction` / `fin_voucher` | 607 / 632 | **607 / 632**（一分未动） |
| ERP `SC202612-010` 组件 | 56.0810 / 10 / 56.0810 | 不变 |

### 11.2 交付时补的缺陷：对账看板把 `IGNORED` 当成 `SENT`

第一次真机核对，`diffCount` 仍是 13 — `EVENT_PENDING` 3→1 的同时 `ERP_TX_MISSING` 4→**6**。根因是 `ErpReconcileService.worstEventStatus` 只认 `DEAD/FAILED/NEW`，其余一律返回 `SENT`，于是「没送 ERP」的两张单被送去查流水 → 查不到 → 判「事件已送达但 ERP 丢了流水」，页面读起来像「ERP 少记了两笔账」。

修法：`judge` 里在事件层之前加一支「事件全为 `IGNORED` → 单据已本地作废，不参与比对，判 `OK`」，`eventStatus` 如实显示 `IGNORED`；`sentDocNos` 仍只收全 `SENT` 的单（本来就不会送）。修后 `diffCount 13→11`、`okCount 33→35`，两条从「不一致」里彻底消失。`ErpReconcileTest.ignoredEventCountsAsOk` 锁这条（21 例）。

**教训**：给状态机加第五态时，凡「按 `send_status` 分支」的读口（调度器 / 重推选集 / summary / **对账看板**）都要逐个过一遍；`worstEventStatus` 这种「未知状态 fallback 成成功」的写法，加新态就会静默说谎。
