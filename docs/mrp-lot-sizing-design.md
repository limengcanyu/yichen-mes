# MRP 批量取整（最小起订量 + 整箱倍数）设计（M115，MES 侧）

> 承 M114（ERP 侧 `base_material.min_order_qty` / `order_multiple`，V96）。本篇只做 **MES 消费**：
> MRP 净需求行算出「建议下单量」，落单时按它开单，而不是把缺口直接当订单量。
> 对标 SAP `MD04` 的「可用量 → 计划订单量（批量大小取整）」、`MARC-MINBM` / `MARC-BSTRF`。

## 0. 结论

1. **`netQty` 不改语义**：它仍是「缺口事实」（`max(0, 毛需求 + 安全库存 − 供给)`）。取整只影响**下单量**，新增 `lotSizingQty`。
   把缺口取整后写回 `netQty`，页面「净需求 500」就会和「实际只缺 37」矛盾，且 `MrpResult` 的 `shortageCount / satisfiedCount / releaseableCount` 全部失真。
2. **只对采购件取整**：`min_order_qty` / `order_multiple` 是采购批量参数（SAP 里挂在 `MARC` 的采购视图）。自制件的生产批量是另一套字段，本期不做。
3. **取整顺序：先按倍数向上取整，再抬到最小起订量**。`MOQ=500、倍数=300、需求=37` → `ceil(37/300)*300 = 300` → 抬到 500 → **500**。反过来先抬 MOQ 得 600，比供应商要求的还多。
4. **逐行取整，不在同一次 run 内跨行抵减**：`MrpLine` 的唯一键是 `(物料, 需求日)`，每行是一张独立下单对象（不同交期）；SAP 也是「每张计划订单按自己的批量取整」。多下的量在**下一次 run** 通过「已计划量」进供给，自然收敛。
5. **落单量改用 `lotSizingQty`**，并把「净需求 → 建议量」写进单据备注；快照指纹同步改用 `lotSizingQty`，否则改批量参数后同一份计划会被判成「没变」。

## 1. 证据（真机代码，2026-12-28）

| 事实 | 位置 |
|---|---|
| 净需求算式 `netQty = max(0, 毛需求 + 安全库存 − 供给)` | `MrpPlanServiceImpl#fillRow:615` |
| 安全库存按「同物料最早一行加一次」 | `MrpPlanServiceImpl:497-503`（自制）/ `:541-546`（采购） |
| 安全库存/提前期从物料镜像批量取 | `MrpPlanServiceImpl#querySafetyStock:801`、`#queryLeadTimes:822` |
| 落单按 `netQty` 开单（自制工单 / 采购请购） | `MrpReleaseServiceImpl:307/322/326/340/348` |
| 落单快照指纹 `materialId|netQty|earliestDate` | `MrpReleaseServiceImpl:440-444` |
| MES 物料镜像表 `md_material`（无批量两列） | `V38__mrp_safety_stock_fence.sql`（只加了 `safety_stock`） |
| ERP→MES 物料投影 | `ErpMaterialDto`、`MaterialSyncService#copy:133-150` |
| MES 当前最大迁移号 | `V57__batch_erp_source.sql` → 本期 `V58` |

ERP 侧已就绪：`base_material.min_order_qty` / `order_multiple`，`DECIMAL(18,4) NOT NULL DEFAULT 0`，**0 = 不设**，取整顺序写在列注释里（M114 V96）。

## 2. 方案取舍

### 2.1 取整放在哪一层

| 方案 | 结果 | 判断 |
|---|---|---|
| A. 取整写回 `netQty` | 页面只显示一个数，实现最省 | ❌ 净需求语义被污染；统计口径（缺口行数/已满足行数）跟着变；用户看不出「多下了多少」 |
| B. 新增 `lotSizingQty` + `lotSizeRounded` + 差额 | 页面两列并列，「净需求 / 建议下单」一目了然 | ✅ 采用 |
| C. 只在落单时取整，页面不显示 | 改动最小 | ❌ 计划员看到净需求 37、单据量 500 会当成 bug |

### 2.2 取整与供给池的关系

`fillRow` 里供给池按「真正用掉的量」扣减（`pool.consume(日, need.min(supply))`）。取整**不参与**这个扣减：取整是「下单建议」，不是「已到货的供给」。若把取整多出的量也塞进池子，第二行需求会被凭空抵掉，而那张单实际上还没下。

### 2.3 倍数与 MOQ 两个都为 0

= 不取整，`lotSizingQty = netQty`、`lotSizeRounded = false`。**不要**把「没维护」显示成「取整后 = 同一数字」，页面靠 `lotSizeRounded` 决定是否显示「取整」标签。

### 2.4 过度下单的可见性

`lotSizingQty − netQty` 记到 `lotExcessQty`，`MrpResult` 再汇总成 `lotRoundedCount` / `lotExcessTotal`，页面上方一条提示写明「N 行按批量取整、合计多下 X」。计划员要能一眼看出「这单是为凑整箱，不是需求涨了」。

**落地时改了呈现方式（原计划加一列，实测行不通）**：采购件表已有 14 列、定宽合计本来就把「来源订单」挤出可视区（表宽 1,519px、内容 1,668px，见 §7 遗留）。再加 92px 一列会把「净需求」也推出首屏，因此改成**「净需求」格内两行**：第一行红色净需求、第二行橙色「建议 500」（`el-tooltip` 悬浮说明净需求 / 起订 / 倍数 / 多下）。不加列、不增加溢出，e2e 用「同表只有 1 个 `.lot-line`」「净需求列仍在可视区」两条守住。

## 3. 决策

1. 迁移 `V58__material_purchase_lot.sql`：`md_material` 加 `min_order_qty`、`order_multiple`（`DECIMAL(18,4) NOT NULL DEFAULT 0`），列注释写「ERP `base_material` 同名列的同步镜像，0 = 不设；取整顺序先倍数后 MOQ」。
2. `ErpMaterialDto` + `Material` 加两个字段；`MaterialSyncService#copy` 按「null 归 0」映射（同 `safetyStock` 写法，避免 `updateById` 跳过 null 导致清空失效）。
3. `MrpLine` 新增 4 个字段：`minOrderQty` / `orderMultiple`（原样回显，便于页面悬浮说明）、`lotSizingQty`（建议下单量，缺料行才有值）、`lotSizeRounded`（是否被取整）、`lotExcessQty`（多下量）。
4. `MrpPlanServiceImpl`：`querySafetyStock` 同批多取两列（一次查询、不新增往返），`queryLotParams` 复用同一批镜像行；采购件在 `fillRow` 之后算 `lotSizingQty`。
5. `MrpReleaseServiceImpl`：采购件 `pushLine.setQuantity(lotSizingQty)`，备注写成「净需求 37，按起订 500 / 倍数 300 取整为 500，需求日 …」；自制件继续用 `netQty`（无批量参数）；快照指纹改用 `lotSizingQty`。
6. 前端 `Mrp.vue`：**「净需求」格内两行**（净需求 + 橙色「建议 X」，`el-tooltip` 说明取整依据）；采购件表上方一条汇总提示（取整行数 + 多下合计）；导出 CSV 增「建议下单量 / 多下」两列（未取整留空）；落单确认弹窗写明「采购件按建议下单量」。

## 4. 改动清单

**MES 后端**
- `yichen-mes-admin/src/main/resources/db/migration/V58__material_purchase_lot.sql`（新建）
- `yichen-mes-openapi/.../dto/ErpMaterialDto.java`（+2 字段）
- `yichen-mes-base/.../entity/Material.java`（+2 字段）
- `yichen-mes-openapi/.../masterdata/MaterialSyncService.java`（`copy` +2 行）
- `yichen-mes-execution/.../dto/MrpLine.java`（+4 字段 + 注释）
- `yichen-mes-execution/.../service/impl/MrpPlanServiceImpl.java`（批量取两列、采购件算建议量、`MrpResult` 汇总建议量合计）
- `yichen-mes-execution/.../service/impl/MrpReleaseServiceImpl.java`（采购件下单量、备注、指纹）

**MES 前端**
- `yichen-mes-ui/src/views/execution/Mrp.vue`（一列 + 落单弹窗合计口径）

**文档**
- 本文件、`docs/progress-log.md`（MES 侧的进度记录位置以仓库现状为准）、`AGENTS.md`（若出现新坑）

**不动**：ERP 仓（M114 已交付字段与校验）；MES 的 `md_material` 主数据页面（批量参数在 ERP 维护，MES 只读镜像）。

## 5. 测试用例表（`MrpLotSizingTest`，新建，实际 12 例）

| # | 用例 | 断言要点 |
|---|---|---|
| T1 | 两列都 0 | `lotSizingQty = netQty`、`lotSizeRounded = false`、`lotExcessQty = 0`、两列回 null（页面显示「—」） |
| T2 | 只有倍数（需求 37、倍数 300） | `lotSizingQty = 300`、多下 263、**`netQty` 仍是 37** |
| T3 | 只有 MOQ（需求 37、MOQ 500） | `lotSizingQty = 500`、多下 463 |
| T4 | 两者都有（需求 37、MOQ 500、倍数 300） | `lotSizingQty = 500`（**先倍数后 MOQ**；顺序反了会得 600） |
| T5 | 两者都有且倍数 > MOQ（需求 37、MOQ 100、倍数 300） | `300`，MOQ 被倍数覆盖 |
| T6 | 需求正好是倍数整数倍（需求 600、倍数 300、MOQ 500） | `600`、`lotSizeRounded = false`（不算取整，不显示标签） |
| T7 | 自制件不受批量参数影响 | 自制件行 `lotSizingQty = netQty`、两列为 null |
| T8 | **已满足的行不被 MOQ 抬起**（需求 10、库存 50、MOQ 500） | 净 0 → 建议 0，不能报成 500 |
| T9 | 落单（采购）用建议量 | ERP 请购行 `quantity = 500`（净需求 37），备注含「净需求 37 / 起订 500 / 倍数 300」，批次 `buyQty = 500` |
| T10 | 落单（自制）仍用净需求 | 工单 `quantity = netQty`（不被批量参数抬起） |
| T11 | 快照指纹随建议量变化 | 改倍数（0→300）后同一份计划 `snapshot_hash` 必须不同 |
| T12 | 汇总口径 | `lotRoundedCount = 1`、`lotExcessTotal = 463`，只统计真被取整的行 |

回归（同一批跑的 8 个老类）：`MrpNetDemandFlowTest` 8、`MrpSafetyStockFenceTest` 9、`MrpLeadTimeOffsetTest` 9、`MrpReleaseFlowTest` 10、`MrpDatedInTransitTest` 11、`MrpDemandSplitTest` 11、`MrpForecastDemandTest` 12、`MrpSalesDemandFlowTest` 8 —— 合计 **90 例全绿**。

## 5.1 反向验证（实际结果 4 条全红）

| 注入 | 期望红 | 实测红 |
|---|---|---|
| A 取整顺序改成「先 MOQ 后倍数」 | T4 | T4、T9、T12（600 一路传到请购行与汇总） |
| B 取整写回 `netQty`（`row.setNetQty(qty)`） | 「0 配置下净需求不变」 | T2（净需求被改成 300）、T9（备注里净需求写成 500，自相矛盾） |
| C 落单仍用 `netQty` | T9 | T9、T11（`orderQty` 同时供落单与指纹，一处改动连带两处） |
| D 指纹仍用 `netQty` | T11 | 只有 T11（证明该用例专锁指纹，不与 T9 重复） |

注：B 原计划「T1/T7 红」不成立——两列都 0 时 `qty == net`，写回同值；真正会红的是「有取整」的行（T2）与备注（T9）。这一条已回填到 §5 的 T2 断言（显式断言 `netQty` 不变）。

## 6. 不做

1. **自制件生产批量**（SAP 里是「生产批量 / 最小生产量 / 舍入值」另一组字段）：本期只消费采购批量，自制件按净需求开单。
2. **供应商-物料维度的批量**（SAP `EINA` info record）：ERP 侧 M114 已明确不做，MES 也不另建。
3. **取整余量在同一次 run 内跨行抵减**：见 §2.2、§0.4。
4. **价格阶梯 / 批量折扣**：属于采购定价，与「下单量取整」是两件事。
5. **采购单侧硬校验**（下单量 < MOQ 时拦住）：ERP 采购单不加，MES 落单只是「建议量」。

## 7. 已知局限

- 同一物料多交期各自取整，合计可能超出实际需要（`n` 行 × 上取整）。页面用「多下合计」提示，不做自动合并——合并会改变「一单一交期」的单据形状（ERP 请购单按交期分档回读在途，合并后分档信息丢失）。
- 取整只保证「按当前主数据」，参数在落单后改动不会回改已生成单据（与 M114「字段是建议依据不是下限」一致）。
- 物料镜像的批量参数依赖同步任务：同步前一律按 0（不取整），与安全库存同源风险。
- **遗留（非本期间接引入）**：采购件表 14 列，定宽合计约 1,668px、容器 1,519px，「来源订单」默认在可视区外（横向滚动可达）。本期用「净需求格内两行」避免再加列；整表列宽治理（合并「可用库存 / 可用在途 / 后续到货」为「可用供给」并配 drill-down）留作独立任务，不夹在取整里做——合并会改动既有口径与其它页面的表头断言。

## 8. 验收要点（实际结果见 §10）

1. `mvn test` 跑 `MrpLotSizingTest`（12 例）+ 8 个 MRP 回归类全绿（90 例）。
2. 真机：ERP 侧采购件 `M-LOT-ACC-1`（MOQ 500 / 倍数 300），MES 同步后 `md_material` 两列 = 500/300、`nullable=NO default=0`。
3. 真机：净需求 37 的采购件行 → `lotSizingQty=500`、`lotExcessQty=463`、`lotRoundedCount=1`。
4. 真机：落单 → ERP 请购行 `quantity=500`、备注「MRP 净需求 37，按起订 500 / 倍数 300 取整为 500，需求日 …」。
5. 真机：自制件同场景 `lotSizingQty = netQty`、工单数量不变。
6. 浏览器回归 `e2e/m115-mrp-lot-sizing.mjs`（16 条）：净需求格内两行「37 / 建议 500」、悬浮四要素、汇总条、落单确认文案、无独立列、净需求列仍在首屏。

## 9. 发布顺序

1. ERP 侧无需变更（M114 已上线；同步接口实体直出，字段自动带到 `ErpMaterialDto`）。
2. MES 迁移 V58 → 同步 DTO/实体/映射 → MRP 计算 → 落单 → 前端。
3. 测试 10 例 + 反向验证 A–D。
4. 真机验收（§8 的 2~5）+ 浏览器回归。
5. 文档同步 → 提交推送 → 查 CI。

顺序要求：**先跑一次物料同步**再验 MRP，否则镜像两列还是 0（不取整），会误判成「功能没生效」。

## 10. 真机实测（2026-12-28）

**迁移**：MES 重启时 Flyway 打出 `Migrating schema "public" to version "58 - material purchase lot"` → `Successfully applied 1 migration ... now at version v58`。
`information_schema.columns` 复核：`min_order_qty` / `order_multiple` 均 `numeric NOT NULL default 0`。

**镜像**：`POST /api/v1/base/materials/sync` → `fetched=1 updated=1`；`md_material` 里三条 M114 造的物料带出参数：

| code | min_order_qty | order_multiple |
|---|---|---|
| M-LOT-ACC-1 | 500.0000 | 300.0000 |
| M-LOT-ACC-3 | 500.0000 | 100.0000 |
| M-LOT-E2E-1 | 500.0000 | 120.0000 |

**MRP 计算**（ERP 侧造 SO20261228-001：M-LOT-ACC-1 × 37、交期 2027-01-04，提交后审核）：
`GET /execution/mrp/net-demand` → `M-LOT-ACC-1 netQty=37 lotSizingQty=500 lotSizeRounded=true lotExcessQty=463 minOrderQty=500 orderMultiple=300`，`lotRoundedCount=1 lotExcessTotal=463`。

**落单**：`POST /execution/mrp/release` → `MR202612280002 SUCCESS`、`requisitionNo=PR20261228-001`、`buyCount=3 buyQty=523`（500 + 3 + 20）。ERP 侧回读：

```
PR20261228-001 | M-LOT-ACC-1 | 500.0000 | MRP 净需求 37，按起订 500 / 倍数 300 取整为 500，需求日 2027-01-04
PR20261228-001 | MAT-FAR-001 |   3.0000 | MRP 净需求 3，需求日 2026-12-30
PR20261228-001 | MAT-LT-000  |  20.0000 | MRP 净需求 20，需求日 2026-12-28
```

**收尾一个坑**：首次落单报 `40001 推送 ERP 请购单失败：ERP 业务错误：无权限访问`——MES 用的开放应用只给了 `purchase:read`，写请购需要 `purchase:write`。换了一个带 `purchase:write` 的应用（重启 MES 换 key）后通过。**验收前先核对开放应用的 scopes，别把 401/403 当成取整逻辑的问题。**

**浏览器回归** `node e2e/m115-mrp-lot-sizing.mjs`：16 OK / 0 FAIL，0 pageerror / 0 console.error / 0 个 `code≠0`。截图 `e2e/m115-01-mrp-lot.png`（净需求 37 + 建议 500 + 汇总条）、`m115-02-lot-tooltip.png`（「净需求37，起订500，倍数120，按批量取整为500，多下463」）、`m115-03-release-confirm.png`（落单确认「采购件按建议下单量」）。

**一个必须写进 e2e 的前置事实**：落单后再算 MRP，`M-LOT-ACC-1` 的净需求会变 0——ERP 请购单在 `purchase/in-transit/dated` 里成了「在途供给」，这是设计如此（落单即视为已被覆盖）。所以浏览器回归另造 SO20261228-002（`M-LOT-E2E-1` × 37、交期 2027-01-17）用来稳定复现「37 → 500」，不要拿被覆盖的物料当固定夹具。
