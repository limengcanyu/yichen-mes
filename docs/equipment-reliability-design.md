# M41 设备可靠性报表（MTBF / MTTR / 维修成本）

> 目标：把 M38（保养）、M39（点检）、M40（备件）攒下的数据，汇成一张回答「这台设备靠不靠得住、修一次花多少钱」的台账。
> 形态：**纯报表，不建表、不落快照、不写业务数据**。数据全部来自既有区间流水与单据，随查随算。

---

## 1. 现状与缺口

设备域已交付四段，但都只回答单点问题：

| 里程碑 | 回答的问题 | 数据 |
|---|---|---|
| M33/M34/M9-B/M35/M36 | 这台设备今天跑了多少、损失在哪 | `dev_state_span` + `dev_stop_reason` |
| M38 保养 | 该保养了没有、修完没有 | `base_maint_plan` / `base_maint_task` |
| M39 点检 | 每班该看哪几眼、看出问题没有 | `base_check_sheet` / `base_check_result` |
| M40 备件 | 修的时候用了什么件、多少钱 | `base_spare_issue` / `base_spare_issue_line` |

**缺口**：没有任何一处回答「可靠性」。

- 设备管理员问「A 线和 B 线哪台设备最不靠谱」，只能翻 OEE 报表看可用性——可用性低可能是没订单（IDLE），不等于设备坏。
- 维修班组问「这台设备一年坏几次、平均修多久」，没有任何数字。
- 财务问「今年设备维修花了多少备件钱」，只能去 ERP 翻出库单，还得手工按设备归集。
- 质量问「点检发现异常的比例」，只能一张张数点检单。

M38 §9 与 M40 §9 都把「MTBF/MTTR 页」「备件消耗报表与维修成本页」列进了不做清单，M41 就是来还这两笔账的。

---

## 2. 对标（SAP / Oracle / 用友 / 金蝶 / Odoo）

| 本报表字段 | SAP PM | Oracle EAM | Odoo Maintenance | 用友/金蝶 |
|---|---|---|---|---|
| 故障次数 | Malfunction / Breakdown 计数（Notification 类型 M2） | Breakdown Count（Failure 类工单） | Corrective 请求数 | 设备故障次数 |
| MTTR | Mean Time To Repair（停机区间口径） | Mean Down Time | — | 平均修复时间 |
| MTBF | Mean Time Between Failures | MTBF | — | 平均故障间隔 |
| 可用性 | Technical Availability（ISO 22400） | Availability | — | 设备完好率/可动率 |
| 维修成本 | Cost per Equipment（PM Order 结算） | Maintenance Cost | 备件消耗 | 维修费用 |

**刻意收窄**：SAP 的可靠性分析挂在「Measuring Point / Counter + Maintenance Notification」上，可做部件级、计数器级（按运行小时、按产量）的 MTBF，还能做 Weibull 寿命分布。中小企业没有那么多计数器数据，M41 只做**设备级 + 时间窗口**一档，这是 Odoo/用友的实际做法。

---

## 3. 设计决策

### D1 报表形态：只读聚合，零迁移

不建 `report_equipment_reliability` 之类的快照表。理由：所有源数据都带时间戳（区间有 `start_time/end_time`，单有 `issued_at`、`check_date`、`finished_at`），任意窗口都能重算；一旦落快照，就会出现「快照与源单不一致」（M50 账龄表那种两套数字，ERP 坑 62）。**本里程碑不产生迁移脚本**，V52 留给下一个需要建表的里程碑。

### D2 故障事件 = 停机区间，不是维修单

`failureCount` 取「窗口内 `dev_state_span.state='DOWN'` 且原因是设备故障的区间条数」。

- **为什么不用 `CORRECTIVE` 任务数**：任务是人开的。同一故障可能被两人各开一张单（点检 NG 转一张、班组长补一张），也可能坏了根本没开单。**区间是设备客观停了多久，单据是人记了几笔**——用单据算 MTBF 会把「没开单的故障」整段抹掉，指标虚高。
- **哪些原因算故障**：`dev_stop_reason.loss_category = 'EQUIP_FAILURE'` 且 `planned = FALSE`。这把「换型调整、缺料待机、休息」排除在外——它们不是故障。
- **原因未填 / 原因已删**：一律计入 `unclassifiedDownCount`（未分类停机），**不计入 `failureCount`**。理由：把未分类停机算成故障，会让「补原因」这件事被反向惩罚（补完 MTTR 突然变好看）；不算又必须让人看见，所以单列并在页面给出黄色提示。
- **`planned = TRUE` 的 DOWN 区间**：计入 `plannedStopCount`，不进故障。保养（`state='MAINTENANCE'`）本来就不是 DOWN，不参与本报表的故障统计，但它的时长已经在可用性里扣掉了（复用 OEE 计算器）。
- **同一故障被切成多条区间**（停机→短暂运行→又停）：会计成多次故障，MTBF 偏小。这是行业通行的近似口径（区分「同一次故障」需要故障单号关联，等于引入 SAP 的 Notification 对象，见 §9 不做）。

### D3 时长一律「窗口裁剪」

区间可能与窗口边界交叉（前一天 23:00 停到当天 02:00），也可能 `end_time IS NULL`（还在停）。裁剪规则：

- `start = max(span.start, window.from)`，`end = min(coalesce(span.end, now), window.to)`
- `end <= window.to` 且 `span.end IS NULL` 时用 `now`，与 OEE 计算器一致
- 落在窗口内秒数为负或 0 的区间直接丢弃

**这条不能写在 SQL 里**：跨边界裁剪用 SQL 的 `GREATEST/LEAST + EPOCH` 可以写，但会和 OEE 计算器形成两套实现。本报表**直接复用 `ReportRepository.equipmentSpans(...)` 取原始行，在 Java 里裁剪**（D4）。

### D4 可用性复用 `EquipmentOeeCalculator`，不另算

`availability` 直接取 `EquipmentOeeCalculator.compute(...)` 的 `EquipmentOeeRow.availability()`，**同一份 spans、同一条计算器、同一个窗口**。理由：设备页面已经有两个报表（OEE、损失瀑布），如果 M41 再自己算一个可用性，真机上一定会出现「OEE 页 62.3% / 可靠性页 61.1%」，然后没人说得清谁对（ERP 坑 62/121 的原型）。

技术形态：`EquipmentReliabilityService` 复用 `ReportService` 里那套取数步骤（`repository.equipmentSpans` + `repository.equipmentOutput` + `calendarPlanner.plan`），把 `spanRows` 同时喂给计算器与故障统计，**一次查询两处用**。

### D5 MTTR 与「平均修复时长」是两个指标，必须并列且各自命名

| 字段 | 口径 | 谁关心 |
|---|---|---|
| `mttrMinutes` | Σ 故障停机时长 ÷ 故障次数（**设备停着的时间**，含等件、等电工、跨班） | 生产/设备管理：设备到底多久不能用 |
| `avgRepairMinutes` | Σ(CORRECTIVE 任务 `finished_at - started_at`) ÷ 完成任务数（**人动手的时间**） | 维修班组：我们自己的效率 |

两个数天然不等，且不等是有信息量的（差值 ≈ 等待与协调损耗）。**绝不合成一个「平均修复时间」**——那是坑 127 的复发：同一屏出现两个同名不同义的数，用户会认定其中一个是 bug。前端列头分别写「MTTR（停机）」与「平均修复（工时）」，tooltip 写清口径。

### D6 MTBF 分母用「运行时长」，不用日历时间

`mtbfHours = 运行分钟 ÷ 60 ÷ 故障次数`，运行分钟取 `EquipmentOeeRow.runMinutes()`。

- 用日历时间会让三班制与单班制的设备不可比（单班设备夜里本来就不转，日历分母把 MTBF 抬高一倍）。
- 班外运行（`offShiftRunMinutes`）不进分母：它不是计划产能，混进去会让「偷偷加班」改善 MTBF，这与 M36-B 定的口径冲突。
- `failureCount = 0` 或 `run = 0` → **null**，页面显示「—」。绝不写 0：`MTBF = 0 小时` 在任何读者眼里都是「这设备每分钟坏一次」，语义完全反向。

### D7 不要「平均的平均」：汇总行池化

汇总不是各行平均，统一按「先合并分子分母、再做除法」：

- `MTTR(汇总) = Σ failureSeconds ÷ Σ failureCount`
- `MTBF(汇总) = Σ runMinutes ÷ 60 ÷ Σ failureCount`
- `可用性(汇总) = Σ runMinutes ÷ Σ plannedProductionMinutes`（与计算器 summary 同一算式，不平均各行）
- `点检异常率(汇总) = Σ NG ÷ Σ(OK+NG)`
- `平均修复(汇总) = Σ 任务秒数 ÷ Σ 任务数`（各行任务数不同，平均各行会错）

这是坑 118 的同族规矩：占比、均值都别逐项加/平均。

### D8 备件成本按 `issued_at` 落窗口，只算 `ISSUED`

- `base_spare_issue.status='ISSUED'` 才计入——`DRAFT` 是「打算领」，不是成本。
- 时间用 `issued_at`（真实出库那一刻），不用 `created_time`：跨月补记的单据，成本属于出库月。
- 金额取 `total_amount`（M40 已按 ERP 返回的 `costAmount` 汇总，不自己乘单价）。
- 同时给 `correctiveCost`：只统计挂在 `CORRECTIVE` 任务上的单（`maint_task_id` join 任务类型），让「故障维修成本」能单看。**不挂任务的在途维修支出**（M40 允许单不挂任务）只进 `spareCost`，不进 `correctiveCost`。

### D9 点检异常率用结果行，不用 `ng_count`

`checkNgRate = Σ(result='NG') ÷ Σ(result IN ('OK','NG'))`，只统计 `status='SUBMITTED'` 的点检单，按 `check_date` 落窗口。

- **`NA` 不进分子也不进分母**：不适用项既不是合格也不是异常（M39 已定义 `NA` 表示「本次不需要检查」）。
- **不用 `base_check_sheet.ng_count`**：那是头级冗余字段，同一份数据两处来源必然打架（坑 58 的教训是「一个字段两个出口」，这里是「一个事实两个存储」）。
- 分母 0 → `null`（该设备窗口内没有点检），不是 0%。

### D10 窗口默认 30 天、上限 366 天、未来收口到 `now`

故障是稀疏事件，7 天窗口里大多数设备是 0 次，看不出东西，所以默认 30 天（OEE 页默认 7 天是看产能，两者目的不同）。上限 366 天防「查十年」把全表扫穿。`effectiveTo = min(to+1 00:00, now)`（坑 130：查今天时日历分钟会随当前时刻漂移）。**测试断言窗口总量时日期一律用「已过去的完整一天」**。

### D11 只列「窗口内有活动」的设备

活动 = 有状态区间 / 有保养任务 / 有备件单 / 有点检单。几十台空设备全部列出来会让报表变成一张全是「—」的清单。`equipmentId` 显式指定时，即使该设备无任何数据也返回一行（单设备视图要能看到「它就是没数据」，而不是空白页）。

排序：`failureSeconds` 降序 → `spareCost` 降序 → 设备编码升序。故障最久的排最前，这是设备例会的阅读顺序。

### D12 权限复用 `rpt:oee`，不新增权限码

报表同属「设备分析」权限域，复用既有码可以避开「`sys_permission` 插种子 + 角色授权」两处改动（ERP 坑 48/56 都栽在这），也符合坑 49 的减法原则。菜单仍要改 `router/index.ts` 与 `views/layout/Index.vue` 的 `menus` 数组两处——**侧栏不读数据库**。

### D13 口径说明必须随数据一起返回

`note` 字段（字符串）随响应返回，前端用 `el-alert` 常驻展示，内容固定写明：MTTR 按停机区间、平均修复按任务工时、未分类停机不计故障、成本不含人工与工时、点检 NA 不计。理由：坑 121——两个报表对同一名词给两个数字时，必须有人当场解释；这里的解释对象是「同一份数据算出 4 个指标」的口径差，读者不看说明一定会问。

---

## 4. 数据来源（无新表）

| 指标 | 来源 | 过滤 |
|---|---|---|
| 故障次数 / 故障停机时长 / 未分类 / 计划停机 | `dev_state_span` ⋈ `dev_stop_reason`(code) | `state='DOWN'`，窗口裁剪在 Java；排除 `deleted` |
| 运行时长 / 可用性 / 计划生产时间 | 同一次 `equipmentSpans` + `equipmentOutput` → `EquipmentOeeCalculator` | 与 `/report/equipment-oee` 完全同源 |
| 备件成本 / 故障备件成本 / 领用单数 | `base_spare_issue`（+ `base_maint_task.task_type`） | `status='ISSUED'` 且 `issued_at ∈ [from,to)` |
| 维修单完成数 / 未完成数 / 平均修复 | `base_maint_task` | `task_type='CORRECTIVE'`；完成数按 `finished_at` 落窗口，未完成按当前 `status IN ('OPEN','IN_PROGRESS')` |
| 点检单数 / 异常率 | `base_check_sheet` ⋈ `base_check_result` | 单 `SUBMITTED` 且 `check_date ∈ [from,to]` |
| 设备编码/名称 | `ReportRepository.equipmentRefs` | 与损失瀑布的「设备台数」同一来源 |

新增 3 条聚合 SQL（`ReportRepository`，JdbcTemplate，显式 `tenant_id` + `deleted=FALSE`）：

1. `aggregateSpareCostByEquipment(tenantId, from, to, equipmentId)` → `equipment_id, issue_count, total_amount, corrective_amount`
2. `aggregateCorrectiveTasksByEquipment(tenantId, from, to, equipmentId)` → `equipment_id, done_count, avg_repair_seconds, open_count`
3. `aggregateCheckByEquipment(tenantId, from, to, equipmentId)` → `equipment_id, sheet_count, ok_count, ng_count`

---

## 5. 后端清单

模块：`yichen-mes-report`（无迁移、无权限种子）。

| 文件 | 说明 |
|---|---|
| `dto/EquipmentReliabilityRow.java`（新） | 单设备一行：`equipmentId/code/name`、`availability`(0~1)、`runMinutes`、`failureCount`、`failureDownMinutes`、`mttrMinutes`、`mtbfHours`、`unclassifiedDownCount`、`unclassifiedDownMinutes`、`plannedStopCount`、`correctiveTaskCount`、`correctiveOpenCount`、`avgRepairMinutes`、`spareIssueCount`、`spareCost`、`correctiveCost`、`checkSheetCount`、`checkOkCount`、`checkNgCount`、`checkNgRate` |
| `dto/EquipmentReliabilityResult.java`（新） | `from/to`（请求窗口）、`computedTo`（收口后）、`rows`、`summary`（同 Row 结构但只填可汇总项）、`equipmentCount`、`note` |
| `service/EquipmentReliabilityService.java`（新） | 取数 + 裁剪 + 判定故障 + 池化汇总；原因分类直接复用 `ReportRepository.stopReasons(...)` 的 `lossCategory/planned` |
| `repository/ReportRepository.java` | 加 3 条聚合 SQL |
| `service/ReportService.java` | 加一行委托 `equipmentReliability(from,to,equipmentId)` |
| `controller/ReportController.java` | 加 `GET /api/v1/report/equipment-reliability` |

接口：

```
GET /api/v1/report/equipment-reliability?from=2026-11-01&to=2026-11-30&equipmentId=
→ Result<EquipmentReliabilityResult>
```

- `from/to` 可空：默认 `[today-29, today]`；`from > to` 交换；跨度 > 366 天报 `10001`（与 OEE 页「自动交换」一致，但跨度超限要明说，不能静默截断）。
- **类型与既有报表模块保持一致**：比率（`availability` / `checkNgRate`）用 `Double`（与 `EquipmentOeeRow.availability` 同型，避免同模块两套比率类型）；时长用 `long` 分钟（与 `EquipmentOeeRow` 的 `*Minutes` 同型）；`mttrMinutes` / `avgRepairMinutes` / `mtbfHours` 用 `BigDecimal`（scale 1）；金额 `BigDecimal` scale 2（界面精度，底层 `total_amount` 是 4 位，只在这里收口）。
- 比率字段一律 **0~1**（不是百分数）；`checkNgRate` 名字带 `Rate` 但含义是 0~1，字段注释必须写明（坑 127）。

---

## 6. 前端

新页 `src/views/report/EquipmentReliability.vue`（仿 `views/report/EquipmentLoss.vue` 的筛选条 + 汇总卡）：

- 顶部：日期区间（默认近 30 天，`shortcuts` 近 30/90/365 天）、设备下拉（可空=全部）、`查询`。
- 汇总卡 4 个：设备台数 / 故障次数 / MTTR / 备件成本；下面一行小字：未分类停机 N 次、待修维修单 N 张。
- 表格 10 列（列宽合计 1062，符合坑 59 的「先算总和再定列宽」）：

| 列 | 宽 | 说明 |
|---|---|---|
| 设备编码 | 120 | |
| 设备名称 | 150 | `show-overflow-tooltip` |
| 可用性 | 88 | 与 OEE 页同数，低于 60% 标红 |
| 故障次数 | 84 | |
| MTTR（停机） | 92 | 空显「—」 |
| MTBF（运行） | 92 | 空显「—」 |
| 平均修复（工时） | 96 | 空显「—」 |
| 维修单 | 110 | 「完成 N / 未完 M」 |
| 备件成本 | 120 | 主行金额，副行小字「其中故障 ¥X」 |
| 点检 / 异常率 | 116 | 「N 单 / x.x%」 |

- 底部 `el-alert`（type=info，不可关闭）常驻展示 `note`；若 `unclassifiedDownCount > 0` 追加一条 warning 提示「有未分类停机，补停机原因后 MTBF/MTTR 才准确」。
- 路由 `/report/equipment-reliability`；侧栏「设备可靠性」放「设备损失」之后，权限 `rpt:oee`。

---

## 7. 测试计划（`EquipmentReliabilityTest`，13 例，真实 PostgreSQL 18）

| # | 用例 | 锁定的规则 |
|---|---|---|
| 1 | `mttrFromFailureSpansOnly` | 只有 `EQUIP_FAILURE` 且非计划的 DOWN 区间计入次数与时长 |
| 2 | `unclassifiedDownNotCountedAsFailure` | 未分类停机进 `unclassifiedDownCount`，不进 `failureCount` |
| 3 | `plannedDownExcludedFromFailure` | `planned=TRUE` 的 DOWN 进 `plannedStopCount`，不进故障 |
| 4 | `maintenanceStateExcludedFromFailure` | `state='MAINTENANCE'` 不算故障且不影响 MTTR |
| 5 | `mtbfUsesRunMinutes` | MTBF = run/60/failures；改 `run` 不影响 MTTR |
| 6 | `nullWhenNoFailuresOrNoRun` | 无故障 / 无运行为 null，不是 0 |
| 7 | `spanCrossingWindowIsClipped` | 跨窗口边界只算窗口内时长 |
| 8 | `openSpanUsesNow` | `end_time IS NULL` 用 now 收口，不超 `effectiveTo` |
| 9 | `availabilityMatchesOee` | 同一窗口下与 `reportService.equipmentOee` 的可用性逐台相等 |
| 10 | `spareCostOnlyIssuedInWindow` | `DRAFT` 不计、窗口外不计；`correctiveCost` 只含挂 CORRECTIVE 任务的行 |
| 11 | `checkNgRateIgnoresNaAndDraft` | `NA` 不进分母、`DRAFT` 单不计 |
| 12 | `summaryPoolsInsteadOfAveraging` | 汇总 = Σ/Σ，与「各行平均」不同（构造两行不同分母） |
| 13 | `onlyActiveEquipmentListed` | 无活动设备不出现；显式 `equipmentId` 无数据时仍返回一行 |

外加：`from > to` 交换、跨度 > 366 天报 `10001` 各一条断言（并入用例 13 或 1）。

---

## 8. 自审（Q1–Q12）

**Q1 用区间算故障次数，会不会把「一次故障停机→短暂恢复→又停」算成多次？**
会，MTBF 因此偏小。改对需要「故障事件」对象（SAP Notification）或人工合并，属 §9 不做。当前口径在页面上由 `note` 说明；同一故障多次区间通常也意味着多次真实停机，趋势判断不受影响。

**Q2 未分类停机不计入故障，会不会系统性低估故障率？**
会低估，所以 `unclassifiedDownCount/Minutes` 必须与故障次数**并列展示**，并在 >0 时弹黄色提示。若把未分类直接算故障，则「补原因」会让 MTTR 从难看变好看——用户会以为补录动作改善了设备，方向反了。

**Q3 MTBF 分母为什么不用日历时间或可用时间？**
日历时间让单班设备虚高（夜间不转却算进分母）；可用时间（扣计划停机后）包含 IDLE，缺料待机会抬高 MTBF，等于奖励「没活干」。运行时长是唯一与「坏了才停」直接相关的分母。班外运行被 OEE 计算器单列，不进 run，因此也不会被加班刷高。

**Q4 可用性复用计算器，会不会被它的「未来收口」影响？**
两个接口都做 `effectiveTo = min(to, now)`，且本报表把 `computedTo` 返回给前端展示；测试用已过去日期，避免漂移（坑 130）。

**Q5 备件成本按 `issued_at`，但 M40 的 `issued_at` 是「全部行出库完成」才写——部分成功的单成本会不会漏？**
单头 `ISSUED` 才有 `issued_at`，部分成功的单仍是 `DRAFT`、`total_amount` 为空，本来就不该进成本（ERP 库存虽已部分变动，但 MES 侧还没形成「已领用」结论）。行级 `issued=true` 的成本在下一次全部出库后一次性进窗口——落在出库完成那一刻，而不是首次领用那一刻。已在 §10 已知限制记录。

**Q6 汇总行的可用性能不能对各设备的 availability 求平均？**
不能。设备运行时长差异大（一台 24h、一台 8h），平均各行等于给每台设备相同权重。用计算器 summary（Σrun/ΣplannedProduction）。

**Q7 金额 0 与「无数据」怎么区分？**
`spareCost = 0` 是真值（确实没花钱），显示 `¥0.00`；`mttr/mtbf/checkNgRate = null` 是「样本不足」，显示 `—`。DTO 里用 `BigDecimal` 可空表达，**不用 0 代表缺失**。

**Q8 为什么不在 SQL 里裁剪区间？**
SQL 裁剪要写 `GREATEST/LEAST + EXTRACT(EPOCH)`，等于把计算器的裁剪规则再实现一遍；两处漂移后两个报表数字不一致且极难查。统一在 Java 一份。

**Q9 与 M35 损失瀑布的「设备故障」数字会不会打架？**
会接近但不保证相等：瀑布按 `loss_category` 分组统计**所有** DOWN（含未分类单独一组），并且有 `minStopSeconds` 门槛；本报表只统计故障类、无门槛、且按「区间条数」计次。差异来源写进 `note`：**同一窗口、同一份区间，「故障停机分钟」应与瀑布的 `EQUIP_FAILURE` 行相等**（无门槛时），次数是另一维度。回归时用这个恒等式对一次。

**Q10 点检异常率为什么不用 `ng_count`？**
头级 `ng_count` 与结果行是同一事实的两份存储（M39 提交时写入）。用结果行可以顺带算出分母（OK+NG），且不受「旧数据 ng_count 未回填」影响。

**Q11 权限复用 `rpt:oee` 有没有越权风险？**
`rpt:oee` 已经是「设备分析」域，能看到 OEE 与损失的人本来就能看到停机区间与原因；本报表不新增敏感数据（成本字段见 Q12）。

**Q12 备件成本放进这张表，会不会让只有报表权限的人看到采购成本？**
`spareCost` 是「备件领用金额」，不是采购价；能看到 MRP 与库存的人本来就能看到物料成本。若将来要按角色屏蔽成本列，应在 DTO 层做字段级裁剪，不在 SQL 里（见 §9）。

---

## 9. 不做清单

1. **故障工单 / Maintenance Notification 对象**：M38 的 `CORRECTIVE` 任务承担「谁来修」，再引入 Notification 会让「一次故障」有两张单据，且要重做状态机。
2. **部件级 / 计数器级可靠性**（按轴承、按运行小时、按产量的 MTBF）：需要设备 BOM 与计数器主数据。
3. **Weibull 寿命分布 / 可靠性预测 / 备件需求预测**：样本量与数学假设在中小企业不成立。
4. **人工成本与工时费率**：M38/M40 都没有工时费率，成本只算备件。将来接 ERP 人工费再补。
5. **维修工时成本、外委维修费、停机损失金额**：需要费率与产能价值，属财务口径。
6. **图表**（MTBF 趋势线、帕累托、可靠性矩阵）：先给能对账的表；趋势图等有人真按周看再说。
7. **导出 Excel / 定时邮件报表**：全仓尚无导出基建（ERP 侧 Excel 导入也已否决）。
8. **明细下钻**（点一行看该设备的故障区间清单 / 备件单清单）：`/report/equipment-spans` 已有区间明细抽屉可复用，M41 不做新下钻。
9. **按工位/产线/车间的层级汇总**：需要先定「设备归属产线」的唯一口径，当前一台设备挂多个工位，聚合会重复计数。
10. **快照表与历史留存**：见 D1。
11. **把可靠性指标写进设备台账列表**（`Equipment.vue` 加列）：台账是主数据页，混入 30 天窗口指标会让「同样是这台设备，两个页面两个数」。
12. **回写或告警**（MTBF 低于阈值自动开维修任务）：阈值与动作需要现场确认，等有真实基线数据再设计。

---

## 10. 交付记录（2026-12-23 完成）

### 10.1 落地清单（零迁移）

| 文件 | 动作 |
|---|---|
| `yichen-mes-report/.../dto/EquipmentReliabilityRow.java` | 新增：27 个字段的行模型（全天/班内两套停机口径、成本、维修单、点检全在里面） |
| `yichen-mes-report/.../dto/EquipmentReliabilitySummary.java` | 新增：池化合计 + `equipmentCount`（台账）/`activeEquipmentCount`（有活动） |
| `yichen-mes-report/.../dto/EquipmentReliabilityResult.java` | 新增：`from/to/computedTo` + rows + summary + note |
| `yichen-mes-report/.../repository/ReportRepository.java` | 改：尾部三条聚合 SQL（`spareCostByEquipment` / `correctiveTasksByEquipment` / `checkStatsByEquipment`）+ 三个 record |
| `yichen-mes-report/.../service/EquipmentReliabilityService.java` | 新增：窗口解析 → 停机分桶 → OEE 计算器 → 三条聚合 → 建行/排序/汇总 |
| `yichen-mes-report/.../service/ReportService.java` | 改：注入 `reliabilityService` + 委托 `equipmentReliability` |
| `yichen-mes-report/.../controller/ReportController.java` | 改：`GET /api/v1/report/equipment-reliability` |
| `yichen-mes-admin/src/test/java/com/yichen/mes/EquipmentReliabilityTest.java` | 新增：18 例 |
| `yichen-mes-ui/src/views/report/EquipmentReliability.vue` | 新增：5 张指标卡 + 10 列表（带合计行）+ 口径说明 |
| `yichen-mes-ui/src/api/report.ts` / `router/index.ts` / `views/layout/Index.vue` | 改：接口封装 + 路由 + 侧栏「设备可靠性」（权限复用 `rpt:oee`） |

**未新增表、未占用迁移号**（V52 留给下一个建表里程碑）。

### 10.2 测试结果

`EquipmentReliabilityTest` **18 例全绿**（真实 PostgreSQL 18 + Testcontainers）。用例覆盖：MTTR 只认故障区间、未分类/计划/`MAINTENANCE` 都不算故障、MTBF 用班次内运行分钟、无故障或无运行给 null、跨窗口区间裁剪、开区间按 now 收口、可用性与 `/report/equipment-oee` 逐台相等（1e-12）、备件成本只认窗口内 `ISSUED`、平均修复用工时池化、点检异常率跳过 NA 与草稿、合计池化（97.5 vs 行平均 75）、只列有活动设备、窗口校验（交换、上限 366 天、设备不存在）、已删设备有停机区间仍补行、已删设备只有运行区间不出空行、班内故障分钟与损失瀑布对上。

**全量回归**：78 个测试类 **616 例全绿**（按 5 类一批跑，第 3 批因同机另一仓库的 testcontainers 清理脚本杀掉容器重跑一次，与代码无关，见 AGENTS 坑 50）。

### 10.3 真机核对（18081 + 真库 `yichen_mes`）

造数：新建 `EQ-ACC-01` / `EQ-ACC-02`（挂全天日历 `CAL-FULL`，day 1440 × 7 天），区间手工写库（ACC-01：运行 480 / 故障 60 / 运行 480 / 故障 120 / 运行 300），维修单 1 张（08:10→09:40）、备件单 1 张（¥200，挂该维修单）、点检单 1 张（3 OK / 1 NG）。

窗口 `2026-12-14 ~ 2026-12-20` 实测：ACC-01 可用性 0.125（1260 ÷ 10080）、故障 2 次、MTTR 90.0、MTBF 10.5、平均修复 90.0、备件成本 200.00（其中故障 200.00）、点检 1 单 25%；ACC-02 可用性 0.0099、MTTR/MTBF 为 null。合计可用性 0.0675、MTBF 11.3 —— 与手算逐项一致，且合计是池化而不是行平均。

### 10.4 浏览器回归

`yichen-drama/e2e/mes41-reliability.mjs`（Playwright + 系统 Edge，**23 项全绿**）：侧栏入口、首屏默认区间自带、卡片与口径说明、按单元格核对 ACC-01 的 8 个数与 ACC-02 的空值、可用性 <60% 标红、合计 6.8% / 11.3 / ¥200.00、设备筛选后只剩 1 行、全程 0 `pageerror` / 0 接口 `code≠0`。截图：`mes41-00-sidebar.png`、`mes41-01-range.png`、`mes41-02-filter.png`。

### 10.5 已知限制

- **已删设备只能给 `run=0` 的行**：`base_equipment` 被删后没有班次区间，OEE 计算器算不出运行分钟，所以这类行只补「停机次数/成本/点检」这些不依赖日历的列；为避免刷出整屏空行，**只有存在停机区间（`DOWN`）时才补行**，纯运行区间的已删设备不列（用例 `deletedEquipmentWithOnlyRunningSpanNotListed` 锁死）。
- **合计的「有活动台数」可能大于台账台数**：已删设备的历史数据被算进分母时 `activeEquipmentCount > equipmentCount`，页面显示为「有活动设备 N 台 / 台账 M 台」，不做平账。
- 同一故障被信号切成多段会算多次（D2 已声明，属行业近似）。
