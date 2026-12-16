# 采购在途纳入净需求（M12-B）设计

> 承接 M12-A：页面已能看到「PR → PO → 入库进度」，但**净需求算法仍然只看结存**。结果是一个每天都会发生的真问题：MES 昨天推过请购单、ERP 今天已转成 PO，MES 今天再算一遍净需求，缺口还是那个数——**再点一次「生成请购单」就重复采购**。M11-D 的防呆只管「当天同一快照」，隔天挡不住。

## 1. 先纠正一个口径：不能把「已到货」加回库存

最初的想法是「采购到货回写 MES 齐套」。核对后不成立：**到货一旦入库，数量已经在 ERP 结存里**（`inv_stock`），MES 的缺口 = 需求 − 结存，再加一次「已到货」就是重复计算，会让缺口凭空变小、该买的料不买。

真正缺的是另一半：**已经下单但还没到货的部分**（SAP MD04 里的 open PO / open PR 收货行，Odoo 的 incoming shipment）。它不在结存里，却是确定的供给。所以本组件做的是「在途供给」，不是「到货回写」：

- 净需求 = `max(0, 未出库需求 − 结存 − 在途)`；
- 已到货不需要处理——入库后结存自己会变，下一轮计算自动收敛；
- 齐套校验（`/orders/{id}/shortage-check`）**保持只按结存判定**（保守：在途不等于到手，不能凭一张 PO 就放工单进车间）。

对标：SAP MRP 的 `firm receipt`（采购订单）+ `purchase requisition` 两类供给，默认都参与可用量计算；中小企业不配 MRP 组，把这两类合起来当「在途」最直观。

## 2. 口径定义

| 项 | 口径 |
|---|---|
| 在途-PO | `purchase_order.status = APPROVED` 且行 `quantity > received_qty` 的差额合计（关闭/草稿/驳回不算） |
| 在途-PR | `pur_requisition.status ∈ (SUBMITTED, APPROVED)` 的全部行数量（已转单的由 PO 接手，不重复算；CLOSED 不算） |
| 在途合计 | 上面两项相加，按物料聚合 |
| 建议采购量 | `max(0, 未出库需求 − 结存 − 在途)`，结存未知时仍为 `null` |
| 作废即释放 | 不要的在途走 M11-D 已放开的「作废」（PR）或关闭（PO），在途自然归零——**不做「忽略在途」开关**，避免多一套账 |

## 3. ERP 侧接口

`GET /api/v1/open/v1/purchase/in-transit?materialIds=1,2,3`

- scope `purchase:read`（M12-A 已给 MES 补过）；
- 最多 50 个物料，超出截断；只返回有在途的物料；
- 返回数组：`{ materialId, purchaseOrderQty, requisitionQty, inTransitQty, openOrderCount }`，前三项都是金额无关的数量（4 位小数）。

实现：先按状态捞 PO 头 id，再按 `order_id in (...) and material_id in (...) and quantity > received_qty` 取行聚合（用 `apply` 写列比较，不用手写 join SQL，租户拦截器照常生效）；PR 侧同理按行聚合。

## 4. MES 侧接线

- 执行域新增 `execution.stock.MaterialInTransitPort`：`Map<Long, BigDecimal> inTransit(List<Long> materialIds)`；未接入 ERP 注入 Noop（返回空）；
- `openapi.adapter.ErpMaterialInTransitAdapter` 实现（`ErpOpenApiClient.fetchInTransit`，新常量 `IN_TRANSIT_PATH`）；
- `RequirementPlanServiceImpl`：算出需求物料集合后一次批量取在途；端口异常 → **不静默当 0**，而是给结果打 `inTransitUnknownCount`、给行打 `inTransitUnknown`；
- `RequirementLine` 新增 `inTransitQty`、`inTransitUnknown`；`RequirementResult` 新增 `inTransitUnknownCount`；
- 生成请购单的过滤条件加 `!inTransitUnknown`：在途查不到时宁可少推，不可重复买。

## 5. 前端（需求汇总页）

- 表格在「ERP 结存 / 未出库需求」之间加「在途（未到货）」列：有值显示数量，查不到时标「在途未知」；
- 「净需求（要买）」列头改「建议采购量」，避免与 MRP 净需求混淆；底部口径文案改为「扣结存与在途，在途 = 已审核采购订单未收货量 + 未转单请购量」；
- 结论列：`netQty > 0` → 缺料；`netQty == 0` 且 `openDemandQty > 0` → 「在途可补」；否则「充足」；
- 顶部提示：`inTransitUnknownCount > 0` 时显示一行 alert「N 行在途未能查询，这些行不会进入生成请购单」；
- CSV 导出加「在途」列，数字保持裸值。

## 6. 测试

| 仓库 | 用例 | 断言 |
|---|---|---|
| ERP | 在途聚合：APPROVED 部分收货 PO + SUBMITTED PR | PO 差额、PR 全量分别正确；DRAFT PO、CLOSED PR、已收满行都不算 |
| ERP | 无在途物料 | 不返回该物料，避免前端误判成 0 还是未知 |
| MES | 净需求扣在途 | 同一需求下，在途 ≥ 缺口时 `netQty = 0`、`amount = 0`；结论可显示「在途可补」 |
| MES | 在途端口失败降级 | 结果不抛异常、`inTransitUnknownCount = 1`，行 `inTransitUnknown = true`，且该行不会被推送 |

计数：ERP 53 → 55；MES 171 → 173。

## 7. 验收

1. 真机：ERP 里 `PO20261216-002` 已收 100 / 414 → 在途 314；MES 需求汇总页 MAT-002 行显示在途 314、建议采购量 = max(0, 414 − 90 − 314) = 10；
2. 把接口临时改成无权限（去掉 scope）→ 页面显示「在途未知」且不推该行，恢复后正常；
3. 浏览器：列渲染、结论标签、alert、0 pageerror；
4. 文档：本文件、两仓 `AGENTS.md` / `README.md`、`docs/erp-integration.md` 第 13 章。

## 8. 不做

- 不改齐套校验口径（在途不能放工单进车间，见 §1）；
- 不做在途的按交期分桶（`expected_date` 排产匹配，属 APS 范畴）；
- 不做「手动忽略在途」开关（作废/关闭就是释放动作，见 §2）；
- 不把在途落库缓存（一次按需查，和 M12-A 同思路）。
