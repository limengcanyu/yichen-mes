# MES 自制件生产批量（最小生产量 + 舍入倍数，M117）

> 承 M115 留下的另一半：M115 只对**采购件**做批量取整，自制件的建议量仍是净需求原值。
> 本期把「最小生产量 / 舍入倍数」补齐，让自制件落单的工单量也按生产批量取整。
> 字段与语义对标 SAP `MARC-MINLOS`（最小批量）/ `MARC-LOSFX`（舍入值）；Odoo 对应
> `product.template` 的 `manufacturing lead time` 之外没有等价字段，用 BoM 的批量参数近似。

## 0. 结论

1. **生产批量是独立字段，不复用采购批量**：同一个物料要么自制（有生效 BOM）、要么采购；将来加/删 BOM 会切换归类，两套字段各自管一边，互不污染。ERP 侧新增 `min_production_qty` / `production_rounding`（对标 `MINLOS` / `LOSFX`），MES 镜像两列。
2. **取整顺序与 M115 完全一致**：先按舍入倍数向上取整，再抬到最小生产量。需求 37、最小生产量 65、舍入 10 → 40 → 65；若反序（先抬最小生产量 65，再按 10 取整）会得 70，比产线要求的多 5。
3. **建议量复用 `lotSizingQty` 一个字段**，两类件的语义统一为「建议下单 / 开工量」；参数回显另立 `minProductionQty` / `productionRounding`，页面 tooltip 才能说清是「按舍入 10、最小 20」还是「按起订 500、倍数 300」。
4. **落单：工单 `plan_qty` 改用建议量**，备注写清取整依据；快照指纹已经在用 `orderQty()`（M115），自制件自动覆盖，不需要再改。
5. **净需求 0 / 供给未知不抬升**：净需求 0 的行不能被「最小生产量 20」抬成 20，否则「已满足」的件会被排产。

## 1. 现状与缺口

| 位置 | 现状 | 缺口 |
|---|---|---|
| ERP `base_material` | `min_order_qty` / `order_multiple`（M114，采购用） | 无生产批量字段 |
| ERP 物料导入 | 15 列（M114 扩到 15） | 缺两列 |
| MES `md_material` | `min_order_qty` / `order_multiple`（V58 镜像） | 无生产批量 |
| `MrpPlanServiceImpl#applyLotSizing` | `param == null`（自制件）时 `lotSizingQty = netQty` | 自制件从不取整 |
| `MrpReleaseServiceImpl#doRelease` | 工单 `planQty = netQty`、请购行 `orderQty(line)` | 自制件落单用净需求 |
| `Mrp.vue` 自制件表 | 「净需求」格只有一行数字 | 看不到建议开工量 |

## 2. 字段与语义

| 概念 | ERP 列 | 类型 | 0 的含义 | 对标 |
|---|---|---|---|---|
| 最小生产量 | `min_production_qty` | `DECIMAL(18,4) NOT NULL DEFAULT 0` | 不设下限 | SAP `MARC-MINLOS`（最小批量） |
| 生产舍入倍数 | `production_rounding` | `DECIMAL(18,4) NOT NULL DEFAULT 0` | 不取整 | SAP `MARC-LOSFX`（舍入值） |

两条都是「建议依据」，**不给工单加硬校验**：急件、试制、补件是会少于最小生产量的真实场景，车间可以改工单量（与 M114 对采购单的处理一致）。

## 3. 决策

### D1 独立字段，不复用车购那两列

`min_order_qty` 的语义是「供应商起订」，`min_production_qty` 是「产线最小批量」，两者数字常常差一个数量级（起订 500、生产 20）。合并成一个字段会让「同一个数字既是采购下限又是生产下限」，改一边就改坏另一边。

### D2 取整顺序：先舍入、再抬到最小生产量

与 M115 §2 同一套理由，只是把「MOQ」换成「最小生产量」：

```
需求 37、最小生产量 20、舍入 10 → ceil(37/10)*10 = 40 → max(40, 20) = 40
反序：max(37,20)=37 → ceil(37/10)*10 = 40
（本例两种顺序巧合相同，因为 20 本身就是 10 的倍数；要证明顺序有区分力，最小生产量必须**不是**舍入倍数的整数倍，例如 最小 65 / 舍入 10 / 净 37：正序 40→65 = 65，反序 65→70 = 70，T8 用的就是这组）
```

写进 `MrpLine` 字段注释与 `md_material` 列注释，因为这是纯口算最容易反的地方。

### D3 净需求 0 / null 不抬升

`applyLotSizing` 现有三条边界（M115）保持不动，只在「有参数且净需求 > 0」时取整。净需求 0 被最小生产量抬成 20 会让「已满足」的行进落单目标，直接产出多余工单。

### D4 建议量一个字段，参数回显两套

- `lotSizingQty`：两类件共用，语义「建议下单 / 开工量」。
- `minProductionQty` / `productionRounding`：自制件的参数回显（0 → null，与 M115 的 `minOrderQty` / `orderMultiple` 同款处理）。
- 采购件仍回显 `minOrderQty` / `orderMultiple`；自制件这两个为 null。

`queryLotParams` 改造成一次查四列，按 `line.kind` 取对应两个（自制 → 生产；采购 → 采购），避免两次 IN 查询。

### D5 落单：工单量用建议量

- `wo.setPlanQty(orderQty(line))`、`mo.setQuantity(orderQty(line))`、`makeQty += orderQty(line)`。
- 工单备注：「MRP 落单 MRxxx，净需求 37，按最小生产量 20 / 舍入 10 取整为 40，交期 2027-01-05」；未取整时只写「净需求 37」。
- 快照指纹 `snapshotHash` 已用 `orderQty()`（M115），无需改。

### D6 页面：自制件表也用「净需求」格内两行

M115 给采购件「净需求」格加了第二行「建议 X」。自制件表同样处理（红净需求 + 橙「建议 X」+ tooltip 四要素：净需求 / 最小生产量 / 舍入倍数 / 多产）。表上方汇总条分两段：

```
采购件：N 行按起订/倍数取整，合计多买 X；自制件：M 行按最小生产量/舍入取整，合计多产 Y
```

两段都为 0 时整条不显示（与 M115 一致）。

### D7 CSV：表头「建议下单量」→「建议下单/开工量」，自制行也填

自制件现在会取整，CSV 的「建议下单量 / 多下」两列对自制行不再是空；表头更名以免「自制件哪来的下单量」的困惑。`建议下单日` / `提前期(天)` 仍只对采购件（自制件开工时机由排程倒排，M115 已定）。

## 4. 改动清单

### ERP（`yichen-erp`）

1. `yichen-erp-admin/src/main/resources/db/migration/V97__material_production_lot.sql`：加两列 + `COMMENT`（写清对标与取整顺序）。
2. `yichen-erp-base/.../entity/BaseMaterial.java`：两字段 + Javadoc（引用 SAP 字段、写清「先舍入再抬最小值」）。
3. `yichen-erp-base/.../service/MaterialService.java`：`checkLotParams` 扩成四个字段的负数校验（方法名与注释同步）。
4. `yichen-erp-base/.../imports/MaterialImportSpec.java`：列 15 → 17（「最小生产量」「生产舍入倍数」插在「整箱倍数」之后），`columns()` 与行读取同步。
5. 开放接口物料 DTO：加两字段（MES 镜像要读）。
6. 前端物料页（`yichen-erp-ui`）：现有「采购批量」合并格加两行「生产最小 / 舍入」，表头改「批量参数」。

### MES（`yichen-mes`）

7. `yichen-mes-admin/src/main/resources/db/migration/V59__material_production_lot.sql`：`md_material` 加两列 + `COMMENT`。
8. `yichen-mes-base/.../entity/Material.java`、`yichen-mes-openapi/.../dto/ErpMaterialDto.java`、`.../masterdata/MaterialSyncService.java`：两字段 + null 归 0。
9. `yichen-mes-execution/.../dto/MrpLine.java`：加 `minProductionQty` / `productionRounding`（回显），并把 `lotSizingQty` 注释从「采购件专用」改为「两类件共用」。
10. `yichen-mes-execution/.../dto/MrpResult.java`：加 `makeLotRoundedCount` / `makeLotExcessTotal`（采购那两个字段语义不变，避免 M115 断言漂移）。
11. `yichen-mes-execution/.../service/impl/MrpPlanServiceImpl.java`：`queryLotParams` 查四列并产出「采购参数 / 生产参数」两组；`applyLotSizing(row, param)` 按 `kind` 取参数；汇总按两类分别累计。
12. `yichen-mes-execution/.../service/impl/MrpReleaseServiceImpl.java`：工单量/备注/`makeQty` 改用 `orderQty()`；`makeLotRemark` 生成取整依据。
13. `yichen-mes-ui/src/views/execution/Mrp.vue`：自制件表「净需求」格第二行「建议 X」+ tooltip；汇总条分两段；CSV 表头更名；落单确认文案加「自制件按建议开工量」。

## 5. 测试与验证

### 5.1 ERP（`MaterialMakeLotTest`，8 例）

| # | 用例 | 期望 |
|---|---|---|
| T1 | 新建带两参数 | 落库原值；`DECIMAL(18,4)` |
| T2 | 最小生产量为负 | `10001 最小生产量不能为负` |
| T3 | 舍入倍数为负 | `10001 生产舍入倍数不能为负` |
| T4 | 空值 | 落 0（不是 null） |
| T5 | 更新 | 覆盖，且不影响采购两列 |
| T6 | 只设最小生产量不设舍入 | 合法 |
| T7 | 导入 17 列 | 两列落库；空 = 0 |
| T8 | 开放接口 | 两字段原值回传、不为 null |

### 5.2 MES（`MrpMakeLotSizingTest`，12 例）

| # | 用例 | 期望 |
|---|---|---|
| T1 | 自制件净 37、最小 20、舍入 10 | 建议 40、多产 3、`makeLotRoundedCount=1` |
| T2 | 净需求不变 | `netQty=37`（建议量不写回） |
| T3 | 净 0 + 有参数 | 建议 0、不标取整 |
| T4 | 供给未知（net null） | 不给建议 |
| T5 | 只设舍入 10、净 37 | 40 |
| T6 | 只设最小 60、净 37 | 60 |
| T7 | 舍入 0 / 最小 0 | 建议 = 净需求、`rounded=false` |
| T8 | 顺序验证：最小 65 / 舍入 10 / 净 37 | 65（反序会得 70；最小 60 是 10 的倍数，正反序都得 60，没有区分力） |
| T9 | 落单工单 `plan_qty` | = 建议量 40，备注含「最小生产量 20 / 舍入 10」 |
| T10 | 采购件不受生产参数影响 | 同一物料两套参数并存时各取各的 |
| T11 | 快照指纹 | 改用建议量（改参数后指纹变化，可二次落单） |
| T12 | 汇总 | 采购 / 自制两段分别统计 |

### 5.3 反向验证（必须实红）

| 项 | 改法 | 应红 |
|---|---|---|
| A | 改成「先抬最小生产量、再舍入」 | T8（及 T1 若数字设计成区分） |
| B | 工单量仍用 `netQty` | T9 |
| C | 净 0 也按最小生产量抬升 | T3 |
| D | 自制件误用采购参数 | T10 |

### 5.4 浏览器回归（`e2e/m117-make-lot-sizing.mjs`）

- 自制件表「净需求」格第二行出现「建议 40」；
- tooltip 含「净需求 37 / 最小生产量 20 / 舍入 10 / 多产 3」；
- 汇总条出现「自制件：1 行…多产 3」；
- 落单确认弹窗含「自制件按建议开工量」；
- 落单后工单 `planQty=40`（读工单页或接口）；
- 采购件那一段与 M115 行为一致（不回归）。

## 6. 不做

1. **经济批量 / 批量拆分（lot-for-lot 之外的固定批量、周期批量）**：SAP 的 `MARC-BESKZ`（采购类型）与批量策略（`DISPO`）是配置化能力，本期不做。
2. **生产损耗率 / 良率反推**：属 BOM 损耗（已有逐层累乘），不叠加在批量上。
3. **最小生产量参与「已计划量」抵减**：已计划量是「工单剩余量」，与建议量口径无关（M115 §3 已定）。

## 7. 验收

1. ERP `mvn test -Dtest=MaterialMakeLotTest,MasterDataImportTest,MaterialPurchaseLotTest` 全绿；MES `MrpMakeLotSizingTest` + 既有 8 个 MRP 类全绿。
2. 真机：ERP 物料维护两参数 → MES 同步 → MRP 自制件行出现建议量 → 落单 → 工单量 = 建议量。
3. 浏览器回归 `m117` 全绿，`m115` / `m116` 不回归。
4. 文档：`docs/mrp-lot-sizing-design.md` 补「自制件」一节指向本文；`AGENTS.md` 加里程碑与坑（若踩到）。
