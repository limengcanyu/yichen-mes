# M22-C 人工成本与制造费用（成品制造成本）

> 所属里程碑：M22 产成品成本。上游是 M22-A（材料成本定价）与 M22-B（成本重估，ERP `docs/finished-goods-cost-revaluation-design.md`）。
> 本文件覆盖 M22-C 全部分段：C-1 人工成本、C-2 制造费用、C-3 分项成本重估。

## 1. 问题

到 M22-B 为止，成品的入库成本只包含**材料**。一张工单真实耗掉的是「料 + 工 + 费」，现在的账面只有三分之一：

- 材料 3.2 元的工单和材料 3.2 元、另耗 8 小时人工的工单，成品单价一模一样；
- 成本重估（M22-B）也只能重估到材料成本，人工与制造费用没有入口；
- 经营利润表（`6001` 收入 − `6401` 成本）里的成本天然偏低，毛利虚高。

M22-C 把「人工」与「制造费用」算进来，让成品成本等于制造成本（对标 SAP 的 activity type 作业价格 + overhead 附加费，用友/金蝶的工序工时费率 + 制造费用分配率）。

## 2. 口径（锁死）

1. **人工成本 = Σ(报工工时 ÷ 60 × 工序费率)**，只统计 `wo_work_report.status = 'CONFIRMED'`。报工冲销（`REVERSED`）目前只有状态机定义、没有实现，条件先按白名单写死，将来上线冲销不必回头改口径。
2. **费率的三档优先级**（与 M17 保质期同范式）：工序 `labor_rate` → 全局默认 `yichen.mes.cost.default-labor-rate` → **都不给则该工序不计人工**。不建「工作中心 + 作业类型 + 期间价格」的三层结构。
3. **制造费用 = 人工成本 × 附加率**（`yichen.mes.cost.overhead-rate`，默认 0）。**基数锁死为人工**，不与材料挂钩：车间管理费本质上是「人管出来的」，按料分摊会让贵料的工单被摊走一大笔与它无关的费用。
4. **制造成本 = 材料 + 人工 + 制造费用**，这是成品的入库单价来源。
5. **工时缺失不当错误**：报工工时本就是选填。某道工序填了费率但报工没填工时，只记 `missingMinutes` 计数并提示，**不阻断入库、不判「成本不完整」**——宁可少算，也不能因为一个可选字段把成品卡在库外。
6. **材料不完整仍然整单不传**（M22-A 的口径不变）：材料是主项，少算一半比暂估更危险；人工是次要项，没算全也照常入库，事后补报工时再重估。
7. **MES 只算「多少钱」，不算「怎么摊」**：工单级别一个总额，不做到工序级成本、不做在制品约当产量。工序级成本属于 M21-C（已暂缓）。
8. **金额一律 BigDecimal，四位舍入**；中间计算不提前舍入，只在落库/上送时 `setScale(4, HALF_UP)`。
9. **重估的目标金额必须含人工与费用**（最容易漏的一条）：M22-B 的重估公式是「新单价 = 目标金额 ÷ 原入库数量」，而账上单价此刻已含人工。若重估仍只传材料成本，**人工会被这次重估抹掉**——一张材料 3.2、人工 8 的成品，重估后变回 3.2。所以 C-1 上线时 `FinishedCostRevaluator` 必须同步改成传「材料 + 人工 + 费用」的总额，两个改动**不能分开上线**。
10. **手工重估要允许「金额变了再来一次」**：M22-B 把「已归集」当成终态拒绝重估，成立的前提是金额一旦算准就不再变。人工进来后这个前提破了——补报工时会让目标金额变化。所以手工接口放开为「目标金额与上次不同就重估，相同则跳过」，幂等键 `CA:{工单}:{金额}` 天然区分这两件事；**自动触发仍只在 `finished_cost_amount` 为空时尝试**，避免每来一笔报工就调一次 ERP。

## 3. 费率模型

### 3.1 为什么不做工作中心

SAP 的标准做法是 work center → activity type → 期间价格（`KP26`），能力很强，前提是有成本会计每期维护价格。本项目面向中小企业，现实是：

- 一个车间就一条线、几台设备，「工作中心」与「工序」几乎一一对应，加一层只是多一个映射表要维护；
- 期间价格要求月结，而本系统的成本是**实时按单归集**，引入期间价会让「同一张工单月初月末入库金额不同」，对不上账。

所以费率直接挂在工序上（`base_operation.labor_rate`），缺省走全局配置。将来真要做工作中心，新增一层 `base_work_center` 并把工序费率降级为兜底即可，现有单据不需要改。

### 3.2 三档优先级的落点

```
工序 base_operation.labor_rate（元/小时，可空）
  └─ 空 → 全局 yichen.mes.cost.default-labor-rate（元/小时，默认 0）
       └─ 0 → 该工序不计人工
```

不采用「物料标准人工成本」（SAP 的 `MBEW.STPRS`）：那是标准成本法，与本项目的实际成本法冲突。

## 4. 改动

### 4.1 C-1 人工成本

**表（MES，V30）**

| 表 | 列 | 含义 |
|----|----|------|
| `base_operation` | `labor_rate DECIMAL(18,4)` | 工序人工费率（元/小时），空 = 用全局默认 |
| `wo_order` | `labor_cost_amount DECIMAL(18,4)` | 工单人工成本（重估/入库时回写） |
| `wo_order` | `labor_minutes INTEGER` | 工单累计报工工时（分钟，冗余，便于对账） |

**计算（execution 模块）**

新增 `WorkOrderLaborCostCalculator`：

```
record Result(BigDecimal amount, int minutes, int missingMinutes, int unratedMinutes, String note)
```

- `amount`：人工成本总额；
- `minutes`：计入人工的有效工时；
- `missingMinutes`：报工时未填工时的次数（提示用，这部分人工没算进来）；
- `unratedMinutes`：有工时但费率为 0/空（工序与全局都没给）的分钟数（提示用，说明这段时间没折算成钱）。

SQL 一次聚合：`wo_work_report` join `wo_operation_task` join `base_operation`，`report.status='CONFIRMED'`，按 `task.work_order_id` 汇总 `SUM(work_minutes)` 与 `SUM(work_minutes / 60 × COALESCE(op.labor_rate, :defaultRate))`。

**落点（execution 模块）**

`WorkOrderServiceImpl.writeOutbox` 的 `WO_COMPLETED` 分支里，与既有 `materialCostAmount` / `costPending` 并列写入 `laborCostAmount` / `laborMinutes`。不放 openapi 层算：那里只有事件载荷，拿不到工单上下文，也不该在投递时再查一次库。

**上送（openapi 模块）**

- `WorkOrderCompletedPayload` 加 `laborCostAmount` / `laborMinutes`；
- `WorkOrderCompletedHandler` 透传到 `StockWriteRequest.laborCostAmount`；**人工为 0 时不传**（null），避免老 ERP 收到 0 覆盖成本；
- `WorkOrder` 加 `laborCostAmount` / `laborMinutes` 两列并在完工成功时回写（与 M22-B 的 `finished_cost_amount` 同一处 `recordFinishedCost`），供工单抽屉与重估使用。

**配置（openapi 或 execution 模块）**

新增 `CostProperties`（`@Component` + `@ConfigurationProperties(prefix = "yichen.mes.cost")`，与既有 `ErpIntegrationProperties` 同范式，不引入 `@ConfigurationPropertiesScan`）：

| 配置项 | 默认 | 说明 |
|--------|------|------|
| `default-labor-rate` | 0 | 全局人工费率（元/小时），工序未填费率时兜底 |
| `overhead-rate` | 0 | 制造费用附加率（C-2，人工的倍数） |

默认全 0 意味着**开箱行为与 M22-A 完全一致**：不配费率就只有材料成本，不会因为升级而让所有工单的成品成本凭空多出一笔。

**前端（MES UI）**

工序（`base_operation`）目前**没有维护页面**，只有 `operationApi` 供 BOM/报工页只读调用——费率总得有个地方填。补一个「工序」页：

- 路由 `/base/operations`，菜单挂在「基础资料」下，权限沿用 `base:routing`（工序属于路线，不为它单独造权限码）；
- 列表支持按工艺路线筛选（`GET /api/v1/base/operations?routingId=`，接口已存在），列：工序序号 / 编码 / 名称 / 标准工时 / **人工费率** / 关键工序 / 必检 / 状态；
- 表单字段同 `Operation` 实体，`labor_rate` 用 `el-input-number`（`:min="0"`、`:precision="4"`、单位「元/小时」，空 = 用全局默认）；
- 工艺路线行加「工序」跳转，带 `routingId` 进页面（与库存台账「转移」带参跳转同范式）。

**ERP 定价（openapi 模块）**

`StockWriteRequest` 加 `laborCostAmount` / `overheadCostAmount`。定价顺序：

```
req.price  >
(materialCostAmount + laborCostAmount + overheadCostAmount) / quantity  >
原出库单价（红冲）> 结存成本 > 0
```

三者任一非空即进入「工单成本定价」，缺失的项按 0。流水 `remark` 记分项：`工单成本 材料 3.2 + 人工 8.0 + 费用 1.6`。

### 4.2 C-2 制造费用（已交付）

只在 MES 侧加配置与计算，ERP 侧字段在 C-1 就已预留并参与合价（`overheadCostAmount`），**ERP 零改动**：

| 位置 | 改动 |
|------|------|
| 配置 | `yichen.mes.cost.overhead-rate`（默认 0，如 0.2 = 人工的 20%）；默认 0 保证「不配置 = 与 C-1 行为一致」 |
| 表（MES，V31） | `wo_order.overhead_cost_amount DECIMAL(18,4)`：完工入库时回写，与人工分开存（重估要重新合计，只有总额算不回来） |
| 计算 | `WorkOrderOverheadCalculator.evaluate(laborAmount)` → `labor × rate`，四位 HALF_UP；人工为 0 或费率为 0 时返回 0 |
| 完工载荷 | `WorkOrderCompletedPayload.overheadCostAmount`；**费用为 0 时不传字段**（传 0 等于声称「有费用但就是 0 元」，不传才是「没摊」） |
| 投递 | `WorkOrderCompletedHandler` 在材料已归集时透传；材料未归集时整单暂估，费用与人工一样等重估补 |
| 重估 | `FinishedCostRevaluator` 目标金额 = 材料 + 人工 + 费用（`totalOf`），手工与自动两条路径共用 |
| 前端 | 工单抽屉在「其中人工」后显示「其中制造费用 ¥X」；未分摊（字段为 null）时不显示 |

**不建成本核算单**：SAP Costing Sheet 支持十几个分摊层次，中小企业用不上，维护成本远大于收益。要扩展时再加「按材料比例分摊」作为第二种基数，而不是引入配置矩阵。

**为什么基数锁死人工**：车间管理费是「人管出来的」——一份工单的人越多、工时越长，占用的车间资源越多；若按材料金额分摊，贵料工单（哪怕只装配 10 分钟）会被摊走一大笔与它无关的费用，而劳动密集型工单反而摊得少。这也与 SAP 用「作业类型 × 工时」分摊的思路一致，只是把作业类型这一层砍掉。

### 4.3 C-3 分项成本重估（已交付，V34）

M22-B 的 `POST /open/v1/inventory/cost-adjust` 只有一个 `materialCostAmount`（实为总额）。C-3 把它改成「一个总额 + 三个明细」：

| 字段 | 必填 | 说明 |
|------|------|------|
| `targetAmount` | 是（可缺省） | 目标总成本 = 材料 + 人工 + 制造费用；**不传时退回 `materialCostAmount`**（兼容 M22-B 调用方） |
| `materialCostAmount` / `laborCostAmount` / `overheadCostAmount` | 否 | 明细，只用于单据留痕与备注，**不参与差额计算** |

- 三项和与 `targetAmount` 容差 0.01，超出抛 10001（分项自己算错时，按总额入账会让单据金额与明细自相矛盾）；
- `materialCostAmount` 的语义分裂要特别处理：M22-B 里它就是总额的同义词。**只有调用方另外给了 `targetAmount` 或人工 / 费用明细**，才把它当材料明细落 `material_cost_amount`；否则落空——不然老调用方的单据上会多出一句「（材料 12.6）」这种把总额说成材料的假明细（真机回归抓到过）。
- 差额仍按「（新单价 − 本单原入库单价）× min(本单入库量, 在手量)」，分项完全不参与。

**ERP 侧改动**

| 层 | 改动 |
|----|------|
| 表（V34） | `inv_cost_adjust` 新增 `target_amount` + 三个明细列；历史 `target_amount` 用 `new_amount` 回填（数量就是原入库数量，两者相等），不存在可改名的旧列（旧版只把总额写进 `remark`） |
| 实体 / 出参 | `InvCostAdjust`、`CostAdjustOutcome`、`CostAdjustResponse` 各加 4 个金额字段 |
| 服务 | `InvCostAdjustService.adjustByWorkOrder(workOrderNo, target, material, labor, overhead)`，旧 2 参重载委托；备注写「目标成本 X（材料 A + 人工 B + 费用 C）」，分项全空时不加括号 |
| 开放平台 | `OpenApiCostAdjustService` 做缺省与容差校验，`toResponse` 映射四个新字段 |
| 前端 | 「成本重估单」详情抽屉加「目标总成本」「成本构成（材料 + 人工 + 费用）」；分项为空显示 `-` |

**MES 侧改动**

`FinishedCostRevaluator` 把「材料 / 人工 / 费用」收进私有 record `Amounts`，`total()` 就是目标总额；自动与手工两条重估路径共用 `amountsOf`，请求带 `targetAmount` + 三个分项。这样 ERP 单据上能直接看出「这个 147.2 是 3.2 + 120 + 24 来的」，不用再翻 MES 工单。

## 5. 接口契约（C-1）

`POST /api/v1/open/v1/inventory/inbound`（既有接口，字段扩展）

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `materialCostAmount` | DECIMAL | 否 | 材料成本总额（M22-A） |
| `laborCostAmount` | DECIMAL | 否 | 人工成本总额（C-1，新） |
| `overheadCostAmount` | DECIMAL | 否 | 制造费用总额（C-2，新） |

错误码沿用：10001 参数、30002 状态、40004 找不到业务单据。

**实现注意（会踩的三处）**

1. `WorkOrderCompletedHandler` 现在是「`materialCostAmount == null` 就打默认价」。加人工后这个判断必须改成「三项全空才打默认价」，否则只有人工的工单会被 `price` 直接覆盖，人工白算。
2. 定价优先级里 `req.price` 永远第一（既有语义，用于强制指定成本），MES 侧不要图省事把默认价塞进 `price` 再传 0 成本项。
3. `remark` 只拼非 0 的分项：全 0 时不写「材料 0 + 人工 0」，避免流水上一堆无意义文字。

**MES 发送侧的一条硬约束（真机暴露后补）**：材料未归集（`costPending`）时**人工也不单独入账**，
整单按 `default-inbound-price` 暂估。分项缺失在 ERP 是按 0 相加定价的，「材料 0 + 人工 60」会把成品成本系统性打低，
与 M22-A「没算出来不能当 0 传」是同一条原则。材料回填后的自动重估会把人工一并补进来。

## 6. 测试计划

**MES（新增 `LaborCostTest`，6 例 + `FinishedCostRevaluationTest` 订正 1 例）**

1. 单价费率 × 工时算出人工（60 分钟 × 20 元/时 = 20.00）；
2. 工序费率为空走全局默认；全局也是 0 时人工为 0 且 `unratedMinutes > 0`；
3. 报工没填工时 → `amount` 不受影响、`missingMinutes > 0`，且不判成本不完整；
4. 作废报工（`REVERSED`）不计入人工；
5. 重估目标含人工：材料 3.2 + 人工 8 → 重估请求金额为 11.2（防止人工被冲掉）；
6. 已归集后目标金额变了（补报工）→ 允许再重估一次；金额没变才拒绝。

**ERP（扩 `OpenApiProductionCostTest`，5 例；`CostAdjustTest` 增 1 例）**

1. 三项目齐全 → 单价 =（材料 + 人工 + 费用）/ 数量，`remark` 含「工单成本归集 材料 X + 人工 Y」；
2. 只有人工（材料为空）→ 按人工定价，不报错（ERP 侧不判断材料是否 pending，那是 MES 的事）；
3. 未传任何成本项 → 行为不变（沿用结存成本）；
4. 同一批次叠两张入库单 → 重估只调本单那部分，别人的成本不被拖下水（M22-C-1 真机修正）。

**历史数据**：存量工单 `labor_cost_amount` 为 0/NULL，重估时按 0 计——不做事后补算，没有报工工时的历史单本来就算不出来。

## 7. 验收标准

**C-1（人工）**

- 造一张工单，工序费率 30 元每小时，报工 120 分钟 → 人工 60.00；
- 完工入库后 ERP 台账单价 =（材料 + 60.00）/ 数量，`inv_transaction.remark` 能看出材料与人工各多少；
- 补报一次工时后再点重估，单价按新的人工重算（验证口径第 10 条）；
- 费率全空的工单行为与 M22-A 完全一致，不得回归；
- MES 工单抽屉显示「其中人工 ¥60.00（120 分钟）」，工时缺失给出提示；
- 两仓全量测试全绿，浏览器回归零 pageerror、零 4xx。

**C-1 验收记录（2026-12-18，真机 + 浏览器）**

| 项 | 结果 |
|----|------|
| 工序费率维护 | `PUT /base/operations/{id}` 写 30 → 回读 30.0；清空（`laborRate: null`）回读 null（修了 `updateById` 跳过 null 导致清不掉的问题） |
| 工时归集 | 报工 120 分钟 → `wo_order.labor_minutes = 120`、`labor_cost_amount = 60.0000` |
| 完工定价 | `WO202612180005` 材料 3.2 + 人工 60 → `MI20261218-006` 单价 **63.2000**，`remark` = 「工单成本归集 材料 3.2 + 人工 60」 |
| 重估含人工 | 费率改 40 → 重估目标 83.2，`CA20261218-002`：本单 1 件、原单价 63.2 → 83.2、差额 +20，台账 235.8 → 315.8（均价 15.79，**不再整批覆盖**） |
| 材料未归集 | `WO202612180003`（材料 pending、人工 60）按默认价 10 暂估入库，人工不单独入账 |
| 前端 | 新增 `/base/operations` 页（按路线筛选 + 费率列 + 表单「元/小时」）、工艺路线行「工序」带参跳转、工单抽屉「其中人工 ¥60.00（120 分钟）」，浏览器 13 断言全 PASS、零 pageerror |
| 测试 | ERP 138 全绿、MES 214 全绿 |

**真机暴露并修掉的一个口径 bug（重要）**：M22-B 的重估按「整批在手量 × （新单价 − 结存均价）」调金额，
在「同一批次多张入库单」时会把别人的成本一起改（实测：重估 A 单 1 件，把同批 20 件全按 A 的目标单价重算成 1664）。
C-1 改为「min(本单入库数量, 在手量) × （新单价 − 本单入库单价）」，台账金额按差额加减、均价重算。

**C-2（制造费用）**

- 配置 `overhead-rate=0.2`，同一张工单制造费用 = 人工 × 0.2；
- 附加率改回 0 后新工单不再产生费用，历史单金额不变。

**C-2 验收记录（2026-12-18，真机 + 浏览器）**

| 项 | 结果 |
|----|------|
| 费用计算 | 工序 `OP10` 费率 40、报工 120 分钟 → 人工 **80.00**、费用 **16.00**（80 × 0.2） |
| 完工定价 | `WO202612180006` 材料 3.2 + 人工 80 + 费用 16 → ERP 入库单价 **99.2000**，`remark` = 「工单成本归集 材料 3.2 + 人工 80 + 费用 16」 |
| 分项落库 | `wo_order`：`labor_cost_amount 80`、`overhead_cost_amount 16`、`finished_cost_amount 99.2`、`finished_inbound_no MI20261218-006` |
| 重估含费用 | 费率改 50 → 人工 100、费用 20、目标 **123.2**；`CA20261218-003` 本单 1 件 99.2 → 123.2、差额 +24，台账 315.8 + 99.2 + 24 = 439.0008（21 件、均价 20.9048） |
| 默认不分摊 | 附加率缺省 0 时 `hasCost()=false`，载荷不带该字段（单测覆盖） |
| 前端 | 工单抽屉「其中人工 ¥80.00（120 分钟）」「其中制造费用 ¥16.00」，浏览器 14 断言全 PASS、零 pageerror |
| 测试 | MES 219 全绿（新增 `OverheadCostTest` 5 例）；ERP 无改动，138 保持 |

**C-3（重估分项化）**

- 老调用方只传 `materialCostAmount` 仍能把成本改对，且单据上不出现假分项；
- 传 `targetAmount` + 三项（和相等）时，单据四列都落库、备注写明构成，差额与只传总额时一致；
- 三项和与总额差 0.1 时必须 10001 拒绝，台账不动、不落单；
- MES 手工重估走完整链路，ERP 单据上的分项与 MES 工单的人工 / 费用一致。

**C-3 验收记录（2026-12-18，真机 + 浏览器）**

| 项 | 结果 |
|----|------|
| 迁移 | V34 在真库执行成功；历史三张单 `target_amount` 回填为 `new_amount`（CA-003 = 123.2），分项列全空（老调用方语义） |
| ERP 接收分项 | 直接调 `POST /open/v1/inventory/cost-adjust`：target 133.2 / 材料 3.2 / 人工 80 / 费用 50 → `CA20261218-004`，`new_price 133.2000`、差额 +34，备注「目标成本 133.2（材料 3.2 + 人工 80 + 费用 50）（原 99.2，差 34）」 |
| MES → ERP 全链路 | 工序费率改 60（人工 120、费用 24，材料 3.2）→ MES `POST /execution/orders/{id}/revalue-cost` 返回 `CA20261218-005` / 147.2 / 差 48；ERP 单据四列 = 147.2 / 3.2 / 120 / 24，台账 439.0008 → 520.9995（21 件、均价 24.8095），MES `finished_cost_amount` 回写 147.2 |
| 老调用方 | 单测覆盖：只传 `materialCostAmount` 时 `targetAmount` 退回、人工 / 费用为 null、备注无括号 |
| 容差 | 单测覆盖：分项和 10 vs 总额 12.6 → 10001，台账仍 20、单据 0 条 |
| 前端 | 「成本重估单」详情抽屉「目标总成本 133.20」「成本构成 材料 3.20 + 人工 80.00 + 费用 50.00」；历史单显示 `-`；浏览器 **10 断言全 PASS**、零 pageerror |
| 测试 | ERP **142 全绿**（`CostAdjustTest` 6 → 10）；MES **219 全绿**（订正 3 处断言为 `targetAmount` + 分项） |

## 8. 不做

- 工作中心与期间费率（`KP26`）；
- 工序级成本、在制品约当产量、分步法；
- 成本中心 / 制造费用归集与分配凭证（属 M21-C，已暂缓）；
- 标准成本与差异分析（标准价 vs 实际价）；
- 计时工资与计件工资（只做「工时 × 费率」）。

## 9. 分段与依赖

| 分段 | 内容 | 依赖 |
|------|------|------|
| C-1 | 工序费率 + 工时归集 + ERP 按分项定价 | M22-A |
| C-2 | 制造费用附加率（**已交付**，V31） | C-1 |
| C-3 | 成本重估分项化（**已交付**，ERP V34） | C-1、C-2、M22-B |

一次只做一个分段，做完一段跑全量测试 + 真机 + 浏览器回归再进下一段。
