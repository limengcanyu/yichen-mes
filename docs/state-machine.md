# 状态机

> 易宸 MES 核心状态流转定义。所有状态迁移以代码中的白名单为准，文档与代码不一致时以代码为准，并立即修正文档。
> 领域实体字段定义见 [领域模型](domain-model.md)。

## 通用规则

1. 未列入白名单的迁移一律抛 `IllegalStateTransitionException`；
2. 每次迁移前先查询当前状态，再判断是否可迁移；重复请求按幂等返回当前状态；
3. 状态变更与业务数据写入必须在同一数据库事务内；
4. 跨系统通知（如完工回写 ERP）通过 Outbox 保证最终一致，不在主事务内直接调用外部接口；
5. 所有迁移写 `OperationLog`（操作人、时间、来源状态、目标状态、原因码）。

---

## WorkOrder 工单

### 状态迁移表

| 当前状态 | 目标状态 | 触发 | 守卫条件 |
|---|---|---|---|
| `CREATED` | `SCHEDULED` | 排程/派工 | 工艺路线有效、计划数量 > 0 |
| `CREATED` | `CANCELED` | 取消工单 | 未派工 |
| `SCHEDULED` | `RELEASED` | 下达车间 | 物料齐套（或缺料已审批）、设备可用 |
| `SCHEDULED` | `CANCELED` | 取消 | 无已开工工序 |
| `RELEASED` | `IN_PROGRESS` | 首道工序开工 | 派工已完成 |
| `RELEASED` | `ON_HOLD` | 异常挂起 | 异常事件已登记 |
| `IN_PROGRESS` | `IN_PROGRESS` | 工序报工 | 报工数量校验通过 |
| `IN_PROGRESS` | `ON_HOLD` | 异常挂起 | 异常事件已登记 |
| `IN_PROGRESS` | `COMPLETED` | 完工确认 | 所有工序 `COMPLETED`、关键工序检验合格 |
| `ON_HOLD` | `IN_PROGRESS` | 异常解除恢复 | 异常事件 `CLOSED` |
| `ON_HOLD` | `CANCELED` | 终止 | 已审批 |
| `COMPLETED` | `CLOSED` | 入库并关闭 | 成品入库完成、谱系生成 |
| `COMPLETED` | `REOPENED` | 返工重开 | 需审批，记录原因 |
| `REOPENED` | `IN_PROGRESS` | 重新执行 | 返工工序已生成 |
| `CANCELED` | — | 终态 | |
| `CLOSED` | — | 终态 | |

终态：`CANCELED`、`CLOSED`。

```
CREATED ─┬─→ SCHEDULED ─┬─→ RELEASED ─┬─→ IN_PROGRESS ─┬─→ COMPLETED ─┬─→ CLOSED
         │              │             │               │              └─→ REOPENED ─→ IN_PROGRESS
         │              │             │               └─→ ON_HOLD ←────┐
         │              │             └─→ ON_HOLD ─────────────────────┤
         │              └─→ CANCELED                                   │
         └─→ CANCELED                                     ON_HOLD ──→ IN_PROGRESS / CANCELED
```

### 守卫条件详解

- **物料齐套**：下达前按 BOM 算需求（与领料建议同源），比对 ERP 实时结存；任一物料 `shortage>0` 即不齐套，`release` 抛 `30032 MATERIAL_SHORTAGE`。ERP 不可用（结存 null）**不视为缺料**，只计入 `unknownCount` 由人判断。
- **强制下达**：缺料仍要投产时走 `release(id, force=true)`，必须同时生成 `MATERIAL_SHORTAGE / OPEN` 异常事件留痕（描述带缺料摘要），供后续补料跟踪与关闭。
- **关键工序检验**：`isKeyOperation=true` 且 `inspectionRequired=true` 的工序，其检验单必须为 `PASS` 或 `CONCESSION`（有审批）。
- **完工**：累计合格数 + 报废数 ≥ 计划数，或已审批的提前完工。

---

## OperationTask 工序任务

| 当前状态 | 目标状态 | 触发 | 守卫条件 |
|---|---|---|---|
| `PENDING` | `DISPATCHED` | 派工 | 前序工序 `COMPLETED`、工位/设备可用 |
| `DISPATCHED` | `IN_PROGRESS` | 开工扫码 | 人员资质匹配、物料扫码绑定完成 |
| `IN_PROGRESS` | `PAUSED` | 暂停 | 原因码必填 |
| `PAUSED` | `IN_PROGRESS` | 恢复 | 异常已处理 |
| `IN_PROGRESS` | `COMPLETED` | 工序完工 | 合格数已报、必检项通过 |
| `IN_PROGRESS` | `SKIPPED` | 跳过 | 需审批，仅允许非关键工序 |
| `DISPATCHED` | `CANCELED` | 取消派工 | 未开工 |

终态：`COMPLETED`、`SKIPPED`、`CANCELED`。

---

## WorkReport 报工

| 当前状态 | 目标状态 | 触发 | 守卫条件 |
|---|---|---|---|
| `DRAFT` | `CONFIRMED` | 班组长确认 | 数量 ≤ 剩余可报数、工时 ≥ 0 |
| `CONFIRMED` | `REVERSED` | 冲销 | 需审批，生成冲销流水，不可直接删除 |

终态：`CONFIRMED`、`REVERSED`。

**幂等**：报工提交以 `operationTaskId + idempotencyKey` 唯一，重复提交返回原报工单。

---

## InspectionOrder 检验单

| 当前状态 | 目标状态 | 触发 | 守卫条件 |
|---|---|---|---|
| `CREATED` | `IN_PROGRESS` | 开始检验 | 抽样数已确定、检验员已分配 |
| `IN_PROGRESS` | `COMPLETED` | 检验判定 | 所有检验项已记录，`result` 已判定 |
| `COMPLETED` | `CONFIRMED` | 审核确认 | 审核人与检验人不可为同一人（关键检验） |
| `CONFIRMED` | `REINSPECTING` | 发起复检 | 仅 `FAIL` / `CONCESSION` 可复检 |
| `REINSPECTING` | `CONFIRMED` | 复检完成 | 新检验单已确认 |

终态：`CONFIRMED`（无复检时）。

**判定规则**：任一检验项 `NG` → `result=FAIL`；全部 `OK` → `PASS`；`CONCESSION` 需审批人且记录原因。

---

## NCR 不合格品

| 当前状态 | 目标状态 | 触发 | 守卫条件 |
|---|---|---|---|
| `OPEN` | `REVIEWING` | 提交评审 | 缺陷代码、数量已填 |
| `REVIEWING` | `PROCESSING` | 评审通过 | 处置方式已定、评审人已签 |
| `REVIEWING` | `OPEN` | 退回补充 | 评审意见必填 |
| `PROCESSING` | `CLOSED` | 处置完成 | 返工品已复检合格 / 报废已入账 |
| `PROCESSING` | `CLOSED` | 让步接收 | 客户/质量审批已记录 |

终态：`CLOSED`。

**返工闭环**：`disposition=REWORK` 时，`CLOSED` 前必须存在关联的复检检验单且 `PASS`。

---

## ExceptionEvent 异常事件

| 当前状态 | 目标状态 | 触发 |
|---|---|---|
| `OPEN` | `PROCESSING` | 责任人接单 |
| `PROCESSING` | `CLOSED` | 处理完成，记录结果与影响 |
| `OPEN` / `PROCESSING` | `ESCALATED` | 超时升级 |

终态：`CLOSED`。

---

## Batch 批次

| 当前状态 | 目标状态 | 触发 | 守卫条件 |
|---|---|---|---|
| `AVAILABLE` | `LOCKED` | 齐套锁定 | 数量充足 |
| `LOCKED` | `AVAILABLE` | 解锁 | 工单取消/异常 |
| `LOCKED` | `CONSUMED` | 投料/报工消耗 | 消耗数 ≤ 锁定数 |
| `AVAILABLE` | `EXPIRED` | 过期 | 超过有效期 |
| `CONSUMED` | `AVAILABLE` | 领料红冲回补 | 回补后数量 > 0；EXPIRED 只回补数量不改状态 |

终态：`EXPIRED`；`CONSUMED` 仅能经红冲回到 `AVAILABLE`。

---

## MaterialIssue 领料发料单

| 当前状态 | 目标状态 | 触发 | 守卫条件 |
|---|---|---|---|
| `DRAFT` | `ISSUED` | 发料确认 | 有明细行；实发 ≤ 需求；同工单同物料累计发放 ≤ 累计需求；绑定批次时批次属该物料且数量充足 |
| `DRAFT` | `CANCELED` | 取消 | 无 |
| `ISSUED` | `REVERSED` | 红冲（退料） | 有明细行；逐行回补批次 + 写 `RETURN` 谱系边 + 写 `MATERIAL_RETURNED` 事件 |

终态：`REVERSED`、`CANCELED`。发料确认 = 状态迁移 + 逐行扣批次（写谱系边）+ 写 `MATERIAL_ISSUED` 事件；红冲与之对称：状态迁移 + 逐行回补批次（写 `RETURN` 边）+ 写 `MATERIAL_RETURNED` 事件，均同一本地事务，任一行失败整单回滚。

---

## 跨聚合联动

| 触发事件 | 联动 | 一致性 |
|---|---|---|
| 工序任务 `COMPLETED` | 生成谱系边、更新工单进度 | 本地事务 |
| 工单 `COMPLETED` | 生成成品批次、触发入库 Outbox 事件 | 本地事务 + Outbox |
| 领料单 `ISSUED` | 扣减来料批次、写谱系边、触发出库 Outbox 事件 | 本地事务 + Outbox |
| 领料单 `REVERSED` | 回补来料批次、写 RETURN 谱系边、触发退料入库 Outbox 事件 | 本地事务 + Outbox |
| 检验单 `CONFIRMED` 且 `FAIL` | 自动创建 NCR | 本地事务 |
| NCR `CLOSED` 且 `REWORK` | 生成返工工序任务 | 本地事务 |
| 入库 Outbox 事件 | 回写 ERP 库存 | 最终一致，失败重试 + 告警 |
