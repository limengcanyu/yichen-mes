# 领料退料 / 红冲设计（MES 二期）

## 1. 背景与取舍

M7-B 打通了「领料单 → 发料 → 扣批次 → 推 ERP 出库」，但发错料、工单取消、数量录错之后没有任何回退手段：`wo_material_issue` 的 `REVERSED` 状态一直留位没用，ERP 那边的库存也回不来。

**这轮做整单红冲（reverse），不做部分退料单。** 理由：

- 部分退料需要新的单据类型（退料单头行、退料原因、审批），而当前最痛的是"整张发错了"；
- 整单红冲语义干净：红冲后单据终态、批次回补、ERP 反向入库，与出库事件一一对应；
- 部分退料留到 BOM 落地后一起做（那时才有"批领批退"的真实需求）。

## 2. 状态与数据

| 对象 | 现状 | 本次变化 |
|------|------|----------|
| `wo_material_issue.status` | DRAFT → ISSUED / CANCELED | 增加 `ISSUED → REVERSED` |
| `wo_material_issue_line.status` | DRAFT / ISSUED / CANCELED | 增加 `REVERSED` |
| `sys_batch.status` | CONSUMED 是终态 | 允许 `CONSUMED → AVAILABLE`（红冲回补后批次可用） |
| `wo_material_issue` 表 | 无红冲痕迹字段 | V14 增 `reverse_time`、`reversed_by` |

批次回补规则：

- `AVAILABLE` / `LOCKED`：直接加回 `remaining_qty`，状态不变；
- `CONSUMED`：加回数量，状态回到 `AVAILABLE`（否则数量不为 0 却是终态，后续无法再投料）；
- `EXPIRED`：加回数量但**保持 EXPIRED**——账实要回补，但过期料不能再用，避免红冲把过期批次"洗白"。

谱系：每次回补写一条 `genealogy_edge`，`edge_type = RETURN`，便于追溯"这批料发出去又退回来"。

## 3. 接口

| 方法 | 路径 | 权限 | 说明 |
|------|------|------|------|
| POST | `/api/v1/execution/issues/{id}/reverse` | `exe:material:issue` | 红冲已发料单 |

规则：

1. 只有 `ISSUED` 可红冲；`DRAFT`/`CANCELED`/已 `REVERSED` 一律 `30025 MATERIAL_ISSUE_STATUS_ERROR`；
2. 红冲 = 状态迁移 + 批次回补 + 谱系 + 写 Outbox，**同一本地事务**，任一行失败整单回滚；
3. 红冲后不可再编辑/发料（`assertDraft` 天然拦截）。

## 4. ERP 回写

新增 Outbox 主题 `MATERIAL_RETURNED`，载荷与 `MATERIAL_ISSUED` 同构（`issueDocNo / workOrderDocNo / lines[lineNo, materialId, quantity, batchNo]`），处理器 `MaterialReturnHandler`：

- 逐行推 ERP `POST /api/v1/open/v1/inventory/inbound`（反向入库）；
- 幂等键 `MR:<单号>:<行号>:RET`（与出库键区分，重投不会互相顶掉）；
- `externalNo` 仍用领料单号，ERP 流水 `biz_no` 可双向反查；
- **不传 price**：MES 不知道 ERP 成本。ERP 侧 `inventory/inbound` 的语义改为"未传价格则沿用该物料在该仓库的当前结存成本"，避免按 0 入账稀释移动加权成本（这是本次唯一改动 ERP 的地方，向后兼容：显式传价仍按传入价）。
- 仓库沿用 `yichen.mes.erp.default-issue-warehouse-id`（从哪个仓出就从哪个仓回）。

## 5. 前端

「领料发料」列表 `ISSUED` 行增加「红冲」按钮：二次确认文案写清"将回补批次并推送 ERP 反向入库"，成功后刷新列表；状态标签补 `REVERSED`（红冲）。

## 6. 测试与验收

服务层用例（扩展 `MaterialIssueFlowTest`）：

1. 红冲成功：单据 `REVERSED`、行 `REVERSED`、批次剩余量从 42 → 50、谱系新增一条 `RETURN` 边、Outbox 主题 `MATERIAL_RETURNED` 且载荷行数/数量正确；
2. 批次被发空的场景：CONSUMED 批次红冲后回到 `AVAILABLE` 且数量复原；
3. 非法状态：草稿红冲、重复红冲均 `30025`，批次不再变化；
4. 红冲后不可再发料。

真机验收：起 ERP(18080)+MES(18081)，用真实批次走「建单→发料→红冲」，核对 ERP 库存回到发料前、ERP 流水多一条 `MES_IN`（`biz_no` = MR 单号）、Outbox 事件 `SENT`、谱系有 `RETURN` 边；浏览器点一次「红冲」按钮验证闭环。

## 7. 真机验收（2026-12-15）

两套栈实跑：ERP 18080 + MES 18081，原料仓 `WH-MES-RAW`（成本 10）、物料 `2132780654155288577`、批次 `ACC-M12-20261215-0001`（20）。

| 步骤 | 结果 |
|------|------|
| 发料 5 | MES 批次 20→15；ERP 库存 70→65；`MATERIAL_ISSUED` 投递 `SENT`（`MO20261215-008`） |
| 红冲 MR202612150009 | 单据 `REVERSED` + `reverse_time`；批次回到 20 / `AVAILABLE`；谱系 `CONSUME 5` → `RETURN 5`；`MATERIAL_RETURNED` `SENT`（`MI20261215-004`）；ERP 65→70，`cost_price` 仍 10（未传 price 未稀释成本） |
| 重复红冲 | HTTP `30025 领料单 MR202612150009 当前状态 REVERSED，只有已发料才能红冲` |
| 浏览器 | Playwright 13 条断言全绿：筛选含「已红冲」、ISSUED 行有红冲按钮、确认框文案、成功提示、行状态变「已红冲」、按钮消失、取消无副作用、无 pageerror |

回归中修掉一个真实缺陷：`act()` 里 `ElMessageBox.confirm` 在 try 之外，点「取消」会 reject 成 unhandledrejection（pageerror），已改为 `try/catch return`。
