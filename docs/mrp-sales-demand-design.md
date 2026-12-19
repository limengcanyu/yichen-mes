# 销售订单驱动的 MRP 毛需求（M24-A）设计

> 目标：让计划员回答一个问题——**「这批销售订单要吃多少料、得开多少自制件」**。
> 对标：SAP 的销售订单需求（`VBBE` 未清订单量）→ MRP 毛需求（MD01 的 Bedarfsermittlung）、Oracle 的 `MRP/MPS` 毛需求层、用友/金蝶的「销售订单 → 需求汇总」、Odoo 的 `mrp` 按销售订单生成 MO 前的预测视图。

## 1. 为什么现在做

M11-A 已经能回答「工单要多少料、还差多少买」，但它的需求源**只有工单**：工单得先被人手工建出来，MRP 才知道要买什么。真正的前一环是销售订单——订单进来后，成品毛需求、半成品毛需求、原料毛需求应该直接由 BOM 展开得到，而不是等计划员逐单一键建工单。

现状缺两样东西：

1. ERP 的销售订单**没有交期字段**（`V7` 只有 `order_date`），没有需求日期，MRP 只能算总量、排不出先后；
2. ERP 开放平台只有 `/sales/orders`（订单头），**没有「待交行」视图**，MES 拿不到「哪个物料还欠客户几件、什么时候要」。

本分段补齐这两块，并让 MES 用已有的多级 BOM 展开给出**毛需求清单**。净需求（抵库存/在途/在制）与「一键生成子工单/请购单」留给 M24-B/C。

## 2. 目标与非目标

**目标**

- ERP：销售订单行加交期（行级 `delivery_date`）＋ 头级冗余最早交期；开放平台新增「待交销售行」读接口；
- MES：把待交销售行按物料合并成顶层需求，用 `BomService.explode` 逐层展开，输出「自制件毛需求 / 采购件毛需求」两张清单；
- 全链路可追溯：每行带来源订单号集合、最早交期、BOM/路线 id。

**非目标（本分段不做）**

- 不做抵减（现库存、采购在途、在制余量）→ M24-B；
- 不落单（不生成工单、不生成请购单）→ M24-C；
- 不做安全库存补货、预测（Forecast）、MPS 主生产计划、时间围栏（firming）；
- 不做跨仓/跨厂的调拨建议。

## 3. 口径（唯一权威，页面不得重算）

### 3.1 需求源

- 销售订单头 `status = APPROVED`（已审核；草稿/已驳回/已关闭都不产生需求），未删除；
- 行 `delivered_qty < quantity`（有未交量），`openQty = quantity − delivered_qty`；
- 交期窗口：`delivery_date` 落在 `[from, to]`（默认今天起 30 天，最长 180 天，超了抛 `10001`）；
- **行交期为空时退回订单日期**，并在响应里置 `dateFallback = true`（不静默当成"无交期"，否则同一行在两次查询里忽有忽无）。

### 3.2 合并粒度 = 物料

同一物料出现在多张订单/多行时**合并成一条顶层需求**：数量相加、交期取最早、订单号去重后全部保留。理由：MRP 的下游是「建议生产/建议采购」，与具体订单一一对应没有意义（一张工单可以接多张单），但追溯必须留全。

### 3.3 展开口径

一律调 `BomService.explode(bomId, qty)`（内部 `BomQty.demand`：`qtyPer × qty ÷ baseQty × (1 + lossRate)` 逐层累乘），**本组件不写第二套公式**。BOM 取该物料的 `ACTIVE` 版本。

- `makeOrBuy = MAKE` 的行进「自制件毛需求」，带 `bomId` / `routingId`；
- `makeOrBuy = BUY` 的行进「采购件毛需求」；
- **顶层物料的 MAKE/BUY 判定与 `explode` 完全一致：有 ACTIVE BOM = MAKE，否则 = BUY**。没有 BOM 的顶层物料按采购处理（买来就卖是常见场景），同时进 `notes` 提示「物料 X 无生效 BOM，按采购处理；若为自制件请先建 BOM」——**不能静默当采购，也不能凭空造一条自制需求**；
- 顶层物料有 BOM 但展开抛异常 → `skipped(BOM_ERROR)`，带原始异常摘要，其余物料照常。

### 3.4 合并粒度（展开后）= 物料

展开结果再按 `materialId` 合并（不分层）：同一物料既是 A 的子件又是 B 的子件，需求必须相加；同一物料既作成品又作半成品，本质仍是同一物料的总需求。合并后保留 `minLevel` 与至多 3 条代表性 `path`，避免页面被路径列表撑爆。

**为什么不能按订单展开再相加**：同一物料两张订单各展开一次，半成品/原料会被算成两批互不相关的需求，`path` 也重复；按物料先合并再展开，数学上等价且结果可合并。

### 3.5 毛需求 ≠ 净需求

本清单**只回答「要多少」，不减现有库存、不减在途、不减在制**。页面必须在标题下写明，否则计划员会照着毛需求下单，把仓里已有的货再买一遍。净需求在 M24-B 用 M11-A 的同一套抵减口径补齐。

### 3.6 ERP 不可用

`SalesDemandPort` 返回 `null`（ERP 未配置 / 超时 / 签名失败）时：响应 `erpMissing = true`、清单为空，并给 `message = "ERP 未配置或暂时不可用，销售需求未知"`。**不能返回空清单 + `erpMissing=false`**——「没有订单」和「查不到」对计划员是两件事。

### 3.7 数量与金额

- 数量 `DECIMAL(18,4)`，`BigDecimal`，禁止 double；
- 金额本分段不算（毛需求阶段没有单价意义，采购价/成本在 M24-B 才算）。

### 3.8 ERP 侧交期的写入口径

- 行 `delivery_date` 可空，新建订单不填时**默认取订单日期**（避免上线后大批历史空值）；
- 头 `sales_order.delivery_date` 只做列表筛选冗余，**真值在行**，由 service 在新增/修改时用「行最早交期」重算（与采购 M12-D 同一范式，禁止直接 UPDATE 头）；
- 已审核订单改交期：允许（交期是计划属性，不是金额），但必须走 service，不许 UPDATE 头。

## 4. 改动清单

### 4.1 ERP（`yichen-erp`）

| 文件 | 改动 |
|---|---|
| `V36__sales_order_delivery_date.sql` | `sales_order_item.delivery_date DATE`、`sales_order.delivery_date DATE` + 注释 + 回填 `delivery_date = order_date`（历史单有需求日）+ 索引 `idx_sales_order_delivery` |
| `SalesOrderItem.java` / `SalesOrder.java` | 加 `deliveryDate` |
| `SalesOrderRequest.java` | 行加 `deliveryDate`（头不加，防伪造冗余） |
| `SalesOrderServiceImpl` | 新增/修改时行交期缺省取 `orderDate`，头冗余 = 行最早交期；`audit` 不变 |
| `SalesOrderItemView`（列表/详情展示） | 交期列 + 头交期 |
| `OpenApiQueryService.openSalesItems(from, to, pageNum, pageSize)` | 待交行查询（含订单号、客户编码、物料、订单量、已交量、未交量、交期、`dateFallback`、单价） |
| `OpenApiController` | `GET /api/v1/open/v1/sales/open-items`（`SCOPE_sales:read`） |
| `yichen-erp-ui/src/views/sales/SalesOrder.vue` | 明细行「交期」日期选择（默认订单日期）+ 列表「交期」列 |
| 测试 | `OpenApiSalesItemsTest`（4 例）+ `SalesOrderDeliveryDateTest`（3 例） |

### 4.2 MES（`yichen-mes`）

| 文件 | 改动 |
|---|---|
| `execution/stock/SalesDemandPort.java` | 新端口：`List<SalesDemandLine> openSalesItems(from, to)`；ERP 不可用返回 `null` |
| `openapi/client/ErpOpenApiClient.java` | 新增 `GET /api/v1/open/v1/sales/open-items`（复用 HMAC 签名，分页拉全量，上限 2000 行） |
| `openapi` 实现 `SalesDemandPort` 的适配器 | 把 ERP 行映射为 `SalesDemandLine`（materialId = ERP 物料 id = MES `erpMaterialId`） |
| `execution/dto/MrpLine.java` / `MrpResult.java` / `MrpSkip.java` | 两张清单的行模型与汇总 |
| `execution/service/MrpPlanService.java` + impl | 合并 → 展开 → 按物料再合并 → 分 MAKE/BUY |
| `execution/controller/MrpController.java` | `GET /api/v1/execution/mrp/sales-demand?from=&to=`（权限 `exe:workorder`） |
| `yichen-mes-ui/src/views/execution/Mrp.vue` | 新页面「MRP 毛需求」：筛选区间 + 两张表 + 跳过说明 + 「毛需求不减库存」提示 |
| `yichen-mes-ui/src/router/index.ts`、菜单 | 加 `/execution/mrp` |
| 测试 | `MrpSalesDemandFlowTest`（8 例，号段 `9_980_*`）+ ERP `OpenApiSalesItemsTest` |
| 文档 | 本文件 §8 验收记录、`AGENTS.md`、`docs/requirement-plan-design.md` 分段表互链 |

## 5. 测试计划

### 5.1 MES（`MrpSalesDemandFlowTest`）

1. 单层 BOM：销售 100 件成品 → 自制件 100、采购件 = 100 × 单位用量 × (1+损耗)；
2. 多级 BOM：成品 → 半成品（MAKE）→ 原料（BUY），每层按累乘展开，`minLevel` 正确；
3. 两张订单同一物料：数量相加、交期取最早、`orderNos` 两条都在；
4. 同一物料既是 A 件又是 B 件：展开后需求相加（不重复成两行）；
5. 未审核/已关闭订单不产生需求；
6. 顶层物料无 ACTIVE BOM → 按采购件处理 + `notes` 点名，其余行照常；
7. 交期为空的行 → `dateFallback=true`，按订单日期落窗口；
8. ERP 端口返回 `null` → `erpMissing=true` + 提示，不抛错。

### 5.2 ERP（`OpenApiSalesItemsTest` / `SalesOrderDeliveryDateTest`）

1. 一批订单：已审核 1 张有未交、已审核 1 张全交、草稿 1 张 → 只返回未交行；
2. 交期区间筛选生效，区间外不返回；
3. 行交期为空的订单 → 返回 `dateFallback=true` 且 `deliveryDate` 取订单日期；
4. 无 `SCOPE_sales:read` → 403；
5. 新建订单行不填交期 → 落 `order_date`，头冗余 = 行最早交期；
6. 修改行交期 → 头冗余跟着变；
7. 跨租户订单不返回。

## 6. 验收标准

- `mvn test` 全绿（ERP 现有 147 + 新增 7；MES 现有 303 + 新增 8），跑完清理 `label=org.testcontainers=true` 容器；
- 真机：ERP 建销售订单 → 审核 → MES 页面看到两张清单，数量与手算一致；交期缺省行带「按订单日期」标记；
- 浏览器：`/execution/mrp` 筛选、两张表、跳过项、毛需求提示、零 `pageerror` / 零 4xx；
- 文档与 `AGENTS.md` 同步，双仓推送。

## 7. 分段

| 分段 | 内容 | 状态 |
|------|------|------|
| M24-A | 本文：销售订单 → 毛需求（自制件 / 采购件） | 本次 |
| M24-B | 抵减：现库存（跨仓汇总）、采购在途、在制余量 → 净需求 | 待定 |
| M24-C | 落单：建议转子工单、采购建议转请购单（复用 M11-C 推送链路） | 待定 |
| M24-D | 安全库存补货、时间围栏、预测 | 待定 |

## 8. 验收记录

**测试**：ERP 全量 154 tests / 28 类全绿（147 → +7：`OpenApiSalesItemsTest` 4、`SalesOrderDeliveryDateTest` 3）；MES 全量 311 tests / 48 类全绿（303 → +8：`MrpSalesDemandFlowTest`）；跑完清理 `label=org.testcontainers=true` 容器。

**真机**（2026-12-19）：
- ERP 重启触发 `V36` 迁移（`Migrating schema "public" to version "36 - sales order delivery date"`），`sales_order_item` / `sales_order` 出现 `delivery_date` 且索引就位；
- 开发库给 MES 应用（`ak_edc826b5…`）补 `sales:read` scope，签名 GET `/api/v1/open/v1/sales/open-items?from=2026-12-19&to=2027-01-18` 返回 2 行（`SO20261219-001`：`MES-E2E-001` 10 @12-25、`MAT-001` 5 @12-22，`dateFallback=false`，`total` 是字符串 `"2"`）；
- 经 API 建单 `SO20261219-001`（两行交期分别为 12-25 / 12-22）→ 提交 → 审核，**头冗余交期自动取行最早 12-22**；
- MES `GET /api/v1/execution/mrp/sales-demand?from=2026-12-19&to=2027-01-18`：`orderCount=1 / demandLineCount=2 / materialCount=3 / makeCount=2 / buyCount=1`；自制件 `MAT-001 25`（顶层 5 + 展开 20）、`MES-E2E-001 10`，采购件 `MAT-002 35`（10 来自成品、25 来自 MAT-001），`MAT-002` 路径三条（含 `MES-E2E-001 > MAT-001 > MAT-002`），与手算一致。

**浏览器**：`/tmp/pw/browser-m24a.cjs` 27 断言全绿——菜单入口「MRP 毛需求」、路由、毛需求口径提示（「不减库存/在途/在制」+ M24-B 提示）、统计四项、两张表列头与数值、展开路径、来源订单、页脚口径、零 `pageerror` / 零 4xx；截图 `/tmp/m24a-mrp.png`。

**前端**：MES `npm run build` + ERP `npm run build` 均通过。
