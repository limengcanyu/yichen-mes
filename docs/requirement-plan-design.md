# 跨工单净需求与采购建议（M11-A）设计

> 目标：把散在每张工单 BOM 里的采购件需求汇总成一张「需求 / 供给 / 净需求」清单，直接回答计划员和采购的两个问题——**这段时间总共要多少料、现在还要买多少**。
> 对标：SAP 的 `MD04`（库存/需求清单）与 MRP 运行产出的采购申请、Oracle 的 MRP Workbench、用友/金蝶的「采购建议」、Odoo 的补货规则（reordering rule）。

## 1. 为什么现在做

M10-B 之后，单张 BOM 已经能按数量逐层炸开，M8-B3 也管住了「下达时点够不够」。但这两个都只有一个工单的视角：计划员想知道「下周要开的 8 张单加起来，`MAT-001` 要 105 个、仓里只有 80，得买 25」，现在只能一张张点开相加。

需求汇总这件事在主流系统里是 MRP 的第一层产出（需求 → 供给 → 净需求 → 采购申请），而 MES 手里正好有全部输入：工单（需求）、多级 BOM（展开口径）、领料单（已消耗）、ERP 结存（现存供给）。缺的只是一次汇总。

## 2. 口径（唯一权威，禁止页面重算）

### 2.1 需求（Demand）

- 需求池 = 状态属于 `CREATED / SCHEDULED / RELEASED / IN_PROGRESS / ON_HOLD` 的工单（已完工、已关闭、已取消都不再产生需求），可选按 `plan_start_time` 区间收窄；
- 每张工单用**自己的 BOM**（`wo_order.bom_id`，为空则取产品的 ACTIVE BOM）调用 `BomService.explode(bomId, planQty)`；
- 公式完全复用 `BomQty.demand`（`qtyPer × planQty ÷ baseQty × (1 + lossRate)`）与多级展开的逐层累乘，**不在这里另写一遍**——BOM 展开页、领料建议、齐套校验、本报表共用同一口径；
- **只取 `level = 1` 的 `BUY` 行**。深入半成品下的采购件挂在那个自制件自己的工单上，父单再算一遍就是同一份需求算两次（父子双算）。这正是 MRP 的规则：自制件先变成计划订单/生产订单，再由**那张订单**产生它自己的原料需求；
- 工单引用的 BOM 是**下达时的版本快照**，即使它后来被归档，也照常按这个版本展开（SAP 同样按订单上的 BOM 展开，不因主数据升版而变）；
- 自制件（有 ACTIVE BOM 的组件）若在整个未完工工单池里**没有对应工单**，它的采购件需求就无处归属 → 进 `skipped`（`MAKE_NO_ORDER`），点名提示去工单页「展开子工单」；
- 工单没有任何可用 BOM → `skipped(NO_BOM)`，展开异常 → `skipped(BOM_ERROR)`，都不凭空造需求。

### 2.2 供给（Supply）

1. **已发料净额**：Σ(`issue_qty − returned_qty`)，只算 `wo_material_issue.status = ISSUED` 且行 `status = ISSUED` 的领料单。红冲（`REVERSED`）、取消（`CANCELED`）、草稿都不算。倒冲自动生成（`BACKFLUSH`）的领料单同样是 `ISSUED`，照常计入。
2. **ERP 结存**：`MaterialStockPort.onHandQty`（默认领料仓），未知一律 `null`。

为什么两个都要：BOM 需求是「全量应该用多少」，已发料是「其中已经出库扣过账的」，ERP 结存是「仓里还剩多少」。所以真正的缺口是

```
openDemand = max(0, demand − issuedNet)      // 还没出库的需求
net        = max(0, openDemand − onHand)     // 其中仓里拿不出来的部分 = 要买的量
```

若只用 `demand − onHand`，已领的料会被算两遍（出库时库存已经减过了）。

### 2.3 库存未知

`onHand = null`（ERP 没开、超时、物料没结存记录）时：`net = null` + `unknown = true`，计入 `unknownCount`，**不算缺料**。理由与齐套校验一致：ERP 抖一下不能变成「全厂要采购」。

### 2.4 建议采购

- 建议采购量 = `net`（4 位小数）；
- 建议金额 = `net × md_material.purchase_price`，没有采购价则 `null`（不拿 0 冒充）；
- 汇总：`lineCount / shortageCount / unknownCount / amountTotal`。

## 3. 数据模型

**不新增表**。全部输入都已存在（`wo_order`、`base_bom*`、`wo_material_issue*`、`md_material`、ERP 结存），本组件是纯计算视图。

不落表的原因：MES 不做采购执行，落一张「采购建议表」但没有单据能推进它，只会变脏数据。采购建议以 CSV 导出交给采购/ERP，是可追溯的落地方式；将来真要在 MES 里生成请购单，再补 `plan_purchase_req` 头行表与状态机。

## 4. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/execution/requirements` | `exe:workorder` | 查询参数：`statuses`（多值，默认未完工五态）、`from`/`to`（计划开工时间，可选）、`onlyShortage`（默认 false） |

响应（真机实测值，20 张未完工工单、MAT-002 需求 514、已发 10、结存 90）：

```json
{
  "lineCount": 1, "shortageCount": 1, "unknownCount": 0, "orderCount": 20,
  "amountTotal": 125.00,
  "lines": [
    {"materialId":"2128703411397332993","materialCode":"MAT-001","materialName":"不锈钢螺丝 M8",
     "unit":"个","demandQty":105.0000,"issuedQty":0.0000,"onHandQty":80.0000,
     "openDemandQty":105.0000,"netQty":25.0000,"purchasePrice":5.0000,"amount":125.0000,
     "orderCount":1,"unknown":false}
  ],
  "skipped": [{"orderDocNo":"WO202612160002","reason":"NO_BOM","message":"工单未配置 BOM，未计入需求"},
              {"materialCode":"MAT-001","reason":"MAKE_NO_ORDER","message":"自制件 MAT-001 还没有未完工工单…"}]
}
```

权限沿用 `exe:workorder`（同一批工单数据，不新增权限种子，避免 id 冲突）。

## 5. 页面

执行组新增「需求汇总」`/execution/requirements`：

- 筛选：状态多选（默认未完工五态）、计划开工时间范围、只看缺料开关、查询、导出 CSV；
- 顶部四个统计：涉及工单、物料行数、缺料行数、建议采购金额；
- 表格：物料编码 / 名称 / 单位 / 需求 / 已发 / 结存 / 未出库需求 / 净需求（缺料）/ 采购价 / 建议金额 / 涉及工单数；缺料行红色，库存未知显示「库存未知」tag；
- 底部 `skipped` 提示（哪些工单没算、为什么）。

导出口径：裸数字（不加千分位）、UTF-8 BOM、RFC 4180 转义——金额要能在 Excel 里直接求和。

## 6. 测试清单（`RequirementPlanTest`，号段 `9_920_*`，9 例）

| 用例 | 断言 |
|---|---|
| 只算成品下的直接采购件 | 需求 = 逐层累乘（含损耗）；半成品下的螺栓不进父单；半成品无工单报 `MAKE_NO_ORDER` |
| 半成品已有子工单 | 螺栓只来自半成品工单（20 × 3 = 60），不再报 `MAKE_NO_ORDER` |
| 工单引用的 BOM 已归档 | 需求照常按该版本展开，不落 `NO_BOM` |
| 同物料多工单 | 需求相加，`orderCount = 2` |
| 已发料扣减 | `issuedQty` 正确，`openDemand = demand − issued`，净需求与建议金额相应减少 |
| 红冲领料 | 不计入 `issuedQty` |
| 库存充足 | `net = 0`，`onlyShortage=true` 时该行不出现 |
| 库存未知 | `net = null`、`unknown = true`、不进 `shortageCount` |
| 无 BOM 工单 + 完工工单 | 无 BOM 进 `skipped(NO_BOM)`；`COMPLETED/CLOSED/CANCELED` 不进需求池 |

实测 MES 152 → 161 个 `@Test` / 28 类。

## 7. 验收标准

1. `mvn -pl yichen-mes-admin -am clean package` 全绿（161 tests），`npm run build` + `vue-tsc --noEmit` 通过；
2. 真机：`GET /execution/requirements` 的 `demandQty` 与独立 SQL 核算一致（20 张未完工单、MAT-002 需求 514 = 464 显式 BOM + 50 由产品 ACTIVE BOM 兜底的工单）；ERP 补结存 90 后 `onHandQty = 90`、`openDemand = 504`、`net = 414`、`amount = 1324.8`（采购价 3.2）；已发料 10 来自 M10-A 的倒冲领料单；
3. 浏览器：17 条断言全 PASS（菜单、统计 20、净需求 414、结存 90、只看缺料、状态筛选、导出 CSV 的 BOM 与 12 列、0 pageerror）；
4. `AGENTS.md` / `README.md` / 本文件同步。

## 8. 风险与代价

| 风险 | 说明 | 处理 |
|---|---|---|
| N 张工单 = N 次展开 | 每张工单跑一次 `explode`，每次都查 BOM 树 | 一期工单量小（<200）；真机计时，超过 1s 再考虑缓存/预聚合 |
| 结存是「此刻」的 | 不按需求日期分批，等于「当前时点缺口」 | 文档写明口径；按日期分批是 MRP 时间栅栏，见 §9 |
| 在途采购看不到 | MES 没有采购数据 | `net` 是「不低于这个量」的下界，ERP 采购审批时自行扣在途 |
| 只查默认领料仓 | 与齐套校验一致 | 多仓领料前先改端口签名 |
| 已发料依赖领料单状态机 | 状态算错会虚增需求 | 只认行/头双 `ISSUED`，红冲与取消都排除，测试覆盖 |
| 父子双算 | 父单把半成品下的采购件也算了，子单又算一遍 | 只取 `level = 1` 的 `BUY` 行，测试固化 |
| 时间窗口与子单错位 | 子单不在窗口内时，它的采购件需求两头都不算 | 窗口语义是「工单计划开工日」，子件需求归属子单，页面提示 `MAKE_NO_ORDER` 之外不再兜底 |

## 8.1 与 M24-A（销售订单驱动 MRP 毛需求）的分工

净需求（本文）与 MRP 毛需求（`docs/mrp-sales-demand-design.md`）是**两条互补链路**，不要混用：

| 维度 | 本文：跨工单净需求（M11-A/B） | M24-A：销售订单驱动毛需求 |
|------|------------------------------|---------------------------|
| 需求源 | **已下达/在建工单**的未完工量 | **ERP 已审核销售订单**的未交量 |
| 抵减供给 | 抵减（结存 + 采购在途） | 不抵减（毛需求） |
| 用途 | 回答「已接的单还缺什么料、要不要下单」 | 回答「客户订单要变成什么工单和采购」 |
| 落单 | 可「生成请购单」推 ERP（M11-C） | 本分段不落单（M24-C 再做） |

两者都调 `BomService.explode`，用量与损耗口径天然一致；将来 M24-B 抵减时复用本文的「结存未知 / 在途未知」处理方式（未知不能当 0）。

## 9. 不做（差距登记）

- 批量取整 / 最小起订量 / 安全库存：`md_material` 没有这些字段，要做得先在 ERP 主数据加字段再同步；
- 提前期与时间栅栏（按需求日期分批的期段视图）、净改变式 MRP；
- 在途采购、计划订单落库、MRP 运行历史；
- ~~采购建议回写 ERP 或生成请购单~~：已由 M11-C 实现（`POST /execution/requirements/push` → ERP `purchase/requisitions`，见 `docs/purchase-requisition-push-design.md`），仍是「人点确认才推」，不做自动下单；
- 按仓库 / 批次 / 供应商维度汇总。
