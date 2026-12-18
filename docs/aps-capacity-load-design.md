# 产能负荷图（APS-3A）设计

> 分段：APS-3 拆成 A/B/C/D 四块，**本组件只做 A**（只读负荷视图）。
> APS-3B 工位并行产能已完成（见 `docs/aps-parallel-capacity-design.md`）；APS-3C 车间资源池已完成（见 `docs/aps-workshop-pool-design.md`）；3D 插单增量重排暂缓（用户已决定不做）。

## 1. 问题

排程结果目前只能以「方案明细」逐行读：要回答「下周 ST-M9A 还有多少空」得把 14 天的明细一行行加起来，
而且跨天工序（`12-17 11:50 → 12-18 12:00`）到底算哪天完全看不出来。结果就是：

- 接单前无法判断「这周车间是否还有余量」；
- 排出来的方案是否真的塞满了工位，只能靠感觉；
- 后续要做「插单增量重排」时，连「插得进去吗」都没有判据。

对标 SAP 的 **capacity load / leveling**（工作中心负荷）、Odoo 的 **work center load**：
先有「按资源 × 时间桶的负荷 vs 可用产能」这张表，才谈得上均衡。

## 2. 目标与非目标

**目标**

1. 按「工位 × 日期」给出：已排负荷分钟、日可用分钟、利用率、是否超载；
2. 跨天工序**按工作日历切分到天**（250 分钟跨两天就要落成 10 + 240，不能整笔记在第一天）；
3. 纯只读，不动任何排程行为、不写库。

**非目标**（明确不做，避免越做越像 MES 里的排程器）

- 不做产能均衡（leveling）与拖拽调整；
- 不改 APS-1/APS-2 的排程算法；
- 不做「按工序类型 / 按物料」的产能折算，只按工位分钟数；
- 不做并行产能（一台设备同时做 N 件）——那是 APS-3B，已由 `docs/aps-parallel-capacity-design.md` 实现（`base_station.capacity`）。

## 3. 口径

### 3.1 负荷来源必须与排程的「占用」同源

负荷 = **所有 `APPLIED` 方案里 `SCHEDULED` 的明细**，排除工单已 `COMPLETED` / `CANCELED` 的行。
这与 `ApsScheduleServiceImpl.loadBusySlots` 完全一致，是硬要求：

> 两套账最典型的翻车方式，是负荷图把 `PREVIEW` 方案也算进去，于是「图上满了、排程却还能排进去」，
> 用户从此不信任何一个数。**预览不占产能**，预览只是「如果这样排会怎样」。

不新建快照表：明细本身就是事实，`APPLIED` 方案被 `SUPERSEDED` 后自然不再计入（状态过滤已覆盖）。

### 3.2 跨天切分

新增 `ApsCalendar.splitByDay(start, end)`，返回 `List<DaySlice(date, minutes)>`（**只算班次内分钟**）：

```
for date in [start.toLocalDate(), end.toLocalDate()]:
    if not isWorkingDay(date): continue
    from = max(start, dayStartOf(date))
    to   = min(end,   dayEndOf(date))
    if to > from: 累加 minutes
```

- 只取工作日 `[dayStart, dayEnd)` 的交集：跨天工序夜里那段空档不算负荷（它不是「越班」，只是没在干活），
  跨周末的周末也不出量——墙钟 4260 分钟的区间可能只有 150 分钟落进班次；
- `to == from`（工序正好在某天上班那一刻结束）不产出一行，避免出现「0 分钟的日期」；
- **不变量**：切分合计 = 该工序按日历计的**工作分钟**（就是排程时的 `minutes`，250 分钟切完还是 250）。
  注意它**不等于** `Duration.between(start, end)`：工序跨周末时（周五 15:00 → 周一 09:30）墙钟是 4260 分钟，
  实际只干 150 分钟。拿 `Duration` 当断言，跨周末的用例必错。

### 3.3 可用产能

每个工位取它绑定的日历 `day_minutes`（`resolveCalendar` 同款回退：工位 `calendar_id` → 默认日历 → 内置 480）。
同一天不同工位可以有不同的可用分钟（两班 / 四小时班并存是常态），不统一。

### 3.4 利用率与「排满」

```
utilization = loadMinutes / capacityMinutes     // 保留 3 位小数，前端按百分比显示
full        = loadMinutes >= capacityMinutes    // 这天没余量了，再插单只能排到别的日子
```

**为什么没有「超载 > 100%」**：负荷按班次裁过，`load ≤ capacity` 是定义上的恒等，不存在 125% 这种格子。
真要表达「排不进去」，APS 预览的可行性三态（`CAPACITY_LATE` / `SCHEDULE_LATE`）已经在回答，
负荷图只负责「每天还剩多少」。两处都报同一件事反而会给出不一致的数字。

> 实现订正（自审踩到的坑）：第一版曾想用「班次外分钟」(`overflow`) 判越班，
> 结果**跨天工序的夜间空档全部被算成越班**——一道 `11:50 → 次日 12:00` 的工序会亮红灯，
> 而它恰恰是排程的正常产物。越班这个概念在本系统里根本立不住（排程只会把工序放在工作窗口内），
> 所以整个字段连同 `overload` 一起删掉，只留 `full`。

### 3.5 返回范围

区间内**每个工作日 × 每个可用工位**（`status` 不在 `DISABLED/DOWN/MAINTENANCE`，与排程同一判据）都给一行，
包括负荷 0 的天——否则「这天空着」看不出来。停用/维修中的工位不出现：它不参与排程，列出来只会误导。

- 默认区间：`from` 缺省 = 今天，`to` 缺省 = `from + 13 天`；
- 上限 62 天（约两个月），超出抛 `10001`：工位数 × 天数会平方膨胀，10 工位 × 62 天 = 620 行已经够看；
- `stationId` 可选，传了就只算这一台。

## 4. 改动清单

### 4.1 数据

**无迁移**。纯读现有 `wo_schedule_plan(_item)` + `base_station` + `base_calendar`，数据量在中小厂量级（
已应用方案明细几千行）直接内存聚合即可，不建物化表、不加索引。

### 4.2 后端

| 文件 | 改动 |
|------|------|
| `aps/ApsCalendar` | 新增 `splitByDay(LocalDateTime start, LocalDateTime end)` + `record DaySlice(LocalDate date, long minutes)` |
| `dto/ApsLoadCell` | 新建：`date / stationId / stationCode / stationName / calendarCode / capacityMinutes / loadMinutes / utilization / overload` |
| `dto/ApsLoadView` | 新建：`from / to / cells / totalLoadMinutes / totalCapacityMinutes / fullCells`（排满的「工位×天」格数，不是天数） |
| `service/ApsLoadService` + `impl` | 新建：聚合与切分（**不塞进 `ApsScheduleService`**，它已经有 600 行，读写职责分开） |
| `controller/ApsController` | 新增 `GET /api/v1/aps/load`（权限沿用 `exe:aps`） |

关键实现点：

- **一次查询**：先按 `APPLIED` 取全部明细，再按工单状态过滤（批量 `selectBatchIds`，不做 N+1）；
- 切分用**工位自己的日历**（不是全局默认日历）：不同工位班次不同，切错了负荷会算到不存在的时段；
- 聚合用 `Map<(stationId, date), minutes>`，最后按「工位 → 日期」排序输出，前端不用再排。

### 4.3 前端（`views/execution/Schedule.vue` 加页签）

排产页已有三块（工具栏 / 方案 / 历史），再加一块会把页面拉得很长，所以改用 `el-tabs`：

- `方案排程`（现有内容，默认）；
- `产能负荷`（新增）：日期区间两个 `el-date-picker`（默认今天 → +13 天）+ 「刷新」，
  表格列 = 日期 / 工位 / 日历 / 可用 / 已排 / 利用率（`el-progress` 着色：<80% 绿、80-100% 黄、超载红）/ 状态 tag（`空闲` / `正常` / `超载`）；
- 顶部三个汇总数：区间总负荷、区间总可用、排满格数（工位 × 天）；
- 状态 tag 三态：`空闲` / `正常` / `排满`（`full`）。

## 5. 测试计划

`ApsLoadSchedulingTest`（纯算法，不起 Spring）：

| # | 用例 | 断言 |
|---|------|------|
| 1 | `splitStaysInDay` | 单日内 `09:00-11:00` → `[(当天, 120)]` |
| 2 | `splitCrossesDay` | `12-17 11:50 → 12-18 12:00`（四小时班 240 分钟/天）→ `12-17: 10`、`12-18: 240`，合计 250 |
| 3 | `splitSkipsWeekendAndNight` | 周五 15:00 → 周一 09:30 → 周五 60、周一 90（合计 150，而不是墙钟 4260），周六周日不出现 |
| 4 | `splitIgnoresOffShift` | 区间覆盖到下班后（`15:00-18:00`，16:00 下班）→ 只算 60 分钟，不产出夜间行 |
| 5 | `splitEmptyWhenWeekendOnly` | 完全落在周末 → 空列表 |
| 6 | `splitEmptyForDegenerateRange` | 零长度 / 反向 / 空值 → 空，不抛异常 |
| 7 | `splitNoZeroMinuteRow` | 正好在上班时刻结束 → 次日不产 0 分钟行 |

`ApsLoadFlowTest`（Spring + 真实 PG）：

| # | 用例 | 断言 |
|---|------|------|
| 1 | `previewDoesNotCount` | 只预览（`PREVIEW`）→ 负荷全 0 |
| 2 | `appliedCounts` | 应用后 → 周一 120 分钟、利用率 0.25 |
| 3 | `sumsAcrossOrders` | 两张单先后应用 → 同一天负荷 240 |
| 4 | `splitsAcrossDays` | 30 件 = 600 分钟 → 周一 480（`full`）+ 周二 120，合计 600 |
| 5 | `completedOrderReleased` | 工单 `COMPLETED` → 不再计入负荷 |
| 6 | `supersededPlanNotDoubleCounted` | 同单重排两次 → 只算 120，不翻倍 |
| 7 | `rangeTooWideRejected` | 区间 > 62 天 → `10001` |
| 8 | `stationFilter` | 指定 `stationId` 只返回该工位；未知工位 → `10004` |
| 9 | `weekendHasNoCell` | 区间含周末 → 只有工作日有格子 |

## 6. 验收标准

- `mvn test` 全绿（新增 16 例：7 纯算法 + 9 流程）；`npm run build` 通过；
- 真机：001 的跨天工序（`12-17 11:50 → 12-18 12:00`）在负荷图落成 `12-17: 10 分钟`、`12-18: 240 分钟`，
  与该工位 `CAL-4H` 的 240 分钟/天对比，12-18 恰好 100% → `排满`；
- 浏览器：页签切换、区间过滤、利用率色条与状态 tag 正确，零 pageerror 零 4xx。

## 7. 分段

| 分段 | 内容 | 状态 |
|------|------|------|
| APS-3A | 本文：只读产能负荷图（工位 × 日期） | 本次 |
| APS-3B | 工位并行产能：`base_station.capacity`（一台同时做 N 件），负荷按「分钟 / 并行度」折算 | 已完成（`docs/aps-parallel-capacity-design.md`） |
| APS-3C | 按车间的资源池：工序可绑车间，按车间范围挑工位 | 已完成（`docs/aps-workshop-pool-design.md`） |
| APS-3D | 插单增量重排：只重排受影响区间，其余方案的明细不动 | 暂缓（用户已决定不做） |

一次只做一个分段。3B 依赖本组件先有「每天还剩多少」这个判据，否则并行产能只是把数字乘个系数。

## 8. 验收记录（2026-12-18 真机 + 浏览器）

**接口**

`GET /api/v1/aps/load?from=2026-12-17&to=2026-12-23` → `totalLoadMinutes 310 / totalCapacityMinutes 1200 / fullCells 0`，逐日：

| 日期 | 已排 | 可用 | 利用率 | 状态 |
|------|------|------|--------|------|
| 2026-12-18（五） | 40 | 240 | 17% | 正常 |
| 2026-12-19/20 | — | — | — | 周末不出行 |
| 2026-12-21（一） | 200 | 240 | 83% | 正常 |
| 2026-12-22（二） | 70 | 240 | 29% | 正常 |

**跨天切分（最硬的一条）**：`SC20261218014` 里 `WO202612180008` 的 OP20 计划 `12-18 11:20 → 12-21 09:00`，
墙钟 100 分钟但跨了周末。负荷图落成 `12-18: 40` + `12-21: 60`（`11:20-12:00` 与 `08:00-09:00`），
**没有整笔 100 记在一天**，也没有把周末算成干活。明细核对见 `wo_schedule_plan_item`。

**边界**

- 91 天区间 → `10001 查询区间最长 62 天，当前 91 天`；
- 不传区间 → 默认 `2026-12-18 → 2026-12-31`，10 个工作日、合计 310 分钟；
- 未知工位 → `10004 工位不存在：999`；指定 `stationId` 只回该工位。

**浏览器**（`/tmp/pw/browser-aps3.cjs`，30 断言全绿、零 pageerror 零 4xx，截图 `/tmp/aps3-load.png`）

页签「方案排程 / 产能负荷」、默认停在方案排程、切过去自动查且显示「区间已排 5.2 小时 / 可用 1.7 天 / 都还有余量」、
七列齐全（日期/工位/日历/可用/已排/利用率/状态）、`ST-M9A / CAL-4H`、200 与 240、83%、周末无行、
切回方案排程工具栏与方向单选未被页签改造破坏。

**测试**：`ApsLoadSchedulingTest` 7 例（纯算法）+ `ApsLoadFlowTest` 9 例（真实 PG），连同 APS-1/APS-2 六个类共 60 例全绿；容器清理后 `0`。
