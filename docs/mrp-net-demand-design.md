# MRP 净需求抵减（M24-B）设计

> 目标：把 M24-A 的毛需求变成计划员真正要下单的数字——**「仓里有的、路上有的、车间里正在做的，都不该再买/再开」**。
> 对标：SAP `MD04` 的「库存/采购订单/生产订单」供给行抵减（Verfügbarkeit）、Oracle MRP 的 `On-hand / Scheduled Receipts`、用友/金蝶「需求汇总 → 净需求」、Odoo `mrp` 的 `free_qty + incoming − outgoing`。

## 1. 为什么现在做

M24-A 只出毛需求，页面自己都写着「不减库存/在途/在制」。照毛需求下单等于把仓库里已有的货再买一遍、把已下达的工单再做一遍。净需求是 MRP 唯一可执行的输出，也是 M24-C 落单的直接输入。

## 2. 目标与非目标

**目标**

- ERP 开放平台新增「按物料批量读库存汇总」读接口（现库存是供给的第一来源，现有 `/inventory/stocks` 只能单物料分页查，逐物料调 100 次不现实）；
- MES 在毛需求基础上抵减三类供给，输出净需求；每行保留毛需求 / 库存 / 在途 / 在制 / 净需求五个数，可核对；
- 「未知」与「0」严格区分：库存/在途查不到时净需求置为**未知**，不能拿毛需求冒充净需求。

**非目标（本分段不做）**

- 不按日期分桶（在途接口没有交期，做半套分桶比不做更误导）→ M24-D 时间围栏；
- 不抵安全库存、不做预测、不做批量策略/订货点 → M24-D；
- 不落单（不生成工单/请购单）→ M24-C；
- 不做跨仓调拨建议、不做替代料。

## 3. 供给三源与口径（唯一权威，页面不得重算）

| 供给 | 来源 | 适用行 | 口径 |
|------|------|--------|------|
| 现库存 | ERP `inv_stock` 跨仓跨批汇总 | MAKE + BUY | 只算 `quantity`（非限制，SAP LABST）；`qc_qty` / `blocked_qty` **不算可用**（M14 三列语义）；**不扣 `locked_qty`**，与 ERP 库存台账「可用量」列同口径 |
| 采购在途 | ERP `/purchase/in-transit`（M12-B） | 仅 BUY | 已审核 PO 未收货 + 未转单 PR |
| 在制余量 | MES `wo_order` | 仅 MAKE | `plan_qty − produced_qty − scrap_qty`，下限 0；只算 **RELEASED / IN_PROGRESS / ON_HOLD** |

### 3.1 为什么 MAKE 不算在途、BUY 不算在制

在途是「买这个物料」的在路上；在制是「做这个物料」的在车间。一张自制件的在途（若有）通常是外协或误录，抵进来会让计划员以为「料快到了」其实没人做；采购件同理。宁可不抵，也不跨语义抵——少抵最多多买一点，错抵会让产线断料。

### 3.2 为什么 MAKE 抵「成品库存」

仓里已有成品就不必再产，这是 SAP 独立需求抵可用库存的核心。MAKE 行库存直接抵减，与 BUY 同一公式。

### 3.3 在制只算已下达工单

`CREATED / SCHEDULED` 未下达，工单可能永远不放下去，算供给等于用「计划」抵「需求」；`COMPLETED / CLOSED / CANCELED` 不再产出。已下达三态才是真实在制。

### 3.4 不给需求分桶时的时间限制（必须写进页面）

M24-B **不按交期分桶**：一张 60 天后才到的在途，也会抵掉本周要交的订单。数据上无法修正（在途接口无交期字段），所以页面必须显式提示「供给未按时间分桶，远期货也会抵近期缺口，请结合交期人工复核」。M24-D 补时间围栏后再撤掉这句提示。

### 3.5 净需求公式

```
供给 = 现库存 + (BUY ? 采购在途 : 0) + (MAKE ? 在制余量 : 0)
净需求 = max(0, 毛需求 − 供给)
```

供给按原值展示（允许大于毛需求，页面据此看出「超供」），`netQty` 下限 0。

## 4. 未知处理（本分段最容易出错的地方）

| 场景 | 标记 | 行级表现 |
|------|------|----------|
| ERP 未启用 / 销售需求拉取失败 | `erpMissing=true` | 整页空白 + 提示（M24-A 既有行为） |
| 库存汇总查询失败（超时/签名/5xx） | `stockUnknown=true` | 全部行 `netQty=null`，`unknownReason=STOCK` |
| 在途查询失败 | `inTransitUnknown=true` | 仅 BUY 行 `netQty=null`，`unknownReason=IN_TRANSIT`；MAKE 行照常 |
| 页面同时存在两类未知 | 两个标记都置 | 按上述优先级 |

**为什么 `netQty=null` 而不是 = 毛需求**：等于毛需求会被读成「库存 0」，计划员照此下单就是重复采购。未知必须显示「—」，让人去查 ERP 再决定。

## 5. 接口契约

### 5.1 ERP 新增

```
GET /api/v1/open/v1/inventory/stock-summary?materialIds=1,2,3
scope: inventory:read，materialIds 去重后最多 50 个（超出抛 10001）
→ [{ materialId, availableQty, qcQty, blockedQty }]   // 只回有台账行的物料
```

- 一次 SQL 按 `material_id IN (...)` 分组求和，不逐物料查；
- 只回有台账的物料：**查不到 = 结存 0**（与「缺失单号不补空行」不同——库存天然可以没有行，这是业务语义不是缺失）；
- `qcQty/blockedQty` 一并返回，页面可解释「仓里有货但都在质检/冻结」。

### 5.2 MES 新增

```
GET /api/v1/execution/mrp/net-demand?from&to      // 权限 exe:workorder，参数规则同 M24-A
→ MrpResult（与毛需求同构），每行多：
   stockQty / inTransitQty / wipQty / supplyQty / netQty / unknownReason
```

- 内部流程：`salesDemand(from,to)` 展开 → 收集全部 materialId（≤ 分批调用）→ 库存汇总 + 在途（仅当存在 BUY 行）→ 在制（本地一次 `IN` 查询）→ 逐行抵减；
- 库存/在途按 **50 个一批**分批调用，最多 20 批（1000 物料），超限抛 10001；
- 毛需求与净需求**共用同一个展开函数**，不得各写一套。

## 6. 前端

`/execution/mrp` 页面加口径切换（毛需求 / 净需求），不新增菜单：

- 净需求模式列：毛需求 / 库存 / 在途（仅采购件列显示）/ 在制（仅自制件列显示）/ 净需求 / 状态（缺口·满足·未知）；
- 默认「只看缺口」（`netQty > 0`）开关打开；关闭可看已满足行；
- 统计卡：需求物料数 / 有缺口 / 已满足 / 未知；
- 顶部警示条改为「净需求：已抵减现库存 + 采购在途 / 在制余量；**未按时间分桶**」（毛需求模式保留原提示）。

## 7. 测试计划

**ERP（`OpenApiStockSummaryTest`）**

1. 多仓多批汇总正确，QC/冻结单独返回且不进 available；
2. 不存在的物料不出现在结果里；
3. 超过 50 个抛 10001；
4. 空 materialIds 返回空列表。

**MES（`MrpNetDemandFlowTest`）**

1. BUY 行抵库存 + 在途，MAKE 行抵库存 + 在制（各自不抵对方）；
2. 在制只算 RELEASED/IN_PROGRESS/ON_HOLD，SCHEDULED/COMPLETED/CANCELED 不计；
3. 在制余量扣除已完工与报废，下限 0；
4. 供给大于毛需求 → `netQty=0`、`supplyQty` 保留原值；
5. 库存查询失败 → 全部行 `netQty=null`、`stockUnknown=true`；
6. 在途查询失败 → 仅 BUY 行未知，MAKE 行正常；
7. 无 BUY 行时不调用在途接口（避免无谓请求）；
8. 毛需求接口结果不受影响（回归）。

## 8. 验收口径

- ERP 全量测试 + MES 全量测试全绿；
- 真机：造库存/在途/在制各一笔，页面净需求逐行与手算一致；
- 浏览器：口径切换、只看缺口开关、未知提示、表格列正确；
- 文档：本文件 §9 补验收记录，两仓 `AGENTS.md` 同步。

## 9. 验收记录（2026-12-19）

### 9.1 测试

| 仓 | 类 | 结果 |
|----|----|------|
| ERP | `OpenApiStockSummaryTest`（4 例） | 全绿 |
| ERP | `PurchaseInTransitTest`（3 例，新增 1 例部分转单） | 全绿 |
| ERP | 全量 | 159 例 / 29 类，全绿 |
| MES | `MrpNetDemandFlowTest`（8 例） | 全绿 |
| MES | 全量 | 319 例 / 49 类，全绿 |
| MES | `npm run build` | 通过（11.57s） |

### 9.2 真机（ERP 18080 / MES 18081 / MES 前端 5174）

存量单 `SO20261219-001`（`MES-E2E-001` 10 件、`MAT-001` 5 件）+ 验收单 `SO20261219-002`（`MES-E2E-001` 500 件，`APPROVED`）：

| 物料 | 类型 | 毛需求 | 现库存 | 采购在途 | 在制余量 | 供给 | 净需求 |
|------|------|--------|--------|----------|----------|------|--------|
| MES-E2E-001 | MAKE | 510 | 112 | — | 311 | 423 | 87 |
| MAT-001 | MAKE | 1025 | 264 | — | 0 | 264 | 761 |
| MAT-002 | BUY | 1535 | 244 | 327 | — | 571 | 964 |

- 库存与库表对账一致：`MES-E2E-001` = 1+21+73+17 = 112；`MAT-001` 16 行合计 264；`MAT-002` 5 行合计 244（跨仓跨批求和，QC/冻结不计）。
- 在制：`SELECT SUM(GREATEST(plan_qty-produced_qty-scrap_qty,0))` = 311，只含 RELEASED/IN_PROGRESS/ON_HOLD。
- 在途：PO 未收 264+6=270 + PR 未转 47+10=57 = 327。
- 统计：`orderCount=2 / demandLineCount=3 / materialCount=3 / makeCount=2 / buyCount=1 / shortageCount=3 / satisfiedCount=0 / unknownCount=0 / stockUnknown=false / inTransitUnknown=false`。
- 在制确实参与抵减：不算在制时 `MES-E2E-001` 净需求应为 398，实际 87，差额 311 即在制。
- MAKE 行 `inTransitQty=null`、BUY 行 `wipQty=null`，口径未串。

### 9.3 真机发现的两个缺陷（已修）

1. **MES 应用缺 `purchase:read` scope** → `/purchase/in-transit` 返回「无权限访问」，MES 按设计降级为「在途未知」（`inTransitUnknown=true`、BUY 行 `netQty=null`）。**部署时必须确认 MES 应用 scopes 含 `inventory:read,purchase:read,sales:read,base:read`**，少一个只会表现成「净需求是未知」，不会报配置错。
2. **ERP 在途把已转单的请购量重复计入**（M12-B 遗留）：`OpenApiQueryService.purchaseInTransit` 对 PR 行按 `quantity` 全量求和，而 M12-F 部分转单后 `converted_qty > 0`，已转部分既在 PR 全量里、又在 PO 未收差额里。真机 `MAT-002` 因此在途 364（应 327），净需求被低估 37。改为按 `quantity - converted_qty` 的剩余量计（剩余 ≤ 0 的行不计），并补 `PurchaseInTransitTest` 第三例锁死。

### 9.4 浏览器回归

（见下方小节，脚本 `/tmp/pw/browser-m24b.cjs`）

- 净需求口径默认选中、只看缺口默认开、已满足行默认隐藏；
- 切到毛需求口径后层级/展开路径列仍在，切回净需求列正确；
- 未知提示条：在途权限缺失时显示 BUY 行未知，恢复权限后消失；
- 统计卡与表格数字一致，无 `pageerror`、无 4xx。
