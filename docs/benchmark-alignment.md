# 对标基线：与主流 ERP / MRP 的概念映射（家族级文档）

> 适用范围：`yichen-erp` + `yichen-mes` 两个仓库共用。
> ⏳ 标记的是「设计已定、代码未实现」的对象（如 M8-B 的 BOM），其余均为已实现对象；每新增一个业务组件，在设计文档里写「对标基线」小节并引用本文，不重复抄。
> 对标基准：SAP S/4HANA、Oracle EBS、用友 U8/YonBIP、金蝶 K3Cloud、Odoo MRP。

## 1. 为什么写这份文档

对标不是"照着功能列表抄"，而是三件事分层做：

| 层 | 做什么 | 成本 | 收益 | 我们的态度 |
|---|---|---|---|---|
| 概念对齐 | 对象名称、粒度、相互关系与主流一致 | 低（写文档时就定） | 客户/顾问一看就懂；招人不用重训；对接时字段能一一映射 | **必须做** |
| 语义对齐 | 单据状态、方向、原因、编号规则、幂等语义一致 | 中 | 双系统并行/换系统时数据能解释；对接不容易错位 | **应该做** |
| 广度对齐 | 把 SAP 的功能项逐条补齐（变式配置、替代料、ECN、多工厂…） | 极高 | 对中小离散厂边际收益低 | **不做**，按 §5 的触发条件再议 |

判据很简单：**能让第三方在不知道我们代码的情况下，看懂这张单在业务上是什么**，就算对齐；需要读源码才能理解，就没对齐。

## 2. 主数据映射

| 业务对象 | yichen | SAP | Oracle EBS | 用友 U8 | 金蝶 K3Cloud | Odoo |
|---|---|---|---|---|---|---|
| 物料 | `base_material`（ERP 权威）/ `md_material`（MES 只读缓存） | MARA + MARC（工厂视图），MM01 | MTL_SYSTEM_ITEMS_B | 存货档案 | 物料 | `product.template` / `product.product` |
| 物料分类 | `base_material.category`（自由文本） | 物料类型 FERT/HALB/ROH + 物料组 | Item Category / Item Type | 存货分类 | 物料分组 | `product.category` |
| 单位 | `base_material.unit`（单值字符串） | 基本计量单位 MEINS + 换算 UMREZ | UOM（含换算） | 主计量单位 + 换算率 | 基本单位 + 单位换算 | `uom.uom` + `uom.category` |
| 仓库 | `base_warehouse` | 工厂 WERKS + 库存地点 LGORT | 库存组织 + 子库 | 仓库 | 仓库 | `stock.warehouse` / `stock.location` |
| 客户 / 供应商 | `base_customer` / `base_supplier` | KNA1 / LFA1 | HZ_CUST_ACCOUNTS / POZ_SUPPLIERS | 客户档案 / 供应商档案 | 客户 / 供应商 | `res.partner` |

**已存在的偏差，值得记着**：

- 我们是「单层仓库」，没有 SAP 的「工厂 + 库存地点」两级；ERP 里一个仓库就是一个 `inv_stock` 维度。中小厂够用，但客户一旦有"车间线边仓"，就会顶到天花板。
- 单位是字符串，没有基本单位 + 换算率。**这是已知硬伤**：按 kg 采购、按 件 领用时无法换算。
- 物料分类是自由文本，不是受控枚举，无法按"成品/半成品/原料"做规则（BOM 展开时恰好需要这个判断）。

## 3. 制造对象映射（MES 为主）

| 业务对象 | yichen（MES 表） | SAP | Oracle EBS | 用友 | 金蝶 | Odoo |
|---|---|---|---|---|---|---|
| 制造 BOM 头 ⏳ | `base_bom`（M8-B 已定设计，未实现） | MAST（物料-BOM 用途关联）+ STKO（头） | BOM_BILL_OF_MATERIALS | 物料清单 | BOM | `mrp.bom` |
| BOM 行 ⏳ | `base_bom_line` | STPO（行）+ STAS（替代项） | BOM_COMPONENTS | 物料清单子项 | BOM 子项 | `mrp.bom.line` |
| 工作中心 / 工位 / 设备 | `base_production_line` / `base_workshop` / `base_station` / `base_equipment` | 工作中心 CRHD + 能力 CRCO | 部门 / 资源 / 设备 | 工作中心 / 设备 | 工作中心 / 设备 | `mrp.workcenter` / `mrp.workcenter.capacity` |
| 工艺路线 | `base_routing` + `base_operation` + `base_operation_step` | PLKO（头）+ PLPO（工序）+ MAPL（物料关联），CA01 | BOM_OPERATIONAL_ROUTINGS + 工序 | 工艺路线 | 工艺路线 | `mrp.routing` + `mrp.workcenter`（v17）/ `mrp.routing.workcenter`（≤v16） |
| 工单 | `wo_order` | AUFK / AFKO（头）+ AFPO（行），CO01 | WIP_DISCRETE_JOBS | 生产订单 | 生产订单 | `mrp.production` |
| 工序任务 | `wo_operation_task` | AFVV（工序）+ 状态库 JEST | WIP_OPERATIONS | 工序派工 | 工序计划 | `mrp.workorder` |
| 报工 | `wo_work_report` | AFRU（工序确认），CO11N | WIP 报工/移动事务（最终落 MTL_MATERIAL_TRANSACTIONS） | 工序汇报 | 工序汇报 | `mrp.workcenter.productivity` |
| 领料发料单 | `wo_material_issue` + `wo_material_issue_line` | 预留 RESB + 发货 261，以物料凭证承载（MIGO/MB1A） | MTL_MATERIAL_TRANSACTIONS（261 对应事务类型） | 材料出库单 | 生产领料单 | `stock.picking`（出库）/ `mrp.production` 消耗 |
| 关键件/批次约束 ⏳ | `base_bom_line.is_key` + `tr_batch` | 批次管理 + 序列号 + 检验相关性 | Lot / Serial 控制 | 批次管理 | 批次管理 | `stock.lot` |
| 批次谱系 | `tr_genealogy_edge` | 批次追溯（Batch Where-Used，CHVW） | 批次谱系视图 | 追溯查询 | 批次追溯 | `stock.move.line` 链 |
| 检验单 / 检验项 | `qa_inspection_order` / `qa_inspection_item` | QALS（检验批）+ QAVE，QA01/QE01/QA11 | QA 模块检验单 | 检验单 | 检验单 | `quality.check` / `quality.point` |
| 不合格品处理 | `qa_ncr` | 质量通知 QMEL（8D / 不良处理） | 不良处置单 | 不合格品处理单 | 不合格品处理 | 质检失败 → 处理单 |
| 车间异常事件 | `wo_exception_event`（OPEN → PROCESSING → CLOSED；ESCALATED 预留未启用） | 无独立对象（用 QM 通知 / 订单确认偏差表达） | 无标准对象 | 生产异常单（部分版本） | 生产异常单 | 无标准对象（用 quality alert） |

**语义要点**（这几条比表名重要）：

1. **库存变动的"方向 + 原因"必须成对表达**。SAP 用移动类型（101 收货、261 工单发料、262 冲销、309 转储），我们用 `inv_transaction.trans_type` 常量（`PUR_IN / SALE_OUT / MES_IN / MES_OUT / TRANSFER_IN / TRANSFER_OUT / CHECK_IN / CHECK_OUT / OTHER_IN / OTHER_OUT`）。等价关系：MES 领料 = 261，MES 红冲 = 262，完工入库 = 101。**不要新增只有方向没有原因的流水类型。**
2. **工单状态要能表达"已下达/在制/完工/关闭"四段**。SAP：CRTD → REL → （PCNF/CNF）→ TECO → CLSD；我们：CREATED → SCHEDULED → RELEASED → IN_PROGRESS（可 ON_HOLD）→ COMPLETED → CLOSED。差异在 SAP 把 TECO（技术完工）和 CLSD（财务/管理关闭）分开，我们也分（COMPLETED / CLOSED），**语义一致**，只是命名更直白。
3. **领料单在 SAP 里不是一个独立单据，而是"预留 + 物料凭证"**。我们做成头行单据 `wo_material_issue`（更适合现场按单发料、可红冲），但对外语义与 261 一致：出库、可冲销、带批次。做对接时映射到"物料凭证 + 移动类型 261"，不要试图让对方理解我们的单据结构。
4. **批次是"库存的维度"，不是"单据的属性"**。SAP 批次库存放在 MCHB，我们放 `tr_batch` + `inv_transaction.batch_no`，思路一致。

## 4. 供应链 / 财务对象映射（ERP 为主）

| 业务对象 | yichen（ERP 表） | SAP | Oracle EBS | 用友 | 金蝶 | Odoo |
|---|---|---|---|---|---|---|
| 采购订单 | `purchase_order` + `purchase_order_item` | EKKO / EKPO，ME21N | PO_HEADERS_ALL / PO_LINES_ALL | 采购订单 | 采购订单 | `purchase.order` |
| 采购收货 | `purchase_receive` + item | 收货 101（MIGO） | RCV_SHIPMENT_HEADERS | 采购入库单 | 采购入库单 | `stock.picking`（in） |
| 销售订单 | `sales_order` + item | VBAK / VBAP，VA01 | OE_ORDER_HEADERS_ALL | 销售订单 | 销售订单 | `sale.order` |
| 销售出库 | `sales_delivery` + item | 交货单 LIKP/LIPS + 601 | WSH_DELIVERY_DETAILS | 销售出库单 | 销售出库单 | `stock.picking`（out） |
| 库存流水 | `inv_transaction` | MKPF / MSEG | MTL_MATERIAL_TRANSACTIONS | 出入库流水 | 库存流水 | `stock.move` |
| 库存结存 | `inv_stock`（含移动加权成本） | MARD / MCHB + 物料分类账 | MTL_ONHAND_QUANTITIES | 现存量 | 即时库存 | `stock.quant` + `stock.valuation.layer` |
| 会计凭证 | `fin_voucher` + `fin_voucher_line`（借贷平衡校验） | BKPF / BSEG，FB01 | GL_JE_HEADERS / LINES | 凭证 | 凭证 | `account.move`（type=entry） |
| 应收 / 应付 | `fin_receivable` / `fin_payable`（OPEN / PARTIAL / SETTLED） | BSID / BSAD（未清/已清项），FBL5N | AR/AP 子账 | 应收单 / 应付单 | 应收单 / 应付单 | `account.move`（out_invoice/in_invoice）+ `account.partial.reconcile` |
| 核销 | `fin_settlement` | 清账 F-28 / F-53 | 收款核销 | 核销 | 核销 | 对账匹配 |
| 发票 | `fin_invoice`（ISSUED / VOID） | 发票校验 MIRO（RSEG）+ 销售开票 VF01 | AP/AR 发票 | 采购/销售发票 | 采购/销售发票 | `account.move` |

**语义要点**：我们的「应收/应付 + 核销」是**子账模式**（与 SAP BSID/BSAD 同构），不是"凭证挂账"模式——这一点在对接时是优势：对方要未清项清单，我们直接给 `OPEN/PARTIAL` 的单据，不用从凭证里倒推。

## 5. 我们故意不对齐的部分（差距清单 + 触发条件）

| 差距 | 主流怎么做 | 我们为什么不做 | 什么信号出现时再做 |
|---|---|---|---|
| MRP 运算（毛需求→净需求→计划订单） | SAP MRP Live / Odoo reordering rules | 先把 BOM 用量算准；MRP 需要提前期、批量、安全库存一整套参数与计划运算引擎 | 客户开始问"下个月要采购多少" |
| 多级 BOM 展开 | 全系统支持多层展开 | 单层已覆盖多数机加工/装配；复杂度在「层级 × 库存状态 × 成本卷积」 | 出现"半成品要单独入库/报工" |
| BOM 生效日期 / ECN 变更单 | 版本 + 生效日期 + 变更号 + 审批 | 靠"发布/归档"控制节奏，中小厂也是这么干的 | 客户要按日期回溯"某天用哪版" |
| 替代料 | 替代物料组 + 优先级 + 消耗策略 | 需配合发料时选替代 + 批次约束 | 出现"缺料时用替代料"的实际排产需求 |
| BOM 用途类型（生产/工程/成本/销售） | 同一结构多视角 | 只有生产域用户，一种用途足够 | ERP 要做成本卷积或销售套件 |
| 工厂 / 库存地点两级 | 工厂 WERKS + 地点 LGORT | 单层仓库 | 客户有车间线边仓、寄售仓 |
| 单位换算 | 基本单位 + 换算率 + 舍入 | 单值单位 | 按 kg 采购、按 件 领用 |
| 标准成本卷积 | 逐层滚算 + 成本差异分析 | 只做移动加权平均 | 客户要报价成本或差异分析 |
| 预留（Reservation） | 工单下达即占用库存 | 领料时直接扣，无占用概念 | 出现"料被别的单抢走" |
| 变式配置（Variant Configuration） | 特征 + 依赖 + 超级 BOM | 订单型定制才需要 | 客户按订单配置规格 |

这张表的作用是**将来有人问"为什么不支持 X"时，答案和触发条件都在这里**，而不是每次重新论证。

## 6. 对接契约（现在就定，成本为零）

不为任何一家预写适配器——每家都要客户掏授权、版本各异，预写等于赌。但要留三样东西：

1. **`externalNo` 双向可查**：MES 推 ERP 用 `biz_no` 落外部单号（已实现，MES 侧 `externalNo` + ERP `inv_transaction.biz_no`）。
2. **外部系统映射（建议 M8 之后加）**：单据上留 `external_system`（SAP / ORACLE / YONYOU / KINGDEE / ODOO）+ `external_doc_no` + `external_id`，让"我们的工单"能对上"对方的内部主键"，而不是靠单号字符串猜。没有这张映射，双系统并行第一天就会对不上。
3. **幂等 + Outbox**（已实现）：写入侧幂等键（`MI:<单号>:<行号>` / `MR:<单号>:<行号>:RET`），重推不重复建单；事件走 Outbox，不在业务事务里直接调对方。

## 7. 各系统接口形态（决定对接工作量）

| 系统 | 接口形态 | 前提 | 现实做法 |
|---|---|---|---|
| SAP S/4 | OData Service、IDoc/ALE、RFC/BAPI | SAP 账号、网关、中间件（PI/PO、CPI）授权 | 实际项目几乎都过客户中间件，中间件调我们 REST |
| Oracle EBS | Interface Table + Open Interface 并发程序；Cloud 走 REST | DBA 开表权限、请求提交 | 写接口表 → 对方跑程序 |
| 用友 U8 / YonBIP | WebService / OpenAPI | 商务授权、账套、用户 | 按项目单独开发 |
| 金蝶 K3Cloud | WebAPI（需登录鉴权 + 账套） | 授权、账套 | 按项目单独开发 |
| Odoo | XML-RPC / JSON-RPC，开源无需商务谈判 | 仅需账号 | **唯一现在就能真跑通验证的**，建议做首个示范适配器 |

结论：**集成是插件，不是内核**。将来接某一家 = 一个独立 adapter 模块 + 一张字段映射表 + 复用开放平台的幂等/事件，不动核心业务表。

## 8. 维护规则

1. 新组件设计文档必须有「对标基线」小节：主流怎么做 → 我们做什么 → 简化了什么 → 触发条件；
2. 本文只收录**已实现**或**设计已定**的对象并用 ⏳ 标注后者；连设计都没有的不预写（预写会变成"文档承诺、代码没有"）；
3. 术语以本文为准：工单（production order）、工序（operation）、报工（confirmation）、领料（goods issue）、倒冲（backflush）、红冲（reversal）、批次（batch/lot）、谱系（genealogy）；
4. 发现代码与本文不一致，**以代码为准修正本文**（与 AGENTS 的"文档与代码不一致以代码为准"一致）。
