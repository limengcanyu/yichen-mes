# 工作日历二期：多班次 + 节假日例外（M36-A）

> 状态：设计（2026-12-23），待自审 → 用户确认 → 后端 → 测试 → 前端 → 真机验收 → 浏览器回归
> 关联：`aps-scheduling-design.md`（APS 时间基准）、`stop-reason-loss-design.md` §9.5（已知限制：无班次日历不算完整 TEEP）
> 分段：本文只做 **M36-A（班次模型 + 日历引擎 + 页面 + APS 接入）**；**M36-B（OEE/TEEP 与损失瀑布接入、设备绑日历）**另起文档，依赖本段产出

## 1. 现状与缺口

| 事实 | 位置 | 后果 |
|------|------|------|
| `base_calendar` 只有「一周哪几天上班 + 每天几点开工 + 每天多少分钟」 | `base_calendar`（`work_days` / `day_start` / `day_minutes`） | 只能表达**单班**；两班制、夜班、午休空档都表达不了 |
| `ApsCalendar` 把一天当成一个连续块 `[dayStart, dayStart+dayMinutes)` | `execution/aps/ApsCalendar.java` | 排程会把工序排进午休和班间空档；跨夜班无处表达 |
| 没有节假日/调休 | 无表 | 春节七天长假里排程照样排、负荷图照样出满负荷，计划员只能靠人脑修正 |
| OEE 的 `calendar` 取墙钟 24h×天数 | `EquipmentLossCalculator` / `EquipmentOeeCalculator` | 注释里已明写「MES 没有班次日历」；可用性分母是「运行+停机」，不是「计划生产时间」，TEEP 无从算起 |
| 工位可绑日历（`base_station.calendar_id`），但解析链只写在两处各一份 | `ApsScheduleServiceImpl` / `RoughCutServiceImpl` | 两处各写一遍「工位 → 默认 → fallback」，第三处要再抄一遍 |

**本段要解决的**：让「一天上几个班、几点到几点、哪天不上」成为可维护的主数据，并让 APS/RCCP 用它。

## 2. 设计决策

### D1 载体：在既有 `base_calendar` 上加子表，不另建「排班系统」

APS 排程、RCCP 粗能力、CTP 交期承诺、负荷图四处时间口径**全部**以 `base_calendar` 为唯一来源（`ApsScheduleServiceImpl` / `RoughCutServiceImpl` / `ApsLoadServiceImpl`）。换载体要改三处调用 + 4 个测试类，而收益只是「表名更漂亮」。**沿用 `base_calendar` 作头表**，新增两张子表。

### D2 班次模型：`base_calendar_shift`（开始时刻 + 时长）

```sql
base_calendar_shift(
  id, tenant_id, calendar_id, seq, code, name,
  start_time CHAR(5),        -- 'HH:mm'
  minutes    INT,            -- 1..1440
  enabled    BOOLEAN DEFAULT TRUE,
  ... BaseEntity 列
)
```

- 用 **开始 + 时长**，不用「开始 + 结束」：跨夜班（22:00 起 480 分）用 `end < start` 表达要在每个消费点判方向，而时长可直接参与 `advance` 累减；`dayMinutes` 也天然等于 `Σ minutes`。
- 允许 `start + minutes > 24:00`（跨夜班），**不允许**单班 `minutes > 1440`。
- 同一天内多个班次**不得重叠**（把跨夜班拆成「当天轴上的两段」后判区间重叠），允许空档（午休、班间停机）。
- `seq` 只决定展示顺序，不参与计算（计算按 `start_time` 排序）。

### D3 `work_days` 保留为「周模式」，`day_start` / `day_minutes` 降级为兼容兜底

- 有班次明细 → 用明细，忽略 `day_start` / `day_minutes`。
- 无班次明细 → 等价于「一个班次 `[day_start, day_start+day_minutes)`」，**与今天的行为逐位一致**。
- `day_start` / `day_minutes` 两列**不删、列表页仍显示**（显示为「兜底单班」），避免用户以为配好的数据丢了。
- 理由：真机 `CAL-4H`（240 分单班）正在被 APS 使用，删列或强转空值都要动既有数据；兜底能让升级零回归。

### D4 例外模型：`base_calendar_exception`（按日期）

```sql
base_calendar_exception(
  id, tenant_id, calendar_id, exception_date DATE,
  type VARCHAR(8),              -- OFF / ON
  override_start_time CHAR(5),  -- 仅 ON 时可选，覆盖首班开始
  work_minutes INT,             -- 仅 ON 时可选，覆盖当日总分钟
  remark VARCHAR(200),
  ... BaseEntity 列
)
UNIQUE (tenant_id, calendar_id, exception_date) WHERE deleted = FALSE
```

- `OFF`：该日**没有任何班次**（哪怕是周内工作日）。
- `ON`：该日**按周模式的班次上班**（哪怕是周六）。
- `ON` + `work_minutes` 非空：该日只有一段 `[首班开始, 首班开始 + work_minutes)`（「周六来半天」）。
- `ON` + `override_start_time`：开始时刻改为该值（缺省取首班开始），与 `work_minutes` 组合即可表达「周六 13:00–17:00」。`work_minutes` 为空时 `override_start_time` 无意义（校验拒绝）。
- 只做**具体日期**，不做「每年重复」：节假日按年维护是 SAP/用友的通行做法，年度差异（调休）本来就无法用规则表达。

### D5 引擎：`ApsCalendar` 升级为多班次，**保留三参构造**

```java
new ApsCalendar(String workDays, String dayStart, int dayMinutes)   // 既有：等价一个班次
new ApsCalendar(String workDays, List<Shift> shifts, Map<LocalDate, Exception> exceptions)
```

- 三参构造内部转成「一个班次」，因此 `ApsSchedulerTest` / `ApsLoadSchedulingTest` / `ApsParallelCapacityTest` / `ApsBackwardSchedulingTest` **零改动**。
- 核心新私有方法 `List<Interval> dayIntervals(LocalDate)`：按例外 → 取班次集 → 输出有序绝对时刻区间。
- `nextWorkingMoment` / `advance` / `rewind` / `splitByDay` 从「一天一个块」改为「一天多个块」，**逻辑同构**（逐个区间消耗），不新增分支——分支越多越容易在「临近下班 10 分钟」算错（`ApsCalendar` 类注释里已写过这条教训）。

### D6 `splitByDay` 的归属：跨夜班的后半段归**班次起始日**

`22:00 起 480 分` 的 `02:00–06:00` 部分算「起始日的产能」，不算次日。理由：与 SAP 工作日期一致，且 `Σ slices == advance 吃掉的分钟` 这条恒等式得以保持（负荷图与排程对得上）。

### D7 `dayMinutes()` 语义固定，另加 `minutesOn(LocalDate)`

- `dayMinutes()` = **模式日**的班次合计（不含例外），语义与今天一致（RCCP 名义产能一直用它）。
- 新增 `minutesOn(LocalDate date)` = 该日实际班次分钟（含例外），`RoughCutServiceImpl.poolCapacity` 改用它——今天写的是 `isWorkingDay(date) ? dayMinutes() : 0`，在「周六加班」例外下会把产能算成 0。

### D8 解析链收敛成一处：`CalendarService.resolveForStation(Long stationId)`

工位 `calendar_id` → 默认日历 → `ApsCalendar.fallback()`，返回 `Resolved(source, calendar)`，`source ∈ STATION / DEFAULT / FALLBACK`。三处调用点（排程、RCCP、负荷图）都改调它，并让 `source` 随响应透出（前端提示「本次排程使用：CAL-2SHIFT（工位绑定）」）。**M36-B 的 OEE 复用同一条链**（设备 → 工位 → 默认）。

### D9 接口：子资源 + 全量替换

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/base/calendars/{id}/shifts` | 班次列表 |
| PUT | `/api/v1/base/calendars/{id}/shifts` | **全量替换**（界面上就是整表编辑；差量太碎反而容易漏删） |
| GET | `/api/v1/base/calendars/{id}/exceptions?from&to` | 例外列表（默认当年） |
| POST | `/api/v1/base/calendars/{id}/exceptions` | 按日期 upsert |
| DELETE | `/api/v1/base/calendars/{id}/exceptions/{date}` | 删除该日例外 |
| GET | `/api/v1/base/calendars/{id}/preview?days=14` | 14 天预览（算出来的真实区间） |

权限沿用 `base:calendar`（坑 62 思路：能力扩展不新开权限码，否则要改路由 + 手写侧栏菜单 + 补角色授权三处）。

### D10 预览接口是「用户能自己核对」的唯一手段

多班次算错时，接口不会报错，只会把工序排到奇怪的时间。`preview` 返回每天 `[{date, working, minutes, exceptionType, intervals:[{shiftCode, start, end}]}]`，前端画成 14 天横条——**这是本段必须做的验收面**，不是「可选美化」。

### D11 迁移只建表，不灌数据

V46 只建 `base_calendar_shift` / `base_calendar_exception` 两张表 + 索引，**不给既有日历插入班次**。所有既有日历继续走兜底单班 → 升级后 APS/RCCP 结果逐位不变。用户配了班次才切到新口径。

### D12 边界

- 单日历班次数上限 8（正常 1–3 班，8 是防御）。
- `advance` / `rewind` 的 3660 天 guard 保留。
- 例外一次最多查 366 天（`from/to` 跨度校验）。

## 3. 迁移 V46

```sql
CREATE TABLE base_calendar_shift (
  id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
  version INT DEFAULT 0,
  status VARCHAR(16) DEFAULT 'ENABLED',
  calendar_id BIGINT NOT NULL, seq INT NOT NULL DEFAULT 1,
  code VARCHAR(32) NOT NULL, name VARCHAR(64),
  start_time CHAR(5) NOT NULL, minutes INT NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
  CONSTRAINT ck_cal_shift_minutes CHECK (minutes BETWEEN 1 AND 1440)
);
CREATE INDEX idx_cal_shift_calendar ON base_calendar_shift(calendar_id);

CREATE TABLE base_calendar_exception (
  id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
  version INT DEFAULT 0,
  status VARCHAR(16) DEFAULT 'ENABLED',
  calendar_id BIGINT NOT NULL, exception_date DATE NOT NULL,
  type VARCHAR(8) NOT NULL, override_start_time CHAR(5), work_minutes INT,
  created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(200),
  CONSTRAINT ck_cal_exc_type CHECK (type IN ('OFF','ON')),
  CONSTRAINT ck_cal_exc_minutes CHECK (work_minutes IS NULL OR work_minutes BETWEEN 1 AND 1440)
);
CREATE UNIQUE INDEX uk_cal_exc_date ON base_calendar_exception(tenant_id, calendar_id, exception_date)
  WHERE deleted = FALSE;
CREATE INDEX idx_cal_exc_calendar ON base_calendar_exception(calendar_id, exception_date);
```

无权限种子、无种子数据（D11）。

## 4. 后端实现清单

| 文件 | 动作 |
|------|------|
| `base/entity/CalendarShift.java`、`CalendarException.java` | 新增 |
| `base/mapper/CalendarShiftMapper.java`、`CalendarExceptionMapper.java` | 新增 |
| `base/dto/ShiftRequest.java`、`ShiftView.java`、`ExceptionRequest.java`、`ExceptionView.java`、`CalendarPreview.java` | 新增 |
| `base/service/CalendarService.java` + `impl` | 加班次/例外/预览/resolve/级联删 |
| `base/controller/CalendarController.java` | 加 6 个端点 |
| `execution/aps/ApsCalendar.java` | 升级多班次，保留三参构造；加 `minutesOn`、`dayIntervals` |
| `execution/service/impl/ApsScheduleServiceImpl.java`、`RoughCutServiceImpl.java`、`ApsLoadServiceImpl.java` | 改调 `resolveForStation`；`poolCapacity` 改 `minutesOn` |
| `common/ErrorCode` | 不新增（复用 10001 / 10004） |

`resolveForStation` 放在 `base` 的 `CalendarService`，返回 `record Resolved(String source, Long calendarId, ApsCalendar calendar)`。注意 `ApsCalendar` 在 `execution` 模块、`CalendarService` 在 `base` 模块——**base 不能依赖 execution**（依赖方向 admin → 业务模块 → framework → common）。所以 `Resolved` 里的 `ApsCalendar` 不允许出现：改为 `base` 侧返回 `CalendarSpec`（纯数据：workDays + shifts + exceptions），`execution` 侧用一个 `CalendarFactory` 把 `CalendarSpec` 转 `ApsCalendar`。这是本设计唯一的模块边界问题，落地时按此拆分。

## 5. 前端

| 文件 | 动作 |
|------|------|
| `views/base/Calendar.vue` | 「每日工时」列改为「班次」列（摘要）；行操作加「班次与例外」抽屉；抽屉内 14 天预览条 + 班次表 + 例外表 |
| `api/base.ts` | 加 shifts / exceptions / preview 六个封装 |

抽屉规格（`CalendarDetail.vue`，宽 860px，三个页签）：

- **班次**：可编辑表 6 列（编码/名称/开始/时长/结束/启用）+ 添加/保存。结束时刻由前端按 `start + minutes` 现算，跨夜显示「次日 03:00」——与后端 `ShiftView.endText` 同口径，用户填的时候就看得见跨夜。
- **例外**：一行表单（日期/类型/开始时刻/可用工时/备注）保存即 upsert，下面列表带删。`OFF` 时开始时刻与工时两个控件**不渲染**（不是禁用）——否则用户会以为禁用的值还生效。
- **14 天预览**：直接渲染 `preview` 返回的 `intervals`，跨夜段标「跨夜」，不上班日整行浅底。

原设计是「左侧班次表 + 右侧例外表 + 顶部 14 格预览条」三栏并排。落地时改成页签：860px 扣掉抽屉 padding 只剩约 780px，三栏每栏 250px 左右，班次表 5 列 + 例外表 4 列在 250px 里必然折行（坑 38/43/59 已反复验证「定宽列按最长值算」），预览条 14 格每格 55px 放不下「08:00–16:00」。页签版每段都能拿到全宽，且三段本来就是「配 → 加例外 → 核对」的顺序动作。

## 6. 测试清单（21 例）

### `WorkCalendarTest`（纯计算，13 例，不启 Spring）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `singleShiftCompat` | 三参构造与「一个班次」的 `advance`/`rewind`/`splitByDay` 结果逐位相同 |
| 2 | `twoShiftsSkipLunch` | 08-12 + 13-17，11:00 起 150 分 → 14:30 |
| 3 | `nightShiftCrossesMidnight` | 22:00+480，23:00 起 120 分 → 次日 01:00 |
| 4 | `gapBetweenShiftsNotCapacity` | 12:00–13:00 空档不产出（`advance` 跳过） |
| 5 | `offExceptionStopsDay` | 工作日例外 OFF → 该日 0 分钟，advance 落到下一工作日 |
| 6 | `onExceptionOnWeekend` | 周六例外 ON → 按周班次产出 |
| 7 | `onExceptionWithMinutes` | 周六 ON + 240 → 只有 08:00–12:00 |
| 8 | `onExceptionWithStartOverride` | 周六 ON + `13:00` + 240 → 只有 13:00–17:00 |
| 9 | `rewindAcrossShifts` | 17:00 回退 150 分 → 12:00（跨午休） |
| 10 | `slicesAttributeToStartDay` | 夜班后半段归起始日 |
| 11 | `sumSlicesEqualsAdvance` | 三段工序 Σslices == advance 差额 |
| 12 | `minutesOnHonorsException` | `dayMinutes` 不含例外，`minutesOn` 含 |
| 13 | `rejectOverlap` | 构造期两条重叠班次 → 直接抛（配置错要在最早的地方炸，而不是排程时才表现成「时间怪」） |

### `CalendarShiftTest`（集成，8 例）

| # | 用例 | 断言 |
|---|------|------|
| 13 | `saveShiftsReplacesAll` | PUT 三条 → 库里三条，`seq` 归一 |
| 14 | `rejectOverlappingShifts` | 两条重叠 → 10001 |
| 15 | `rejectTooLongShift` | `minutes=1500` → 10001；`23:00+240` 跨夜**允许** |
| 16 | `exceptionUpsertAndDelete` | 同日期二次 POST 覆盖而非新增；DELETE 后消失 |
| 17 | `previewReturnsIntervals` | 14 天，OFF 日 `working=false` 且 `intervals` 空 |
| 18 | `deleteCalendarCascades` | 删日历 → 班次/例外一并逻辑删 |
| 19 | `apsSchedulingUsesTwoShifts` | 2 班日历绑工位，600 分钟工序 → 周一 08-12 + 13-17 + 周二 08-10，`plan_end = 周二 10:00` |
| 20 | `resolveChainReportsSource` | 工位未绑 → `DEFAULT`（默认日历）；默认日历停用 → `FALLBACK`（spec 为 null） |

## 7. 自审

**Q1 为什么不直接把 `day_minutes` 改成多个班次字段？** 一天几班是可变长列表，关系型里只能是子表；塞 JSON 列会让 SQL 侧无法校验重叠、也让 `dayMinutes` 聚合要写 Java。

**Q2 三参构造保留，会不会让「有班次」和「无班次」两条路径长期并存？** 会，但这是**唯一**能让 M36-A 零回归的办法，且两条路径在引擎内部收敛到同一个 `dayIntervals`（三参构造产出一个班次）。不是两套算法，是同一个算法的退化输入。

**Q3 跨夜班的日期归属，是否会让负荷图和排程对不上？** 不会：两者都用 `splitByDay`，归属规则一致；恒等式 `Σslices == advance 分钟` 在测试 10 里锁死。

**Q4 例外的 `ON + work_minutes` 为什么要限制成「从首班开始」？** 「周六 13:00 来 4 小时」这种需求真实存在。若按「首班开始」强行覆盖，就会算错。设计上给 `work_minutes` 之外再给一个 `start_time` 覆盖？——**加**：`ON` 时允许可选 `override_start_time`，缺省取首班开始。这样「周六 13:00-17:00」也能表达，代价是一列。已补进 D4。

**Q5 `preview` 会不会被大量调用拖慢？** 单次最多 366 天 × 8 班，纯内存计算，走两次 select（班次/例外），无 N+1。

**Q6 RCCP 的 `poolCapacity` 改成 `minutesOn`，会不会改变既有测试期望？** 既有测试没有例外数据，`minutesOn` 在无例外时 == `isWorkingDay ? dayMinutes : 0`，逐位不变。

**Q7 模块依赖方向真的不破？** 见 §4 末段：`base` 只产出 `CalendarSpec`（纯 DTO），`ApsCalendar` 留在 `execution`，用 `CalendarFactory` 转换。**落地时如果图省事让 base 返 `ApsCalendar`，编译会直接失败**（base 不依赖 execution），这条写在这里是提醒不要试图加依赖。

**Q8 用户不配班次时，日历页显示什么？** 「班次」列显示「兜底单班 08:00 · 480 分」，抽屉里班次表为空并给一行提示「未配置班次，按兜底单班计算」。

**Q9 需要给 `base_station` / `base_equipment` 加「按产线日历」这层吗？** 不加。工位已有 `calendar_id`，产线级继承属于「排班软件」范畴，配置越少越不容易错（§8）。

**Q10 删班次的并发？** 全量替换在一个事务里「先逻辑删后插」，并用 `calendar.version` 做乐观锁（`updateById` 检查行数，坑 52）。

**Q11 `doc_no` 要不要填？** 两张子表都由父表驱动、不单独出现在台账里，`doc_no` 留空（建列只为对齐 `BaseEntity`，坑 15：**列必须存在**，否则默认查询 500）。

**Q12 时区/夏令时？** 全系统用 `LocalDateTime`，中国无夏令时，不考虑。

## 8. 明确不做

- 按人排班（员工 ↔ 班次 ↔ 出勤），那是考勤系统
- 「每年重复」的节假日规则、调休自动推算（按年维护具体日期）
- 班次级成本倍率（夜班津贴）
- 产线/车间级日历继承（工位单独绑）
- 排班表可视化拖拽编辑（只做 14 天预览条）
- 「换班次集」型例外（今天改用另一套班次）：只支持 OFF / ON / 半日
- M36-A 不动 OEE 与损失瀑布口径（留给 M36-B）

## 9. 交付记录

### 9.1 落地清单

| 类别 | 文件 |
|------|------|
| 迁移 | `V46__work_calendar.sql`（`base_calendar_shift`、`base_calendar_exception`，含 `status` 列——`BaseEntity` 有 status，缺列会 Unknown column） |
| 实体/Mapper | `CalendarShift`、`CalendarException` + 两个 Mapper |
| DTO | `CalendarSpec`、`ShiftRequest`、`ShiftView`、`ExceptionRequest`、`ExceptionView`、`CalendarPreview` |
| SPI / 适配 | `base.service.CalendarSlotPort`（base 定义）+ `execution.aps.CalendarSlotAdapter`（execution 实现）+ `execution.aps.CalendarFactory` |
| 服务 | `CalendarService`（+`shifts/saveShifts/exceptions/saveException/removeException/preview/spec/resolveForStation` + `Resolved` record）、`CalendarServiceImpl`（重写）、`StationService.updateStation`（解绑修复） |
| 引擎 | `ApsCalendar` 重写（`ShiftDef`/`Exc`/`Interval` + `intervalsOf`/`windowIntervals`/`minutesOn`，构造期 `validateNoOverlap`），保留三参构造 |
| 调用点 | `ApsScheduleServiceImpl`、`RoughCutServiceImpl`（`poolCapacity` 改 `minutesOn`）、`ApsLoadServiceImpl` 三处统一 `resolveForStation` + `CalendarFactory.of` |
| 接口 | `CalendarController` +6 端点（GET/PUT `/{id}/shifts`、GET/POST `/{id}/exceptions`、DELETE `/{id}/exceptions/{date}`、GET `/{id}/preview`） |
| 前端 | `views/base/CalendarDetail.vue`（抽屉三页签）、`Calendar.vue`（行操作 + 抽屉）、`api/base.ts`（`calendarApi` 扩 6 个方法） |
| 测试 | `WorkCalendarTest`（13 纯计算）、`CalendarShiftTest`（9 集成） |

### 9.2 测试实跑

- `WorkCalendarTest` 13 例 + `CalendarShiftTest` 9 例 = **22 例全绿**（`mvn -pl yichen-mes-admin test -Dtest=WorkCalendarTest,CalendarShiftTest`）。
- 首版有 3 处期望值算错并已修正（`advance(SAT 09:00, 60)` 应为 14:00、`advance(SAT 12:00, 1)` 应为下周一 08:01、`rewind(MON 09:00, 120)` 应为周五 16:00）——都是「班次与例外组合后的真实区间」不直观导致的，说明纯计算测试的价值就在这里。
- 新增第 9 例 `unbindStationCalendar` 是因为真机验收发现「工位解绑日历不生效」（见 §9.5）。

### 9.3 真机验收（18081 + yichen-mes-postgres）

接口层 17 项核对全过：

- 建 `CAL-2S` → 存 3 班（AM 08:00/240、PM 13:00/240、夜班 23:00/240）→ `endTime` 分别为 `12:00`、`17:00`、**`次日 03:00`**；`startTime` 读回来是 `08:00`（`char(5)` 没有尾部空格）。
- 重叠（08:00+300 与 12:00+240）→ `10001 班次时间重叠：A 与 B`。
- 例外：12-28 `OFF`、12-26 `ON 13:00/240`；同日改 `OFF` 后 `overrideStartTime`/`workMinutes` 都变 null（覆盖字段被清）；再改回 `ON`。
- `preview` 14 天：周一 3 段共 720 分（含 23:00–次日 03:00 的跨夜段）、周六 240 分只有 13:00–17:00、周日不排、12-28 因 OFF 不排。

排程核对（`ST-M9A` 临时绑 `CAL-2S`，`RT-E2E` 100 件）：

| 工序 | 计划开始 | 计划结束 | 说明 |
|------|----------|----------|------|
| OP10 | 2026-12-29 08:00 | 12-29 13:10 | 锚点 12-28 是 OFF → 顺延到周二；500 分钟工作 ÷ 并行度 2 = 250 占用，跨过 12:00–13:00 午休 |
| OP20 | 12-29 13:10 | 14:50 | 200 ÷ 2 = 100 分钟，同日连排 |

**验收后已还原**：工单取消（`CANCELED`）、工位 `calendar_id` 清空、`CAL-2S` 逻辑删除。

### 9.4 浏览器回归

`yichen-drama/e2e/mes36-calendar.mjs`（Edge headless，token 注入）**21 项全绿**：日历页直达 + 侧栏入口 → 新建临时日历 → 打开抽屉（标题带日历名、兜底提示文案）→ 三行班次（结束时刻 12:00/17:00/次日 03:00 现算）→ 保存成功 → 重叠被拒（提示含「重叠」）→ 删除多余行 → 例外页签（OFF 时不渲染开始/工时控件、ON 后出现）→ 保存 13:00/240 → 例外表 6 列 → 预览 14 行（周六 240 分标「加班」、周日「不上班」、区间带班次名与跨夜标记）→ 删除临时日历 → 0 pageerror / 0 非预期接口失败。

### 9.5 已知限制与本次踩坑

- **工位解绑日历曾不生效**：`StationController.update` 走 `updateById`，`calendarId=null` 被跳过（坑 16 的外键版）。真机验收「还原工位」时才发现：接口返回 success、再查还是旧日历。已在 `StationService.updateStation` 显式清列，并补集成用例锁死。**同实体里 `capacity` 是「null = 不修改」，两种语义必须分开写注释**。
- 班次表的「开始时刻」最终用 `el-input` 而不是 `el-time-picker`：窄表格里 time-picker 的面板比列宽、必然盖住相邻列，脚本也填不进去（详见 AGENTS 新增坑）。
- 不以 M36-A 为口径调整 OEE 与损失瀑布（`planned = run + down` 仍是设备口径），M36-B 再处理。
- 只支持「按日期」的例外，不支持「每年重复」的节假日规则与调休自动推算。
