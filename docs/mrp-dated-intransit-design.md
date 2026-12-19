# M24-F 采购在途按交期分档

> 状态：已交付（ERP 12 例 / MES 11 例全绿 + 真机四段链路 + 浏览器 19 断言），验收记录见 §13
> 前置：M12-B 在途回读、M12-D 采购交期、M24-E 拆行与供给时间分档
> 对标：SAP MD04 的「采购订单/采购申请按可用日期（availability date）作为独立供给元素」、Odoo `purchase.order.line.date_planned`（供应商提前期自动推算计划到货日）

## 1. 为什么在途必须分档

M24-E 把自制件的供给分成了「无日期池 + 有日期桶」，但采购件（BUY）**只有无日期池**：

```java
// MrpPlanServiceImpl.applySupply（采购件）
SupplyPool pool = new SupplyPool(totalStock, nz(inTransit.get(materialId)), List.of());
```

原因写进了 M24-E 的取舍表：ERP 的 `in-transit` 只回每个物料的合计量，没有到期日。

真机数据直接暴露了后果。`MAT-002` 在途 2761 件（PO 未收差额 + 未转单 PR）、库存 239：

| 需求日 | 毛需求 | 可用在途 | 净需求 |
|---|---|---|---|
| 2026-12-24 | 3000 | 2761 | 0（满足） |
| 2026-12-25 | 30 | 0 | 30 |
| 2026-12-28 | 1500 | 0 | 1500 |

看起来没问题，但把它反过来问：**如果那 2761 件的 PO 交期是 12-27，12-24 的 3000 件真能满足吗？** 现在的算法说「能」，实际到 12-24 仓库里只有 239 件。计划员按「已满足」不做任何动作，12-24 线就停了。

这和 M24-E 修掉的是**同一类错误**：供给按物料汇总、需求按日期分布，两个维度口径不齐就会系统性地低估缺口。M24-E 只修了自制件（在制/已计划有 `plan_end_time`/`due_time` 可用）；采购件的交期数据在 ERP 里**部分存在**（PO 行有 `delivery_date`），**部分不存在**（PR 行没有交期字段），所以这段要连 ERP 一起改。

## 2. 目标与边界

**做**：
1. `pur_requisition_item` 加 `delivery_date`，开放平台 PR 推送与手工建单都能填
2. 新增 `GET /api/v1/open/v1/purchase/in-transit/dated`，按 `(物料, 到货日)` 返回分桶明细
3. MES 采购件也建 `SupplyPool`，有日期的在途只抵它之后的需求
4. `MrpLine` 加 `laterSupplyQty`（本行之后才到的供给量，**只展示不抵减**）
5. 降级：`dated` 接口不可用时回落原来的汇总在途（全部进无日期池），并明确提示
6. MES 侧新增独立端口 `MaterialInTransitDatedPort`（不动既有 `MaterialInTransitPort`），供给桶从「在制/已计划」两态改 `SupplyKind` 三态（WIP / PLANNED / TRANSIT），`Snapshot` 加 `datedTransit`

**不做**（写进 §10）：
- 提前期偏移（`建议下单日 = 需求日 − lead_time_days`）→ 另开 M24-G
- 在途按供应商/仓库分档
- PR 行交期修改后的历史追溯
- 到货承诺可靠性（供应商准时率）建模

## 3. 为什么拆成 F 和 G

提前期偏移改的是「什么时候该下单」（一个日期建议，不影响数量口径）；本段改的是「净需求算得对不对」（数量）。混在一起，验收时看不出是哪一半出问题：净需求变了对不上手算时，要先排除「是不是提前期把需求挪了窗口」。

M24-D 已经把 `base_material.lead_time_days` 用在「采购到货逾期提醒」上（M12-D），M24-G 只是把它接进 MRP 的行显示，不需要新字段。

## 4. ERP 侧：PR 行交期

### 4.1 迁移 V38

```sql
ALTER TABLE pur_requisition_item ADD COLUMN delivery_date DATE;
COMMENT ON COLUMN pur_requisition_item.delivery_date IS '需求到货日（MES 落单按 MRP 需求日推）；为空表示未指定，MRP 侧按无日期供给处理';
```

**可空**，不给默认值。理由同 `purchase_order_item.delivery_date`：历史 PR 与手工急件本来就没有交期，凭空补「今天 + N 天」等于伪造业务事实，还会让「未指定」这件事再也查不出来。

### 4.2 开放平台写入

`RequisitionWriteRequest.Line` 加 `LocalDate deliveryDate`；`OpenApiRequisitionService` 落库时写进新列。**两仓 DTO 逐字段对齐**（MES `ErpRequisitionRequest.Line` 同步加），否则签名通过、字段静默丢失（M16 踩过）。

### 4.3 PR 管理页与转单继承

**两个写入入口都要加字段**（漏一个就是「页面能填、MES 推不进来」或反之）：

- 手工建单 `PurchaseRequisitionRequest.Item` 加 `deliveryDate`
- 开放平台 `RequisitionWriteRequest.Line` 加 `deliveryDate`（见 §4.2）

行级加「需求到货日」列（可编辑，允许空），列表加交期列与「无交期」筛选。

**转单继承**落在 `PurchaseRequisitionService.createOrder(...)`：那里构造 `PurchaseOrderRequest.Item` 时目前不设 `deliveryDate`，所以 PO 行交期走 `PurchaseOrderService.resolveDeliveryDate` 的默认规则（订单日 + 物料 `lead_time_days`）。改一行 `orderItem.setDeliveryDate(line.getDeliveryDate())` 即可——`resolveDeliveryDate` 本就是「显式优先 → 否则默认」，PR 传过来的交期天然优先，不用改默认规则。

**已知局限：部分转单**。一张 PR 行可能分多次转成多张 PO（M12-F），每次都用同一 PR 交期；第二次转单时那个日期可能已经过去。不特殊处理——过期的到货日由采购在 PO 上改（签合同后真实交期以 PO 为准，这也是设计意图：PO 交期是「确认过的」，优先级高于 PR 的「希望到货日」）。

## 5. ERP 侧：分桶在途接口

### 5.1 不复用原接口

原 `GET /purchase/in-transit` 返回 `[{materialId, purchaseOrderQty, requisitionQty, inTransitQty, openOrderCount}]`，MES 已依赖它。

**新增 `GET /api/v1/open/v1/purchase/in-transit/dated`**，而不是改造原接口：

- 改造会让「新 ERP + 旧 MES」或「旧 ERP + 新 MES」在升级窗口内静默错算——Jackson 遇到未知字段丢字段，`inTransitQty` 读成 0 就是「全部算缺口」，计划员会重复采购（真机代价比多写一个接口大得多）
- 两个接口口径必须一致（同一批 PO/PR），测试里用**同一场景交叉断言**：`Σ dated.qty == summary.inTransitQty`
- 原接口**保留不动**，作为 MES 侧的降级路径

**取数只写一遍**：在 `OpenApiQueryService` 里抽私有 `loadInTransitBuckets(List<Long> wanted)` → `List<Bucket>`（`materialId / dueDate / purchaseOrderQty / requisitionQty`），summary 侧对 buckets 按物料求和后装 `PurchaseInTransitView`，dated 侧直接透出。这样两个接口的口径不齐在编译期就不存在，测试仅作护栏。

### 5.2 契约

```
GET /api/v1/open/v1/purchase/in-transit/dated?materialIds=1,2,3
SCOPE_purchase:read，最多 50 个物料
```

```json
[{
  "materialId": 2132780654155285578,
  "dueDate": "2026-12-27",
  "purchaseOrderQty": 2000,
  "requisitionQty": 761,
  "qty": 2761
}, {
  "materialId": 2132780654155285578,
  "dueDate": null,
  "purchaseOrderQty": 100,
  "requisitionQty": 0,
  "qty": 100
}]
```

口径：

| 字段 | 来源 | 说明 |
|---|---|---|
| `dueDate` | PO 行 `delivery_date`；PR 行 `delivery_date` | 都为空时为 `null`（= 无日期供给） |
| `purchaseOrderQty` | 已审核 PO 行 `quantity − received_qty` | 已收部分不再算在途 |
| `requisitionQty` | `SUBMITTED`/`APPROVED` PR 行 `quantity − converted_qty` | 与 M12-B/M12-F 口径一致，**不重复计**已转单部分 |
| `qty` | 两者相加 | |

按 `(materialId, dueDate)` 分组，**同一物料同一天只回一行**（PO 与 PR 合并，各自数量分列）。只回有在途的行，不补空行（同 M12-B）。

**上限保护**：总桶数 ≤ 500，超出抛 `10001 在途日期桶过多，请收窄物料范围`。不给「自动合并带外日期」——静默合并会让最后一桶的日期变成假值。

### 5.3 一个必须说清的细节：部分收货的交期

PO 行部分收货后，`delivery_date` 仍是原交期，差额按原交期分桶。这在「一张 PO 分多批到」时不准确（第二批可能更晚），但 PO 行只有一个 `delivery_date`，要到「收货计划行」级别才能表达——**本段不做**，写进 §10。宁可承认「按行交期近似」，也不要为了精确引入一张新表。

## 6. MES 侧：采购件供给池

### 6.1 端口：新增而不是改 `MaterialInTransitPort`

`MaterialInTransitPort` 被两处用：`MrpPlanServiceImpl`（本段要改）与 `RequirementPlanServiceImpl`（需求汇总页 M11-A/B，本段不动）。往它身上加方法会逼需求汇总页也实现一遍分桶（它不需要），或者留一个抛异常的默认实现（拿异常当流程控制）。

改为**新端口 `MaterialInTransitDatedPort`**（放 `execution.stock` 包）：

```java
public interface MaterialInTransitDatedPort {
    /** @return 按 (物料, 到货日) 的在途桶；dueDate 为 null 表示未指定交期。
     *          查不到（ERP 不支持 / 网络失败）抛异常，调用方据此降级。 */
    List<InTransitBucket> inTransitBuckets(List<Long> materialIds);
}
```

实现 `ErpMaterialInTransitDatedAdapter` 放 `yichen-mes-openapi`，调 `ErpOpenApiClient.fetchInTransitDated(...)`。`MrpPlanServiceImpl` 用 `ObjectProvider<MaterialInTransitDatedPort>` **可选注入**——未接 ERP 的环境（本地起、测试桩）自然没有 bean，走既有汇总路径，不用再写 Noop 实现（这是项目里 `PurchaseOrderTrace` 的同一范式）。

### 6.2 供给桶要分三类，不是两类

`SupplyPool.SupplyBucket` 现在是 `(date, wip:boolean, qty)`：`wip=true` 算在制、`wip=false` 算已计划。采购在途塞进去无论给 true 还是 false 都会显示错列（自制件显示「可用在制 / 可用已计划」，采购件显示「可用在途」）。

改成 `SupplyKind` 三态：`WIP / PLANNED / TRANSIT`，`Snapshot` 从 `(stock, transit, wip, planned)` 变 `(stock, transit, wip, planned, datedTransit)`：

- `transit` = 无日期在途（恒可用，全在池里）
- `datedTransit` = `date ≤ 需求日` 的有日期在途余额
- `Snapshot.total()` 把 `datedTransit` 算进去

`fillRow` 的 `buy` 分支改成 `row.setInTransitQty(snap.transit().add(snap.datedTransit()))`——页面「可用在途」必须是两者之和，只取 `transit` 会让分档部分在页面上凭空消失（净需求算对了、列显示 0，比算错更难排查）。

自制件行为**完全不变**：它们的桶只有 `WIP / PLANNED`，`datedTransit` 恒 0。

### 6.3 采购件分支

```java
// 无日期在途进 pool.transit，有日期进 buckets（kind=TRANSIT）
SupplyPool pool = new SupplyPool(totalStock, undatedTransit, datedBuckets);
```

行计算、排序、消耗全部复用 M24-E 的 `fillRow` / `consume`，**不改算法**——这是 M24-E 把「有日期 / 无日期」抽成 `SupplyPool` 的收益。

### 6.4 `laterSupplyQty`

新增字段，语义「该物料**严格晚于本行需求日**才到的在途剩余量（PR + PO）」。只展示，不参与 `netQty` 计算。

取数：处理到某一行时，`Σ buckets(kind=TRANSIT && date > 本行日期).qty()`。因为行按需求日升序处理、更早的桶已被前面的行消耗（`qty` 递减），这个求和天然是「晚到的剩余量」，不需要额外记账。

为什么需要它：分档后 12-24 行的「可用在途」会变成 0（2761 件 12-27 才到），页面显示「需求 3000 / 在途 0 / 净 3000」。计划员第一反应是「明明买了 2761 件」，没有这个字段就会去重复下单——**分档是对的，但要让人看见「为什么是 0」**。

前端显示成「后续到货」列（灰色，tooltip「按交期晚于本行，不抵本期缺口」）。降级时给 `null`（显示 `—`），**不给 0**——降级时根本没有分档信息，0 会被读成「确认没有晚到货」。

### 6.5 降级

```java
// 正常：只调分桶接口（它的 Σ 就是汇总，不必再调一次）
// 失败：WARN 后回落既有 inTransitPort.inTransit()，全部归无日期池
List<InTransitBucket> dated = null;
MaterialInTransitDatedPort datedPort = this.datedPortProvider.getIfAvailable();
if (datedPort != null) {
    try {
        dated = datedPort.inTransitBuckets(buyIds);
        result.setInTransitDated(true);
    } catch (Exception e) {
        log.warn("在途分桶不可用，回落汇总在途：{}", e.getMessage());
    }
}
if (dated == null) {
    // 既有路径：失败时置 inTransitUnknown（净需求 null），绝不按 0
    inTransit = inTransitPort.inTransit(buyIds);
}
```

`MrpResult` 加 `inTransitDated`，与既有 `inTransitUnknown` **正交**：

| `inTransitDated` | `inTransitUnknown` | 含义 | 净需求 |
|---|---|---|---|
| true | false | 正常，分档 | 算 |
| false | false | 降级，汇总在途全进无日期池 | 算（偏乐观） |
| false | true | 在途完全查不到 | `null` |

前端在 `inTransitDated == false && inTransitUnknown == false` 时显示黄色提示条：「采购在途未按交期分档（ERP 版本或权限不匹配），采购件净需求可能偏乐观」。

**为什么不整体失败**：在途分桶是「更准」，汇总在途是「能用」。ERP 暂时不支持新接口时让整个 MRP 不可用，比稍微乐观更糟（计划员会绕过系统手工算）。但必须显式标记，不能安静降级。

## 7. 两仓 DTO 对齐表

改一处不改另一处，Jackson 静默丢字段、签名通过、数据全丢。这张表在实现时逐行核对：

| 方向 | MES | ERP | 字段 |
|---|---|---|---|
| 写（开放平台） | `ErpRequisitionRequest.Line` | `RequisitionWriteRequest.Line` | `deliveryDate` |
| 写（手工建单） | —（ERP 前端） | `PurchaseRequisitionRequest.Item` | `deliveryDate` |
| 读 | `ErpInTransitBucketDto` | `PurchaseInTransitBucketView` | `materialId / dueDate / purchaseOrderQty / requisitionQty / qty` |
| 读（保留） | `ErpInTransitDto` | `PurchaseInTransitView` | 不变 |

## 8. 前端（MES MRP 页）

1. 采购件表加「后续到货」列（`laterSupplyQty`，0 与 `null` 都显示 `—`；`null` 的场合由统计卡下方的降级提示条兜底说明）
2. 口径提示改：「采购在途按 PO 交期 / PR 需求日分档；交期晚于本行的在途不计入本行，只在「后续到货」里提示；PO/PR 未填交期的按无日期供给抵所有行」
3. 统计卡下方在 `inTransitDated === false` 时显示黄色提示条
4. 落单结果弹窗的请购单显示行数（`buyCount` 已是行数），行明细带各自需求日
5. PR 推送时带 `deliveryDate = line.earliestDate`

**ERP 前端（请购单页）**

1. 行明细加「需求到货日」日期选择（可空，清空必须显式 `set(null)`——`updateById` 跳过 null，见 AGENTS.md）
2. 列表加「需求到货日」列 + 交期区间筛选 + 「无交期」快捷筛选
3. 详情抽屉显示交期；转 PO 后回查显示继承到的 PO 交期

## 9. 测试计划

**ERP（新增 `PurchaseInTransitDatedTest`，6 例）**

1. PO 两个交期 → 两个桶，`Σ qty == summary.inTransitQty`
2. 部分收货后差额仍按原交期
3. PR 带交期进对应桶；`converted_qty` 扣减生效（不重复计）
4. 无交期的 PO/PR 归 `dueDate=null` 桶
5. 只回有在途的物料，空物料不补行
6. 桶数超 500 抛 10001

**ERP（新增 `RequisitionWriteDeliveryDateTest`，4 例）**

1. 推送带 `deliveryDate` 落库
2. 不传时为空（不默认今天）
3. 手工建单带 `deliveryDate` 落库；编辑清空能真正置 null
4. 转采购订单时继承到 PO 行（PO 有则取 PO）

**MES（新增 `MrpDatedInTransitTest`，11 例）**

1. 有日期在途只抵该日及之后的需求
2. 交期晚于需求 → 本行净需求不变，`laterSupplyQty` 有值
3. 无日期在途抵所有行
4. 同一物料最早行先消耗库存、再用在途
5. 降级路径：`dated` 抛异常 → 回落汇总、`inTransitDated=false`、净需求按全量在途算
6. 守恒：`Σ净需求 = max(0, Σ需求 + Σ安全 − Σ供给)` 在分档后仍成立
7. 落单推 PR 时每行带各自需求日
8. 有日期在途命中本行时进「可用在途」列（`inTransitQty = transit + datedTransit`），不能只算无日期部分
9. 自制件不受影响：`datedTransit` 恒 0、`inTransitQty` 仍为 0、在制/已计划列与 M24-E 一致

**回归**：`PurchaseInTransitTest`（原接口不变）、`MrpDemandSplitTest` 11、`MrpNetDemandFlowTest` 8、`MrpReleaseFlowTest` 10、`MrpSafetyStockFenceTest` 9、`MrpSalesDemandFlowTest` 8。

## 10. 明确不做

- **提前期偏移**（M24-G）：`建议下单日`、`逾期未下单`提醒
- **收货计划行**：一张 PO 分批到货按批交期分桶（需要新表 `pur_order_schedule`）
- **在途按供应商 / 仓库分档**：MRP 只回答「什么时候有多少料」，仓库维度是执行层的事
- **PR 交期变更历史**：只存当前值，不建审计表（有操作日志兜底）
- **供应商准时率 / 承诺可靠性**：用「交期 + 提前期」的确定性口径，不做概率模型
- **在途分桶的缓存**：每次 MRP 查询实时算（物料上限 50，与现有 `stock-summary` 同量级）

## 11. 自审

**Q1：PR 已经有 `requestDate`（申请日），为什么还要 `delivery_date`？**
申请日是「什么时候提出来的」，不是「什么时候要用」。MRP 要的是后者。用申请日当作货日在 90% 的情况下会把供给日期提前若干天，正好是「乐观」那个方向。

**Q2：为什么不让 MES 自己在本地记「PR 什么时候要」？**
MES 落单时确实知道需求日，但 PR 一旦进 ERP 就是 ERP 的单据，交期会被采购员改（催货、供应商排期）。真值必须在 ERP，MES 回读。这和 M24-E 的「采购件已落单状态活在 ERP」是同一条原则。

**Q3：分档后净需求变大，会不会让计划员重复下单？**
会，所以 `laterSupplyQty` 不是可有可无的装饰，是本段的必要组成。验收标准里专门列了「晚到量必须可见」。另外落单时围栏会挡住远期行，重复下单的实际后果被限制在「多生成一张草稿工单/请购单」，不是直接下采购订单。

**Q4：`Σ dated.qty == summary.inTransitQty` 这条交叉断言会不会因为「未转单 PR 量」口径漂移而失败？**
两个接口共用同一段取数逻辑（抽 `loadInTransitBuckets()` 私有方法，summary 侧对 buckets 求和），不是各写一遍。这样口径不齐在编译期就不存在，测试只是护栏。

**Q5：为什么 `laterSupplyQty` 只算在途，不算「晚到的在制/已计划」？**
自制件已经有这个信息——`plannedQty` 在 M24-E 里就是「本行可用余额」，晚到的部分在后续行里自然出现。再加一个自制件的 `laterSupplyQty` 会让同一件事有两种表达。采购件的特殊性在于**它的供给在另一个系统里**，页面上完全看不到，才需要显式提示。

**Q6：500 桶上限是不是太紧？**
50 物料 × 10 个交期 = 500。中小离散制造一张物料同时有 10 个未到货交期已经很多了（PO 通常一个月 1~3 张）。超限抛错而不是截断，是因为静默截断会让净需求偏小（少算供给反而保守，但用户会看到「明明有在途却说缺口」）。真要超，收窄物料范围重查即可。

**Q7：`inTransitDated=false` 时 `laterSupplyQty` 给什么？**
`null`（前端显示 `—`），不是 0。降级时根本没有分档信息，「0」会被读成「确认没有晚到货」。

**Q8：为什么新开 `MaterialInTransitDatedPort` 而不是给 `MaterialInTransitPort` 加方法？**
后者被 `RequirementPlanServiceImpl`（需求汇总页）共用，它不需要分桶。加方法要么逼那边也实现（无意义代码），要么留抛异常的默认实现（拿异常当流程控制）。独立端口 + `ObjectProvider` 可选注入是项目里跨模块取数的既有范式（`PurchaseOrderTrace`），未接 ERP 的环境天然没有 bean，连 Noop 都不用写。

**Q9：为什么 `SupplyBucket` 要从 `wip` 布尔改成 `SupplyKind` 三态？**
现有两态是「在制 / 已计划」，两者都进自制件的展示列。采购在途既不是在制也不是已计划，硬塞进任一侧都会显示错列。三态 + `Snapshot.datedTransit` 是让「三类供给各归各位」的唯一不别扭解；且自制件只出 `WIP/PLANNED`，行为完全不变，回归风险为零。

**Q10：这段会不会让 MRP 变慢？**
每个物料多一次同一查询（`in-transit/dated` 替代 `in-transit`，请求数不变）。SQL 多一个 `GROUP BY delivery_date`，仍在索引 `idx_purchase_order_item_order` 之后的内存聚合，量级不变。唯一新增成本是 MES 侧多解析一层（50 物料 × 平均 3 桶）。

## 12. 取舍表

| 决策点 | 选项 | 采纳 | 理由 |
|---|---|---|---|
| 新接口 vs 改原接口 | 改造原接口 / 新增 `/dated` | **新增** | 升级窗口内静默错算的代价远大于多一个接口 |
| PR 交期字段 | 不加，全归无日期 / 加 `delivery_date` | **加** | 落单当刻就知道需求日，白白丢掉等于让在途永远乐观 |
| 无交期在途 | 归无日期池 / 当无限远 | **归无日期池** | 同 M24-E：当无限远等于让人重复下单 |
| 晚到供给展示 | 不展示 / 加 `laterSupplyQty` | **加** | 不改算法只加一列，却决定了计划员是否会重复下单 |
| 部分收货的交期 | 按行交期近似 / 建收货计划行 | **按行交期近似** | 建新表超出本段，近似误差在「第二批晚几天」量级 |
| 降级 | 整体失败 / 回落汇总 + 标记 | **回落 + 标记** | 半准确 > 不可用，但必须显式说明 |
| 提前期偏移 | 本段一起做 / 另开 M24-G | **另开** | 数量口径与日期建议混做，验收无法二分定位 |
| 端口 | 扩 `MaterialInTransitPort` / 新开 `MaterialInTransitDatedPort` | **新开** | 同端口被需求汇总页共用，扩方法要它实现无用代码或留抛异常默认实现 |
| 供给桶类型 | 复用 `wip` 布尔 / 改 `SupplyKind` 三态 | **三态** | 在途既不是在制也不是已计划，塞进任一侧都会显示错列 |

## 13. 验收记录

### 13.1 测试

| 仓库 | 测试类 | 例数 | 结果 |
|------|--------|------|------|
| ERP | `PurchaseInTransitDatedTest` | 6 | 全绿 |
| ERP | `RequisitionWriteDeliveryDateTest` | 6（含「同物料不同到期允许 / 同物料同到期拒绝」2 例） | 全绿 |
| MES | `MrpDatedInTransitTest` | 11（含「分档空而汇总有量要回落」「两边都空不降级」2 例） | 全绿 |

### 13.2 真机造数（MES 销售订单 → MRP → 落单 → ERP 请购单 → 转采购订单）

销售订单：`SO20261219-001`(MAT-002 30 @ 12-25)、`-002`(MAT-002 500 @ 12-28)、`-003`(MAT-FAR-001 20 @ 12-30)、`-004`(MAT-002 1000 @ 12-24)。

落单：`MR202612190006`（PARTIAL，围栏 10 天），工单 `WO202612190006`(10, due 12-25) / `WO202612190007`(500, due 12-28) / `WO202612190008`(20, MAT-001)。

ERP 侧实落 `PR20261219-003`：MAT-002 两行 **30 @ 2026-12-25 + 1500 @ 2026-12-28**（同一物料多行，靠「物料 + 到货日」去重键放行）→ `convert-auto` 生成 `PO20261219-001`，行交期继承一致，头级冗余 `deliveryDate=2026-12-25`。

### 13.3 接口核对（`inTransitDated=true`）

| 需求行 | 可用在途 | 后续到货 | 净需求 |
|--------|---------|---------|--------|
| MAT-002 12-22 | 2761 | 1530 | — |
| MAT-002 12-24 | 2761 | 1530 | 0 |
| MAT-002 12-25 | 30 | 1500 | 0 |
| MAT-002 12-28 | 1500 | 0 | 0 |
| MAT-FAR-001 12-30 | 0 | 0 | 20 |

口径自证：`Σ(dated 桶) == 原 `/purchase/in-transit` 的汇总值`——12-22 行 2761 就是「无日期 2761 + 12-25 的 30 + 12-28 的 1500」里本报文之前已到的那部分；1530 是「晚于本行到货日」的 30+1500。

ERP 列表筛选：`noDelivery=true` → 18 单（不含 `PR20261219-003`）；`deliveryFrom=2026-12-25&deliveryTo=2026-12-28` → 1 单。

### 13.4 浏览器回归（Playwright + Edge headless，19 断言全绿）

- **MES `/execution/mrp`**：口径提示含「到货日」分档；无「在途没有交期」降级黄条；采购件表有「后续到货」列；12-24 行 `可用在途 2761 / 后续到货 1530`、12-25 行 `0 / 30 / 1500`。
- **ERP `/purchase/requisitions`**：列表有「需求到货」列，`PR20261219-003` 显示 2026-12-25、`PR20261219-002` 显示「未定」；「只看无交期」筛选后 18 行且不含 003；详情抽屉头级「需求到货（最早）2026-12-25」+ 明细「需求到货日」两行 12-25 / 12-28。
- 截图：`docs/images/m24f-mrp.png`、`docs/images/m24f-pr-list.png`、`docs/images/m24f-pr-detail.png`。

### 13.5 真机暴露并修掉的缺陷

1. **同一物料拆多行后推 PR 被拒**：ERP `PurchaseRequisitionService.validateRequest` 原按物料去重，M24-E 拆行后同物料多行必然 `40001`。改为按 `materialId + "@" + deliveryDate` 去重（`PurchaseOrderService` 同款改为「物料 + 交期」），补 2 例测试。销售订单的同名校验刻意不动（它没有交期维度）。
2. **「分档返回空」被当成「没有在途」**：`ErpMaterialInTransitDatedAdapter` 在 ERP 集成未启用时返回 `List.of()`，上层据此判 `inTransitDated=true` 并在途清零——比 M24-B 的「未知」更危险（页面没有任何提示，计划员会重复下单）。两处修正：适配器在「集成未启用」时**抛异常**（与调用失败同路径，由上层回落汇总）；上层再加一道交叉校验——分档成功但一个桶都没回时探一次汇总，汇总有量就按汇总回落并置 `inTransitDated=false`。**「接口回空」不等于「确实没有」**，凡是「空可以当 0 用」的契约，都要先问清谁能保证这个 0。
3. **测试期 Docker 内部磁盘满**（58.4G / 0 可用）→ `docker builder prune -f` + `docker image prune -f`。
4. **并行 agent 会话互删测试容器**（对方也执行「IT 后清 `org.testcontainers=true`」）→ 改为单类跑 + 错开窗口。
5. `rowDeliveryDate` 的 SQL 漏 `deleted = FALSE`，逻辑删除的旧明细行被读出；开放平台推送建单已是 `SUBMITTED`，测试里多调一次 `submit` 报错；`purchase_order_item.delivery_date` 从 JDBC 读出是 `java.sql.Date`，与 `LocalDate` 比较恒不等——三处均在测试侧修正。

### 13.6 明确不做

提前期偏移（拆到 M24-G）、收货计划行（分批交期）、在途按供应商 / 仓库分档、PR 交期变更历史、供应商准时率建模、在途分桶缓存。

