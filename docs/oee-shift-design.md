# 设备日历绑定与 OEE/TEEP 班次口径（M36-B）

> 承接 M36-A（`docs/work-calendar-design.md`）：日历已经能表达「一天几个班 + 哪天不上 + 周末半天」，
> 但两个设备报表还在用「24 小时 × 天数」当分母，配了班次对 OEE 一点影响都没有。
> M36-B 把「设备 → 日历」这条线接上，并把 OEE / TEEP / 损失瀑布统一到**班次可用时间**口径。

## 1. 现状与缺口

### 1.1 现在是怎么算的

`EquipmentOeeCalculator`（`/report/equipment-oee`，设备口径）：

```
windowMinutes = Duration.between(from, to)          // 窗口墙钟，24h × 天数
run / down / idle = Σ 状态区间 ∩ 窗口
uncovered  → 并入 idle
planned    = run + down                             // 「计划时间」= 有状态的时间
A          = run / planned
utilization= run / windowMinutes                    // 单窗口，多设备时会 >100%
```

`EquipmentLossCalculator`（`/report/equipment-loss`，M35）：

```
calendarSeconds = windowSeconds × 设备数
planned(计划停机) = 主数据 planned=true 的 DOWN
可用            = 日历 − 计划停机
A               = run / (run + downTotal)
utilization     = run / (window × 设备数)            // 已按设备数归一
```

### 1.2 缺口

1. **设备台账没有 `calendar_id`**：只有 `base_station.calendar_id`。设备换班、单机两班、周末停线这些事实表达不出来。
2. **分母是墙钟，不是班次**：一台只开两班（720 分钟/天）的设备，周末与夜里全被算进分母 → OEE 被稀释到看不出改善；行业里 OEE 的分母是**计划生产时间**（班次 − 计划停机）。
3. **`A = run / (run + down)` 不是 OEE 的可用性**：这是「有状态时间里的运行占比」，属于设备可用率的另一种说法。ISO 22400 的 A 是 `run / planned production time`。M35 的损失瀑布已经换成「可用 = 日历 − 计划停机」，两个页面的 A 从 M35 起就不是一个东西（只是当时日历 == 窗口，所以数值恰好接近）。
4. **非班次时间运行没有名字**：设备下班后还在跑（加班没录例外、调试、私自开机）现在被算进 `run`，等于「越违规 OEE 越高」。
5. **两个页面的 utilization 口径不同**：OEE 页 `run / 单个窗口`（多设备会 >100%），损失页 `run / (窗口 × 设备数)`。同一区间两页两个数，正是坑 121 那类问题。

## 2. 设计决策

### D1 设备绑日历（V47）

`base_equipment` 加 `calendar_id BIGINT`（可空）。解析链与工位一致：

```
设备绑了 → EQUIPMENT（用设备自己的日历）
没绑 → 默认日历（is_default=true 且启用）
没默认 → FALLBACK（内置 周一至周五 08:00 / 480 分钟，等价 M36-A 的兜底单班）
```

`CalendarService` 新增 `resolveForEquipment(Long equipmentId)`，返回 `Resolved(source, calendarId, calendarCode, spec)`；
`source ∈ EQUIPMENT / DEFAULT / FALLBACK`。**工位的 `resolveForStation` 与设备的 `resolveForEquipment` 共用同一个私有 `resolveByCalendarId`**，
不复制解析逻辑。

### D2 日历时间取代窗口时间

```
calendarMinutes = |[from, to) ∩ 该设备的班次区间|
offShiftMinutes = windowMinutes − calendarMinutes      // 非班次时间，单列
```

`offShift` **不进任何比率的分母**，但要在页面上显示出来——用户需要看到「这个窗口里只有 1/3 是生产时间」，
否则会疑惑「为什么日历时间比我选的 7 天少这么多」。

### D3 状态区间也要按班次裁剪

只换分母不裁分子的话，`run` 可能大于 `calendarMinutes`，A 会超过 1。所以：

```
run / down / idle = Σ (状态区间 ∩ 该设备班次区间)
offShiftRun      = Σ (RUNNING 区间 ∩ 非班次时间)        // 单列，异常信号
missing          = calendarMinutes − (run + down + idle)  // 未采集缺口
```

恒等式：`calendar = run + down + idle + missing`、`calendar + offShift = window`。

**`missing` 仍然并入 OEE 页的 `idle` 展示**（M9-B 起的语义：「没采集」宁可显性变差也不当满负荷），
但结果里额外给 `missingMinutes` 字段——损失瀑布页要继续单列「未采集缺口」，
两页对账时用户能看出 `idle(OEE页) = idle + missing`。

`offShiftRun > 0` 时页面黄条提示「有 N 分钟在非班次时间运行，请确认是否漏配加班例外」——这是把过去的「静默算成运行」变成可见事实。

### D4 ISO 22400 三率与 TEEP

单设备：

```
plannedProductionMinutes = calendarMinutes − plannedStopMinutes
A     = run / plannedProductionMinutes
P     = min(1, idealMinutes / run)
Q     = good / (good + scrap)
OEE   = A × P × Q
loading = plannedProductionMinutes / windowMinutes        // 班次内有多少是计划要生产
TEEP    = OEE × loading
utilization = run / windowMinutes                          // 绝对空转，保留
```

汇总行（多设备）：分子一律 Σ，`calendarMinutes` 是各设备班次分钟之和，**分母用设备小时 `windowMinutes × 设备数`**——
否则「10 台设备各开 480 分钟」的 loading 会算成 480/1440 而不是 4800/14400。

- `loading` 与 `utilization` 是两件事：`loading` 回答「排产时间占了多少墙钟」，`utilization` 回答「设备真正在跑多少墙钟」。TEEP 用前者（ISO 定义），页面两个都显示。
- 分母为 0（整段窗口都不上班）时 A / OEE 返回 null 而不是 0——`null` 表示「这段时间不生产，谈不上效率」，0 会被误读成「效率极差」。这条与 M35「未接采集的可用性为空而不是 100%」同一原则。
- **汇总行**：`calendarMinutes` 是各设备班次分钟之和，`windowMinutes` 要乘设备数（设备小时），否则多设备汇总的 loading / utilization 会失真。顺带把 OEE 页汇总的 utilization 从「单窗口」改成「窗口 × 设备数」，与损失页对齐（缺口 5）。

### D5 计划停机只扣班次内，且必须与「损失停机」分开

两件事：

1. **只扣班次内**：`planned=true` 的 DOWN 区间，只有落在班次内的部分进 `plannedStopMinutes`；班次外的「计划停机」本来就不生产，扣了会二次缩小分母。
2. **必须能分开**：现在 `EquipmentOeeCalculator.SpanRow` 只有 `state`，**没有 `reasonCode`**，所以它根本分不出「计划保养」和「设备故障」。M36-B 给它加 `reasonCode`，并传入 `Set<String> plannedReasonCodes`（来自 `dev_stop_reason.planned=true`）：
   - `plannedStopMinutes` = DOWN 且 `reasonCode ∈ plannedReasonCodes`
   - `downLossMinutes` = 其余 DOWN（含未分类）——**这一项不再进 A 的分母**，只进损失瀑布

参考实现已经在 M35 的 `EquipmentLossCalculator` 里（它早就按 `planned` 拆开了），这次是把同一套拆分补到 OEE 侧。

### D6 损失瀑布同步（15 → 17 行）

M35 的瀑布第一行是「日历时间 = 窗口 × 设备数」。日历变成班次之后，必须在最前面再补一层「窗口」，
否则「非班次时间」这个扣减项会排在第一行，读的人不知道它是从哪扣的。完整行序（括号内为缩进层）：

```
1  WINDOW       窗口时间      (0)   = 窗口 × 设备数
2  OFF_SHIFT    非班次时间    (1)   = 窗口 − 日历
3  CALENDAR     日历时间      (0)   = Σ 各设备班次分钟
4  PLANNED      计划停机      (1)
5  AVAILABLE    可用时间      (0)   = 日历 − 计划停机
6  DOWN         停机损失      (1)
7  DOWN_EQUIPMENT / 8 DOWN_EXTERNAL / 9 DOWN_UNCLASSIFIED / 10 DOWN_MICRO   (2)
11 IDLE         闲置          (1)
12 MISSING      未采集缺口    (1)
13 RUN          运行时间      (0)
14 SPEED        降速损失      (1)
15 NET_RUN      净运行时间    (0)
16 QUALITY      质量损失      (1)
17 GOOD         合格品时间    (0)
```

- 恒等式两条：`WINDOW = OFF_SHIFT + CALENDAR`、`CALENDAR = PLANNED + DOWN + IDLE + MISSING + RUN`。
- 前端表格、`EquipmentLoss.vue` 的说明、`yichen-e2e/e2e/mes35-loss.mjs` 的「瀑布 15 行」断言同步改 **17**。
- `downMinutes` 两页仍然相等（同一批区间），`A` 两页也改成同一个公式（M35 时 loss 页是 `run/(run+downTotal)`，现在统一为 `run/plannedProduction`）。
- 设备各自的日历不同 → 瀑布的「日历」是各设备班次分钟之和，不能再用「窗口 × 设备数」；`WINDOW` 仍是 `窗口 × 设备数`。

### D7 不设口径开关，直接改对

不提供 `oee-calendar-mode=CALENDAR|WINDOW` 开关：两套口径并存会让页面出现两个 OEE（坑 62：两套账龄表给出两个数字，用户先怀疑系统坏了）。
代价是**历史对比会变**（同一区间的 OEE 会上升，因为分母变小），所以：

- `note` 固定写清「分母已从窗口时间改为班次可用时间；非班次时间单列，不参与比率」；
- 页面顶部同时显示「窗口 / 日历 / 计划生产」三个时间，用户能自己看出差在哪；
- `AGENTS.md` §7 记录这次口径变更，避免后续有人「修复」回去。

### D8 日期区间与「未来时间」收口不变

`to` 仍按 `min(now, to)` 收口（既有行为），但 **`offShift` 用收口后的窗口算**，否则「选到今天」时未来那几小时会被算成非班次时间。

### D9 前端

- `views/base/Equipment.vue`：表格加「工作日历」列（显示编码 + 名称，空显示「默认」）；表单加 `calendarId` 下拉（`clearable`，占位「空 = 默认日历」），与工位页同款。
- `views/report/Analysis.vue`（设备口径）：
  - 指标卡**只加两张**：「日历时间」「TEEP」（现有 6 张卡已占满一行，再加两张会换行挤压图表高度）；「装载率」不占卡片，进表格列。
  - 表格加「装载率」「TEEP」两列并给「计划生产」列（列宽按最长值算，坑 59，`TEEP` 的 `%` 不许折行）；「时间利用率」tooltip 明确写「运行 / (窗口 × 设备数)」。
  - `offShiftRun > 0` 时在表头上方出黄条「有 N 分钟在非班次时间运行，请确认是否漏配加班例外」。
  - 「停机」列**继续显示全部 DOWN**（口径不变，用户熟悉），tooltip 补一句「其中计划保养 X 分钟（不计入可用性分母）」。拆成两列会挤掉主列，
    而且计划停机本来就该是「已知的、不怪设备的时间」，放在 tooltip 里点开才看更合适。
- `views/report/EquipmentLoss.vue`：瀑布多一行「非班次时间」，说明文案同步。

### D10 模块依赖：report 单向依赖 base

`report` 现在只依赖 `common` + `framework`，而它要实现 D1–D6 必须能读 `base_equipment.calendar_id` 并展开班次区间（算法在 `base` 的 `CalendarSpec` + `CalendarSlotPort`）。

**决策：`yichen-mes-report` 增加对 `yichen-mes-base` 的依赖**（不依赖 execution / quality / openapi）。理由：

1. 分层是 `common ← framework ← base ← {execution, quality, openapi, report} ← admin`，report → base 是**单向、不成环**；base 不依赖任何业务模块。
2. 日历区间算法只有一份（M36-A 已经把它收敛到 `CalendarSpec` + `CalendarSlotPort`），report 自己再写一遍就是第二套口径。
3. 报表本来就要读设备主数据（名称、编码、日历），依赖 base 是自然的。

这条等于修正 `AGENTS.md` 里「业务模块之间不互相依赖」的表述为「业务模块之间**只能**单向依赖主数据层 base，非主数据模块之间一律走 SPI」——`quality → execution`、`openapi → execution` 早就是这种形状，只是文档没写清。

### D11 SPI 补一个区间方法

`CalendarSlotPort` 现有 `slots(spec, LocalDate)`，report 需要任意区间。加默认方法：

```java
default List<Slot> slots(CalendarSpec spec, LocalDateTime from, LocalDateTime to)
```

默认实现：从 `from.toLocalDate().minusDays(1)` 循环到 `to.toLocalDate()`，逐日调 `slots(spec, d)`，与 `[from, to)` 求交。

**必须从 from 前一天开始**：`intervalsOf(d)` 返回的是「起始日 = d」的区间，前一天 22:00 起的夜班会跨进 from，从 from 当天起循环就会漏掉它。
**必须按 `(shiftCode, start)` 去重**：`ApsCalendar` 的区间已经按 d-1/d/d+1 合并过，同一段夜班在 d 与 d+1 的调用里都可能出现；不去重会让日历时间翻倍。实现类不用改。

### D12 FALLBACK 时由 base 造内置 spec

`resolveForStation` / `resolveForEquipment` 在「一个日历都没有」时返回 `Resolved(source=FALLBACK, spec=null)`——
report 侧若自己造兜底区间，就是第二份「周一至周五 08:00 / 480 分钟」的定义。

新增 `CalendarService.specOf(Resolved resolved)`：`spec` 非空时原样返回，为空时返回
`new CalendarSpec("FALLBACK", "内置兜底", "1111100", "08:00", 480, List.of(), Map.of())`。

不动 `resolveForStation` 的既有语义（M36-A 的 `resolveChainReportsSource` 断言 `spec == null` 保持），
report 一律用 `specOf(...)` 取 spec。这样「兜底单班」仍然只有一处定义（`ApsCalendar.fallback()` 与这里参数一致，
落测试时用一条断言把两者对齐）。

### D13 取数不要 N+1

一次查全部涉及的设备（含 `calendar_id`）、一次查涉及的日历（`base_calendar`）、一次查班次、一次查窗口内例外，在内存里按 `calendarId` 分组。
7 天窗口、几十台设备的真实数据量下，四张表各一条 SQL 就够；逐设备调 `resolveForEquipment` 会变成 N 次五连查。

## 3. 迁移（V47）

```sql
ALTER TABLE base_equipment ADD COLUMN calendar_id BIGINT;
COMMENT ON COLUMN base_equipment.calendar_id IS '排程/报表用工作日历，空=默认日历（M36-B）';
```

不灌数据：既有设备全部走默认日历，等于「设备日历 = 默认日历」，而默认日历在 M36-A 之前就是「周模式 + 单班」的兜底——口径变化只来自「窗口 → 班次」，与绑定与否无关。

## 4. 后端清单

| 模块 | 文件 | 改动 |
|------|------|------|
| admin | `V47__equipment_calendar.sql` | 加列 |
| base | `entity/Equipment.java` | `calendarId` |
| base | `controller/EquipmentController.java` | `calendarId=null` 显式清（与 `StationController` 同款，坑 76） |
| base | `service/CalendarService` + `impl` | `resolveForEquipment`（与 `resolveForStation` 共用私有解析）、`specOf(Resolved)`（D12）、`Map<Long, CalendarSpec> specs(Collection<Long> calendarIds)`（一次查班次+例外，供报表批量用） |
| base | `service/CalendarSlotPort.java` | `slots(spec, from, to)` 默认方法 |
| report | `pom.xml` | 加 `yichen-mes-base`（D10） |
| report | `repository/ReportRepository` | **一条 SQL** 查全部涉及设备的 `id/code/name/calendar_id`；班次与例外交给 `CalendarService.specs(...)`（不是逐设备调 `resolveForEquipment`，见 D13） |
| report | `service/EquipmentOeeCalculator` | `SpanRow` 加 `reasonCode`；输入加 `Map<Long, List<Interval>> calendarByEquipment` 与 `Set<String> plannedCodes`；**在计算器内部**做「区间 ∩ 日历」与「区间 ∩ 非班次」（纯计算，可单测）；输出加 `calendarMinutes / offShiftMinutes / offShiftRunMinutes / plannedStopMinutes / downLossMinutes / plannedProductionMinutes / loading / teep` |
| report | `service/EquipmentLossCalculator` | 输入同上（`Map<Long, List<Interval>>` + `SpanRow 的 start/end 仍原样传入`，内部按设备裁剪）；瀑布 16 行；`calendarSeconds = Σ 各设备班次秒`；A 改 `run/plannedProduction` |
| report | `service/ReportService` | 两个方法都先解析设备日历 → 展开区间 → 交给计算器；`note` 更新 |
| report | `dto/EquipmentOeeRow`、`EquipmentOeeResult`、`EquipmentLossResult` | 新字段 |

计算器保持「纯函数、无 Spring、可单测」：日历区间由 `ReportService` 解析好传进来，计算器不知道日历长什么样。

## 5. 前端

见 D9。列宽预算（坑 38/43/59）：设备口径表现有 9 列 1106px，加「装载率」「TEEP」两列后按 1560 视口算仍有余量，但**「非班次运行」不单独占列**（只在提示条出现），避免为低频信号挤掉主列。

## 6. 测试清单（20 例）

### `EquipmentOeeCalculatorTest`（纯计算，现有 6 例 + 新增 5 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `calendarClipsSpans` | 窗口 24h、日历 08–12/13–17，RUNNING 全天 → run=480，不是 1440 |
| 2 | `offShiftRunListed` | 20:00–22:00 运行在非班次 → `offShiftRunMinutes=120`、不进 A |
| 3 | `plannedStopShrinksDenominator` | 日历 480、run 400、计划停机 60 → `plannedProduction=420`、`A=400/420≈0.9524` |
| 4 | `noCalendarYieldsNullRates` | 整段窗口不上班 → A/OEE 为 null（不是 0），`loading=0` |
| 5 | `plannedAndLossSplit` | 同一段 DOWN 里 60 分钟计划保养（`planned=true`）+ 40 分钟设备故障 → `plannedStop=60`、`downLoss=40`，只有前者扣分母 |

### `EquipmentOeeShiftTest`（集成，9 例）

| # | 用例 | 断言 |
|---|------|------|
| 6 | `twoShiftCalendarHalvesWindow` | 7 天窗口 + 两班日历 → `calendarMinutes=5040`（720×7），`offShift=5040` |
| 7 | `equipmentCalendarOverridesDefault` | 设备绑四小时日历、默认是两班 → 用设备的 |
| 8 | `unboundEquipmentUsesDefault` | 不绑 → `source=DEFAULT`，数值等于按默认日历算 |
| 9 | `allCalendarsDisabledFallsBack` | 全部停用 → `source=FALLBACK`（08:00/480 周一至五） |
| 10 | `plannedStopOnlyInsideShift` | 计划停机 22:00–23:00（非班次）→ 不扣分母 |
| 11 | `multiEquipmentCalendarSummed` | 两台设备不同日历 → 汇总日历 = 各自之和 |
| 12 | `teepEqualsOeeTimesLoading` | `TEEP == OEE × loading`（4 位小数内） |
| 13 | `offShiftRunDoesNotInflateAvailability` | 非班次运行 300 分钟 → A 不变、`offShiftRun=300` |
| 14 | `summaryUtilizationUsesEquipmentHours` | 2 台设备各跑一半 → 汇总 utilization ≈ 0.5，不是 1.0 |

### `EquipmentLossShiftTest`（集成，4 例）

| # | 用例 | 断言 |
|---|------|------|
| 15 | `waterfallHasWindowAndOffShift` | 瀑布 **17** 行；第 1 行「窗口时间」、第 2 行「非班次时间」、第 3 行「日历时间」 |
| 16 | `waterfallIdentityHolds` | 两条恒等式同时成立：`窗口 = 非班次 + 日历`、`日历 = 计划停机 + 停机损失 + 闲置 + 缺口 + 运行` |
| 17 | `downMatchesOeePage` | 同区间两页 `downMinutes` 相等、`A` 相等 |
| 18 | `calendarIsSumOfEquipment` | 两台设备各自日历 → 日历 = Σ，不是窗口 × 2 |

### 前端/回归（2 例，脚本内断言）

| # | 用例 | 断言 |
|---|------|------|
| 19 | `equipmentPageBindsCalendar` | 设备页能选/清空日历，列表显示「默认」 |
| 20 | `oeePageShowsCalendarAndTeep` | 设备口径出现「日历时间 / 装载率 / TEEP」，且 `窗口 ≥ 日历 ≥ 计划生产`（全时段上班时三者相等也算对） |

现有 `EquipmentOeeCalculatorTest` 6 例里有 5 例会因口径变化而改期望值——这是口径修正的正常代价，改期望时要在用例名/注释里写明「M36-B 起分母是班次可用时间」。

## 7. 自审

**Q1 为什么把「计划时间」的定义从 `run + down` 换成 `calendar − plannedStop`？** 因为 `run + down` 是「设备有状态记录的时间」，一台 24 小时开着的设备分母恒等于窗口，等于「永不空闲」；而 OEE 的语义是「计划要生产的时间里有多少真正产出」。前者会把「没人上班」也算成满负荷，后者才能反映改善。对标 ISO 22400 与 Odoo `mrp.workcenter` 的 `capacity` 计算（按 `resource_calendar` 扣非工作时段）。

**Q2 不设开关，历史 OEE 会跳变，用户会不会以为坏了？** 会。所以 D7 要求三件事同时做：note 写清、页面并列显示窗口/日历/计划生产三个时间、AGENTS 记录。跳变方向是**上升**（分母变小），且在「窗口 == 班次」的老数据上（没有班次子表的日历只有单班 480 分钟）变化会很大——这点必须在验收时用真机数据算一遍并写进交付记录。

**Q3 设备与工位都绑日历，同一台设备到底听谁的？** 听设备的（D1 优先级 EQUIPMENT > DEFAULT）。工位日历影响**排程**（工序排到哪个工位），设备日历影响**报表**（这台设备什么时候该转）。两者语义不同，不要合并成一个字段。

**Q4 非班次运行不参与 OEE，会不会掩盖异常？** 不会掩盖，而是**单列**：`offShiftRunMinutes` 有值就出黄条。把它算进 run 才是掩盖（会让 A 变好）。

**Q5 多设备汇总的 loading/TEEP 怎么算？** 分母用设备小时（`window × 设备数`），分子用各设备班次分钟之和。与损失页的 `utilization` 对齐后，两个页面的汇总数可以互相验证。

**Q6 计划停机为什么只扣班次内？** 班次外的停机本来就不占用生产时间；扣两次会让分母变成「班次 − 计划停机 − 班次外计划停机」，可能变负数。

**Q7 report 依赖 base 真的不成环吗？** base 的 pom 只有 common + web + mybatis + lombok，不依赖 report/execution/quality；report 依赖 base 后，admin 仍能装配全部。已在设计里查过 pom，落地时再用 `mvn -pl yichen-mes-report dependency:tree` 复核一次。

**Q8 为什么不把区间算法放进 common？** common 目前是纯工具（Result / ErrorCode / BaseEntity / LossCategory），塞进「日历展开 + 例外」这种业务规则会让它变成又一个业务模块；而且 execution 的 `ApsCalendar` 与 base 的 `CalendarSpec` 已经收敛过一次，再下沉要动排程，风险大于收益。

**Q9 `CalendarSlotPort` 加默认方法会不会破坏 execution 的实现？** 不会，默认方法按天循环调用既有抽象方法，`CalendarSlotAdapter` 一行不改。但要注意「按天循环 + 求交」不能让跨夜段重复计入：`intervalsOf(d)` 已按 d-1/d/d+1 合并，同一段夜班在 d 与 d+1 都会出现 → **必须按 `(shiftCode, start)` 去重**，或者干脆用 `start.toLocalDate()` 归属只取一次。落地时用后者（与 D2 的「归起始日」一致）。

**Q10 两个报表的 `note` 都变长了，会不会没人看？** 会。所以 note 只保留「分母是什么 + 非班次去哪了」两句，细节放设计文档与页面 tooltip。

**Q11 DOWN 拆成两桶后 `downCount` 还算不算全部停机次数？** 算。`downCount` 是「停机事件数」，计划保养也是一次停机；
拆的只是分钟数归属（`plannedStopMinutes` / `downLossMinutes`），`downCount` 仍是全部 DOWN 区间数，跟 M35 损失瀑布的「停机次数」对得上。

**Q12 结果 DTO 加字段会不会把前端全部打挂？** 前端不会（按字段名取值，多字段无影响）。但 `EquipmentOeeRow`（17 个字段）、
`EquipmentOeeResult`、`EquipmentLossResult.Summary` **都是 record**，扩字段会打断所有 `new XxxRow(...)` 调用：
计算器里 3 处 + 现有 `EquipmentOeeCalculatorTest` 6 例 + `EquipmentLossCalculatorTest` 6 例。
落测试前先 `grep -rn "new EquipmentOeeRow(\|new EquipmentLossResult.Summary("` 把构造点列全，别指望编译器只报一处。
## 8. 不做

- 设备日历继承产线/车间（与工位一致：只支持设备 / 默认两级 + 兜底）
- 按设备类别批量绑日历（等有真实诉求再做）
- 设备级「计划产量」与实际产量对比（那是 MES 排产口径，不是 OEE）
- 能耗类指标（PUE / 单件能耗）
- 把损失瀑布改成 16 行之外的更细拆分（如把「闲置」再拆成待料/待单）
- 历史数据回填（口径变化不回改历史报表，页面按当前口径重算）

## 9. 交付记录

### 9.1 落地清单

后端（MES）：

| 文件 | 改动 |
|------|------|
| `db/migration/V47__equipment_calendar.sql` | 新建：`base_equipment.calendar_id BIGINT` + 列注释，不灌数据 |
| `base/entity/Equipment.java` | 加 `calendarId` |
| `base/service/EquipmentService.java` + `impl` | 加 `updateEquipment`：`updateById` 后若 `calendarId == null` 再显式 `lambdaUpdate().set(..., null)`（坑 16 的设备版） |
| `base/controller/EquipmentController.java` | `update` 改调 `updateEquipment`，解绑能真正落库 |
| `base/service/CalendarSlotPort.java` | 加区间默认方法 `slots(spec, from, to)`：从 `from-1d` 起循环、与 `[from,to)` 求交、按 `shiftCode@start` 去重（跨夜段在 d 与 d+1 都会出现） |
| `base/service/CalendarService.java` + `impl` | 加 `resolveForEquipment` / `specOf` / `specs(Collection)` / `fallbackSpec()`（D12、D13） |
| `report/pom.xml` | 加 `yichen-mes-base` 依赖（D10 单向） |
| `report/service/EquipmentOeeCalculator.java` | 重写：班次内/外两桶、`reasonCode` + `plannedReasonCodes` 拆计划停机与损失停机、`missing` 并入 idle 展示、`loading`/`teep`、汇总分母设备小时 |
| `report/service/EquipmentLossCalculator.java` | 重写：区间按班次裁剪、瀑布 17 行、A 的分母改可用时间、`collected` 守卫 |
| `report/service/ShiftInterval.java` | 新建 record（让计算器不依赖 base） |
| `report/dto/EquipmentOeeRow.java` | 17 → 26 字段（`plannedMinutes` → `plannedProductionMinutes`） |
| `report/dto/EquipmentLossResult.java` | `Summary` 加 `windowMinutes/calendarMinutes/offShiftMinutes`（共 22 字段） |
| `report/repository/ReportRepository.java` | 加 `equipmentRefs`（一次查设备 + `calendar_id`）；删死代码 `equipmentCount` / `equipmentInfos` / `EquipmentInfoRow` |
| `report/service/ReportService.java` | 加 `planCalendars`（解析链 + 批量取 spec + 展开 ShiftInterval），两个报表改用班次口径 |

前端（yichen-mes-ui）：

| 文件 | 改动 |
|------|------|
| `views/base/Equipment.vue` | **新建**设备台账页：列表（编码/名称/型号/厂商/工位/状态/日历）+ 新增/编辑（含工作日历下拉） |
| `router/index.ts`、`views/layout/Index.vue` | 加 `base/equipments` 路由与侧栏「设备台账」（权限复用 `base:factory`，不新增权限码） |
| `views/report/Analysis.vue` | OEE 设备口径：加「日历 / 非班次」列（含来源小字与计划停机）、「利用率 / 装载」双行、「TEEP」列；FALLBACK 黄条；三个表头 tooltip |
| `views/report/EquipmentLoss.vue` | 瀑布标题写明班次口径；可用性 hint 改「运行 / (日历 − 计划停机)」；日历/可用卡 hint 补窗口与非班次 |

回归脚本（`yichen-e2e/e2e/`）：

| 文件 | 改动 |
|------|------|
| `e2e/mes36b-equipment-calendar.mjs` | 新建，15 项：侧栏入口 → 列表 → 绑/解绑日历 → OEE 三列 + 黄条 → 瀑布 17 行 |
| `e2e/mes35-loss.mjs` | 瀑布行数 15 → 17，标题注释同步 |

### 9.2 测试实跑

纯计算（`EquipmentOeeTest` 11 例 + `EquipmentLossCalculatorTest` 6 例）+ 集成（`EquipmentOeeShiftTest` 9 例 + `EquipmentLossShiftTest` 4 例）= **30 例全绿**。

集成两类的关键值：

| 用例 | 断言要点 |
|------|----------|
| `twoShiftCalendarHalvesWindow` | 三班 720/天 × 7 天 = 5040，非班次 5040，两者之和 = 窗口 10080（**跨夜夜班的 12-06 23:00→12-07 03:00 只算窗口内 180 分钟**也计对） |
| `equipmentCalendarOverridesDefault` | 同窗口两台设备：绑三班的 5040 / 未绑的走默认单班 1200，来源分别 EQUIPMENT / DEFAULT |
| `allCalendarsDisabledFallsBack` | 默认日历 DISABLED + 设备不绑 → FALLBACK 480 × 5 = 2400（不是 0） |
| `plannedStopOnlyInsideShift` | 22:00–23:00 的计划停机落在班次缝里 → `plannedStop = 0`，但 `downCount` 仍计 1 |
| `multiEquipmentCalendarSummed` | 汇总日历 720 + 240 = 960，不是 1440 × 2 |
| `teepEqualsOeeTimesLoading` | `teep == oee × loading`，`loading = 720/1440 = 0.5`，A = 240/720 = 0.3333 |
| `offShiftRunDoesNotInflateAvailability` | 班次内 240 + 班次外 120 → run 240 / offShiftRun 120 / A 仍是 0.3333 |
| `summaryUtilizationUsesEquipmentHours` | 两台各满班 → run 1440、utilization 1440/(1440×2) = 0.5（单窗口口径会算成 1.0） |
| `lossCalendarClipsSpans` | 24 小时开动 → 日历 720、非班次 720、RUN 720、MISSING 0 |
| `lossPlannedStopSeparated` | 计划停 60 + 故障 30 → PLANNED 60 / AVAILABLE 660 / DOWN 30 / MISSING 390，且 `可用 = 损失+闲置+缺口+运行` |
| `lossWindowFirstRow` | 首行 key=WINDOW、level=0、10080；两条恒等式成立；瀑布 17 行 |
| `lossSummaryAggregates` | 两台不同日历 → 窗口 2880（×2 台）、日历 960、非班次 1920 |

写测试时踩到一条：**日历工作日不是全周时，单日窗口的日历分钟会少算前一天的跨夜补偿**（周一窗口 08:00/240×2 + 夜间 23:00 只到 24:00 = 540，而非 720）。这不是 bug，是「前一天不上班就没有凌晨那段夜班」的正确结果——集成用例统一改用 `1111111` 让每日边界可预期，避免把正确行为写成失败断言。

### 9.3 真机验收

`/tmp/mes36b_accept.py` **15 项全过**：设备 PUT 绑日历 → GET 回读 → `/report/equipment-oee` 出现该设备且 `calendarSource=EQUIPMENT`、含 `calendarMinutes/offShiftMinutes/plannedStopMinutes/loading/teep` → PUT 解绑 → `calendarId` 回到 null → 损失报表瀑布 17 行、首行 WINDOW、汇总含三个新字段。

手算交叉核对（`/tmp/mes36b_num.py`，窗口 = 近 7 天到今天 10:08）：

- 绑 `CAL-4H`（08:00/240、周一至五）：4 个完整工作日 × 240 + 今天 08:00–10:08 的 128 分钟 = **1088** ✓
- 解绑（真机无 `is_default=true` 的日历 → FALLBACK 480）：4 × 480 + 128 = **2048** ✓
- 差 −960 分钟，正是「设备日历 vs 兜底日历」的差，说明解析链真在生效，不是配置了没读。

### 9.4 浏览器回归

`yichen-e2e/e2e/mes36b-equipment-calendar.mjs` **15 项全绿、0 pageerror、0 code≠0**；`mes35-loss.mjs` **21 项全绿**（瀑布 17 行）。

回归中修掉的两个视觉问题（都是坑 59 的复发）：

1. 第一版列宽总和超容器，「停机次数」被 fixed 列压成「停机」——删掉「数据源」列（日历来源已在小字里）并压窄定宽列。
2. 第二版仍挤，「合格 / 报废」被「操作」列盖住半个数字——把「时间利用率」与「装载率」合并成双行一列（两者只差计划停机），四个比率列 90→84，停机次数 90→76，合格/报废 110→96，操作 80→72，总和降到约 1264。

侧栏断言也踩了一次：`el-menu` 折叠时子项文本是隐藏的，`innerText` 取不到 → 先点「基础建模」展开再查 `.el-menu-item`。

### 9.5 已知限制

- 设备台账页是 M36-B 顺带补的（此前设备只能通过「设备接入」间接触及，没有维护入口）；只做编码/名称/型号/厂商/工位/状态/日历，不含台账类字段（原值、折旧、保养计划）。
- 不设口径开关（D7）：升级后历史区间的 OEE 会按新分母重算，与升级前的数字不可比；页面 note 已写明口径，跨版本对比请以本文档为准。
- `report` → `base` 是新的单向依赖（D10）；`base` 不允许反向依赖 `report`，否则成环。
