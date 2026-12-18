# 规则排程（APS 一期，M23-APS1）

> 对标 SAP PP「Production Order 计划日期 + Work Center 能力负荷」与 Odoo MRP「Work Center + Planning」：**工序级、有限产能、规则引擎**，不做数学规划求解器（`开源MES系统规划.md` §2.3 已明确排除）。
> 只解决中小企业最常见的一个问题：**一堆工单在几个工位上排队，谁先做、什么时候做、会不会延期**。

## 1. 问题

现在的「排程」只是状态流转：`POST /execution/orders/{id}/schedule` 把工单从 `CREATED` 改到 `SCHEDULED`，**没有任何日期计算**。

- 工单上的 `plan_start_time / plan_end_time` 全靠人填，填完系统不校验，十个工单可以同时压在同一个工位上；
- 工序任务（`wo_operation_task`）**下达时才生成**，之前没有任何地方能承载「这道工序计划几点到几点」；
- 交期到了才知道延期，没人能回答「我这周该先做哪张单」。

排程要回答三件事：谁先做（顺序）、在哪做（工位）、什么时候做完（时间）。三件都不涉及求解器，纯规则就够。

## 2. 目标与非目标

**目标**

1. 给定一批未开工工单，按「交期优先 + 优先级」排出每道工序的**工位 + 计划开始/结束时间**；
2. 同一工位**串行占用**（不重叠），跨天按日历推进（跳过非工作日与非工作时段）；
3. 产出「预计完工 vs 工单交期」的偏差，让人一眼看到哪张单要延期；
4. 预览可反复重排，**确认后才落库**；落库后回写工单计划日期，下达生成任务时带过去。

**非目标**

- 求解器 / 遗传算法 / 多目标优化（不做，规则够用）；
- 人员排班（派工到人）：排程只到工位，`stationId` 之外不发派工单；
- 物料齐套驱动的排程（缺料就排不上是业务判断，交给现有的齐套检查，排程不读库存）；
- 插单增量重排（一期只做「整批重排」，重排范围由用户勾选的工单决定）；
- 工位并行产能（`capacity > 1`）：一个工位同一时刻只做一道工序；
- 工序重叠/并行（前道没做完后道就开）：工艺顺序严格串行；
- 多工厂/多车间协同（工位已挂产线、产线挂车间，一期不按车间切分资源池）。

## 3. 口径

### 3.1 排程对象与「任务还不存在」的现实

`wo_operation_task` 在下达（`release`）时才创建。排程发生在 `CREATED / SCHEDULED` 阶段，此时**没有任务行**。

因此排程结果**不写任务表**，而是落一张独立的方案：

| 表 | 作用 |
|----|------|
| `wo_schedule_plan` | 方案头：单号 `SC`+日期+3 位流水、基准时间、状态（`PREVIEW` / `APPLIED`）、工单数、明细数 |
| `wo_schedule_plan_item` | 方案明细：工单、工序 `seq`、工序 id、工位 id、计划开始 / 结束 |

- **不建方案 → 直接改库**：预览必然要能反复试，先算先看、确认再落库，是排产的基本操作方式；
- **预览落库而不是前端回传**：确认时只传 `planId`，避免「第二次计算和第一次不一样」（数据在两次点击间变了）；
- **下达时把方案带进任务**：`release()` 生成任务后，按 `(workOrderId, seq)` 找最近一张 `APPLIED` 方案的明细，回填 `plan_start_time / plan_end_time / station_id`（`stationId` 只在任务上为空时填，不覆盖人工派工）。**排程不能反过来卡住下达**：找不到方案就照旧下达，只是任务没有计划时间。

### 3.2 产能模型：工位 + 工作日历

一个工位的可用时间 = 工作日历上的工作时段。

| 对象 | 字段 | 说明 |
|------|------|------|
| `base_calendar`（新） | `code` / `name` / `work_days` / `day_start` / `day_minutes` / `is_default` | `work_days` 为 7 位字符串 `'1111100'`（周一→周日，`1` 上班）；`day_start` 形如 `'08:00'`；`day_minutes` 为该日可用分钟数（如 480 = 8 小时） |
| `base_station`（加列） | `calendar_id` | 空 = 用默认日历 |
| `base_operation`（加列） | `default_station_id` | 该工序的首选工位；空 = 按 `station_type` 匹配 |

**为什么不做「班次表 + 例外日」**：中小厂的真实约束就是「周几上班、每天几小时」，例外日（节假日）用日历的 `work_days` 临时改一天即可覆盖；做 SAP 那套 `Factory Calendar` + `Shift Sequence` 会让配置成本超过收益。

**为什么产能挂在工位而不是产线**：`production_line.capacity_per_hour` 是「整线每小时多少件」，只在 OEE 里当基准；排程要的是「这道工序在哪个工位做、做多久」，工位是派工与报工的真实粒度（`wo_operation_task.station_id`）。

### 3.3 时长与资源

- 工序时长（分钟）= `planQty × operation.stdMinutes`，向上取整；`stdMinutes` 为空时取 `yichen.mes.aps.default-operation-minutes`（默认 60 分钟/件），不报错——工单不能因为主数据没填就排不出来；
- 工单内部**严格按 `seq` 串行**：后道最早开始 = 前道结束；
- 候选工位：`operation.default_station_id`（且工位未停用）优先；否则同 `station_type` 的未停用工位；多个候选取「能最早开工」的那个（同早则按 `id` 升序，保证结果可复现）；
- 停用工位：`station.status = 'DISABLED'` 或 `'DOWN'` / `'MAINTENANCE'` 不参与排程（`IDLE` / `BUSY` 是运行时状态，不影响计划）；
- 无候选工位：该工序排不出时间，方案记为 `UNSCHEDULED` 并点名工序（**不能静默跳过**，否则用户以为排上了）。

### 3.4 顺序与基准

- 工单排序（EDD）：`plan_end_time` 升序（空值排最后）→ `priority` 降序（空按 0）→ `id` 升序；
- 基准时间 `anchorTime`（默认当前时间，可传）：所有工序不早于它，也不早于工单的 `plan_start_time`（人工填的更晚就以人工为准）；
- 参与排程的工单：显式传入的工单列表中，状态为 `CREATED / SCHEDULED` 的才排；**应用时要再校验一次状态**（预览到点击之间可能被人下达了），已是 `RELEASED / IN_PROGRESS / ON_HOLD` 的跳过并写 `SKIPPED`，方案照样应用其余部分；`RELEASED / IN_PROGRESS / ON_HOLD` 的在结果里标 `SKIPPED` 并给原因（已下达的工单要让车间自己调整，不能一键改掉在制计划）；
- 已占用时间：同一工位在 `APPLIED` 方案里的工序区间，视为已占用（避免重排把别人的计划挤掉）。两条必须写死：
  1. **排除本次参与排程的工单自己**——否则重排同一批工单时，它们会互相「挤」在旧计划后面，越排越晚；
  2. **应用新方案时把旧方案置 `SUPERSEDED`**——方案状态是 `PREVIEW / APPLIED / SUPERSEDED`。只置新不置旧，同一工单在库里会同时存在多份 `APPLIED`，占用区间被重复计算（真的会越排越往后），且「这条工单的计划日期到底以谁为准」没有答案。

### 3.5 时间推进（日历算术）

排程的核心只有一个函数：**从 `t` 起占用 `minutes` 分钟，返回结束时间**。

```
advance(t, minutes, cal):
  t = nextWorkingMoment(t, cal)          // 落到工作日的 [day_start, day_start+day_minutes) 内
  loop:
    remainToday = dayEnd(t) - t
    if minutes <= remainToday: return t + minutes
    minutes -= remainToday
    t = nextWorkingMoment(dayEnd(t), cal) // 跳到下一个工作日的 day_start
```

- `nextWorkingMoment` 处理：非工作日 → 跳到下一个工作日 `day_start`；已过当日下班时间 → 跳下一个工作日；
- 跨周末、跨日都由此自然得出，**没有单独的分支**；
- 「找空隙」在外层：对候选工位，从 `earliestStart` 起，把工序依次尝试放进该工位已占用区间之间的空隙，放得下就用这个位置（`fits(gapStart, gapEnd, duration, cal)` 用同一个 `advance` 判断）。

### 3.6 延期口径（交期与计划完工分离）

- 交期只认 `wo_order.due_time`（对标 SAP 的「要求完工日期」）；**`plan_end_time` 是「计划完工」，会被本模块应用方案时回写，不能当交期用**——否则第二次排程会拿自己上次的结果排序，「是否延期」永远按期（自我参照，M23-APS1 真机踩到后修正）；
- 老工单只填过「计划完工」的：建单时 `WorkOrderService.create` 把它固化进 `due_time`，历史数据由 `V33__wo_due_time_backfill.sql` 一次性回填；
- 没有交期的工单：EDD 里排最后，方案不给延期结论（`delayMinutes = null`，界面显示「—」），不猜「按计划完工算」；
- 方案明细 `wo_schedule_plan_item.due_time` 存**交期快照**，方案详情回读时用它而不是回查工单——应用后工单 `plan_end_time` 已被改写，回查会把计划完工当交期；
- **只报不改**：排程不会修改工单交期（交期是承诺，系统不能自己往后挪），也不自动挂起订单。

## 4. 改动清单

### 4.1 数据（V32）

```sql
-- 工作日历
CREATE TABLE base_calendar (
  id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
  doc_no VARCHAR(32), code VARCHAR(32) NOT NULL, name VARCHAR(64) NOT NULL,
  work_days CHAR(7) NOT NULL DEFAULT '1111100',
  day_start VARCHAR(5) NOT NULL DEFAULT '08:00',
  day_minutes INT NOT NULL DEFAULT 480,
  is_default BOOLEAN NOT NULL DEFAULT FALSE,
  status VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
  version INT NOT NULL DEFAULT 0,
  created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted BOOLEAN NOT NULL DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_base_calendar_code ON base_calendar (tenant_id, code) WHERE deleted = FALSE;

ALTER TABLE base_station ADD COLUMN calendar_id BIGINT;
ALTER TABLE base_operation ADD COLUMN default_station_id BIGINT;

-- 排程方案
CREATE TABLE wo_schedule_plan (
  id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
  doc_no VARCHAR(32) NOT NULL,
  anchor_time TIMESTAMP NOT NULL,
  plan_status VARCHAR(16) NOT NULL DEFAULT 'PREVIEW',   -- PREVIEW / APPLIED / SUPERSEDED
  status VARCHAR(16),                                   -- BaseEntity 映射列，留空
  order_count INT NOT NULL DEFAULT 0, item_count INT NOT NULL DEFAULT 0,
  version INT NOT NULL DEFAULT 0,
  created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted BOOLEAN NOT NULL DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX uk_wo_schedule_plan_doc_no ON wo_schedule_plan (tenant_id, doc_no) WHERE deleted = FALSE;

CREATE TABLE wo_schedule_plan_item (
  id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
  doc_no VARCHAR(32),
  plan_id BIGINT NOT NULL, work_order_id BIGINT NOT NULL,
  seq INT NOT NULL, operation_id BIGINT NOT NULL,
  station_id BIGINT,
  plan_start_time TIMESTAMP, plan_end_time TIMESTAMP,
  item_status VARCHAR(16) NOT NULL DEFAULT 'SCHEDULED', -- SCHEDULED / UNSCHEDULED / SKIPPED
  status VARCHAR(16),                                   -- BaseEntity 映射列，留空
  message VARCHAR(200),
  version INT NOT NULL DEFAULT 0,
  created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted BOOLEAN NOT NULL DEFAULT FALSE, remark VARCHAR(500)
);
CREATE INDEX idx_wo_schedule_item_plan ON wo_schedule_plan_item (plan_id, work_order_id, seq);

ALTER TABLE wo_operation_task ADD COLUMN plan_start_time TIMESTAMP;
ALTER TABLE wo_operation_task ADD COLUMN plan_end_time TIMESTAMP;
```

- **`BaseEntity.status` 的列必须照建，业务状态另起名**：实体继承 `BaseEntity` 后 MyBatis-Plus 的默认查询会 SELECT 全映射列，缺 `status` 直接 `column "status" does not exist`（`inv_status_transfer_item` 与 `sys_org` 都踩过）。所以两张方案表都建 `status VARCHAR(16)`（留空不用），业务状态用 `plan_status` / `item_status`；其余列 `doc_no / version / created_* / updated_* / deleted / remark` 一并补齐；
- 不建 `capacity` 字段：一期一个工位同时只做一道工序，建了就是死字段；将来做并行再加。
- 默认日历不插种子数据：`CalendarService` 读不到默认日历时用内置兜底（周一~周五、`08:00`、480 分钟），免得部署依赖迁移插入。

### 4.2 后端

| 位置 | 内容 |
|------|------|
| `base/entity/Calendar.java`、`base/service/CalendarService` | 日历 CRUD + `resolve(stationId)` 取「工位日历 → 默认日历 → 内置兜底」；`work_days` 只允许 7 位 `0/1`、`day_start` 只允许 `HH:mm`（VARCHAR 存，读时解析成 `LocalTime`，避免 TIME 类型在各驱动的时区差异）；`is_default` 互斥——保存时把其它默认置 `false` |
| `base/entity/Station`、`Operation` | 加 `calendarId`、`defaultStationId` |
| `execution/aps/ApsCalendar` | 值对象（`workDays` / `dayStart` / `dayMinutes`）+ `advance` / `nextWorkingMoment` / `fits`（**纯函数、无依赖**，单测直接打这里） |
| `execution/aps/ApsScheduler` | 纯计算：输入工单列表 + 工序 + 已占用区间 + 日历，输出 `List<ScheduledItem>`；不碰数据库 |
| `execution/aps/ApsScheduleService` | 取数（工单/工序/工位/日历/已占用）→ 调 `ApsScheduler` → 落 `PREVIEW` 方案；`apply(planId)` 改 `APPLIED` + 回写 `work_order.plan_*` |
| `execution/controller/ApsController` | `POST /api/v1/aps/plans`（预览）、`POST /api/v1/aps/plans/{id}/apply`、`GET /api/v1/aps/plans`、`GET /api/v1/aps/plans/{id}` |
| `execution/service/impl/WorkOrderServiceImpl#release` | 生成任务后按 `(workOrderId, seq)` 回填计划时间与工位（找不到就跳过） |
| 权限 | `aps:schedule`（排程与查询），种子 id 追加前先查真库 `max(id)` |

**接口形状**

```jsonc
// POST /api/v1/aps/plans
{ "workOrderIds": [1,2,3], "anchorTime": "2026-12-18T09:00:00", "remark": "本周排产" }

// 响应（预览已落库，返回方案头 + 明细）
{ "planId": "...", "docNo": "SC20261218-001", "planStatus": "PREVIEW",
  "items": [ { "workOrderDocNo": "WO202612180001", "seq": 10, "operationName": "下料",
               "stationCode": "ST-01", "planStartTime": "...", "planEndTime": "...",
               "itemStatus": "SCHEDULED" } ],
  "orders": [ { "workOrderId": "...", "orderDocNo": "...", "dueTime": "...",
                "plannedEndTime": "...", "delayMinutes": 240, "itemStatus": "SCHEDULED" } ] }
```

### 4.3 前端

- 新页 `/execution/aps`「排产」：左侧工单多选（默认勾选 `CREATED/SCHEDULED` 且交期最近的 20 张）+ 基准时间；「预览」后在右侧出两张表——**工单视图**（交期 / 预计完工 / 偏差，红色标延期）与**工序视图**（工单 / 工序 / 工位 / 开始 / 结束）；底部「应用」（二次确认，说明会覆盖工单计划日期）；
- 工单列表加「计划开工 / 计划完工」两列（已有字段，只是没展示），详情里工序任务表加计划时间列；
- 工位维护页加「日历」下拉（可空 = 默认日历），工序维护页加「首选工位」下拉；
- 方案列表 `/execution/aps-plans` 不做独立页：方案是排产的中间产物，放在排产页的「最近方案」下拉里即可（避免 24 个页面再 +1）。

## 5. 测试计划

| # | 用例 | 断言 |
|---|------|------|
| 1 | `calendarSkipWeekend` | 周五 17:00 起排 3 小时（日历 08:00–17:00/540 分钟）→ 周一 10:00 结束，跨周末不占时间 |
| 2 | `calendarSplitAcrossDays` | 排 12 小时（1440 分钟）→ 落在两个工作日，第一天到下班时间，第二天从 `day_start` 起 |
| 3 | `respectsPredecessor` | 同工单两道工序（各 60 分钟）→ 后道开始 = 前道结束（同工位或不同工位都不重叠） |
| 4 | `stationSerialized` | 两张工单都要用同一工位、各 120 分钟 → 第二张在该工位前一张结束后才开始 |
| 5 | `eddOrder` | 交期早的工单先排（即使 `id` 更大）；交期相同按 `priority` 降序 |
| 6 | `pickEarliestStation` | 两个同类型工位，一个已被占用到下午 → 选空闲那个 |
| 7 | `skipsReleasedOrder` | 已下达工单在结果里为 `SKIPPED`，且方案不改它的计划日期 |
| 8 | `unscheduledWithoutStation` | 工序类型无可用工位 → `UNSCHEDULED` + 消息点名工序，方案仍可应用（其他工序正常） |
| 9 | `applyWritesBack` | 应用后 `work_order.plan_start_time/plan_end_time` = 首/末工序时间，方案 `plan_status=APPLIED`，重复应用同一方案报 30002 |
| 9b | `replanSupersedes` | 应用新方案后旧方案变 `SUPERSEDED`；重排同一批工单的总时长不因旧计划而变长（排除自己 + 只算 `APPLIED`） |
| 10 | `releaseCarriesPlan` | 应用后下达 → 新任务的 `plan_start_time/plan_end_time/station_id` 来自方案；方案里任务已有 `stationId` 时不被覆盖 |
| 11 | `createFixesDueTimeFromPlanEnd` | 建单只填 `planEndTime` → `due_time` 被固化成同一个值 |
| 12 | `dueSnapshotSurvivesReapply` | 应用后重排同一批工单，方案明细与汇总的交期仍是原交期、延期分钟数不变 |
| 13 | `orderWithoutDueHasNoDelay` | 无交期工单：交期与延期都为 null，应用回写计划完工后重排也不把它当交期 |
| 14 | `fallsBackWhenStationTypeMissing` | 工位没填 `station_type` → 兜底到全部可用工位，明细 `message` 留痕「兜底」 |

测试全部继承 `PostgresIntegrationTest`（Testcontainers 真实 PG）；`ApsCalendar` 与 `ApsScheduler` 的纯逻辑用普通 `@Test` 直接打，不起 Spring。

## 6. 验收标准

- `mvn clean package` 全绿（196 → 约 206 tests），`npm run build` 通过；
- 真机：建 3 张工单压同一工位 → 预览看到串行排队 → 应用后工单计划日期被改写、延期分钟数正确 → 下达后工序任务的计划时间与方案一致；
- 跨周末场景在真机上验证一次（周五排到周一）；
- 浏览器：排产页勾选 → 预览 → 表格有值 → 应用 → 工单列表计划列变化，零 pageerror 零 4xx。

## 7. 分段

| 分段 | 内容 | 状态 |
|------|------|------|
| APS-1 | 本文：日历 + 工位串行 + EDD 正排 + 方案预览/应用 + 下达带出计划 | 本次 |
| APS-2 | 倒排（从交期往前推）+ 无限产能比较（看理论最早完工） | 已完成（`docs/aps-backward-scheduling-design.md`） |
| APS-3A | 产能负荷图：工位 × 日期的「已排 / 可用 / 排满」 | 已完成（`docs/aps-capacity-load-design.md`） |
| APS-3B | 工位并行产能（一台设备同时做 N 件，需 `base_station.capacity`） | 已完成（`docs/aps-parallel-capacity-design.md`） |
| APS-3C | 按车间的资源池（工序绑车间，车间内挑工位） | 已完成（`docs/aps-workshop-pool-design.md`） |
| APS-3D | 插单增量重排 | 暂缓（用户已决定不做） |

一次只做一个分段。

## 8. 验收记录（2026-12-18 真机 + 浏览器）

**环境**：MES `18081`（M23-APS1 包）、PostgreSQL 容器 `yichen-mes-postgres`、前端 dev `5174`；开发库迁移 `V33`。

### 8.1 数据与迁移

- `V32__aps_schedule.sql` 曾被就地修改（新增 `wo_order.due_time` 与 `wo_schedule_plan_item.due_time`），开发库已应用旧内容导致 `Migration checksum mismatch`。处理：回滚脚本（drop 三张新表、去掉 6 个新列、删除权限 66/67 与 `flyway_schema_history` 的 32 行）后重启，V32 以新 checksum 重跑成功；后续补的「历史交期回填」单独落 `V33`，不再动已应用的 V32。
- 三个真机场景：`WO202612160001` 交期 `2026-12-21 12:00`、`WO202612160002` 交期 `2026-12-21 18:00`、`WO202612160006` 无交期；工位仅 `ST-M9A`（`station_type` 为空）；日历先用内置兜底，后建 `CAL-4H`（08:00 起、每日 240 分钟）并绑到该工位。

### 8.2 排程结果（锚点 2026-12-18 16:50，周五下班后）

| 工单 | 工序 | 计划开始 | 计划结束 | 交期 | 延期 |
|------|------|----------|----------|------|------|
| WO202612160001 | OP10 总装 | 12-21 08:00 | 12-21 12:10 | 12-21 12:00 | 110 分钟 |
| | OP20 包装 | 12-21 12:10 | 12-21 13:50 | 同上 | — |
| WO202612160002 | OP10 | 12-21 13:50 | 12-21 15:30 | 12-21 18:00 | 850 分钟（跨到次日 08:10） |
| | OP20 | 12-21 15:30 | 12-22 08:10 | 同上 | — |
| WO202612160006 | OP10/OP20 | 12-22 08:10 | 12-22 09:20 | 无 | null（界面「—」） |

- 周五 16:50 基准 → 自动落到下周一 08:00；跨天下班 16:00 截止、次日 08:00 续排，与手算一致；
- 二次预览结果完全一致（排除自身占用）；应用第二个方案后第一个方案变 `SUPERSEDED`；
- 应用后 `wo_order.plan_start_time/plan_end_time` 回写正确，`due_time` 未被改动；
- `release` 下达 `WO202612160006` 后，工序任务的 `plan_start_time/plan_end_time/station_id` 与方案一致；
- 把工位绑到 240 分钟/天的 `CAL-4H` 后重排 `WO202612160001`：12-22 09:20 → 12:00（当日余 160 分钟）+ 12-23 08:00 → 09:30（余 90 分钟），按日历切分正确。

### 8.3 浏览器回归（Playwright + Edge，16 断言全绿）

`/execution/aps`：页面加载 → 下拉出现可排工单 → 生成预览（`SC20261218009`）→ 汇总表有交期/计划完工/交期达成 → 明细表有「交期」列与计划时间 → 确认弹窗后应用 → 状态变「已应用」；
`/base/calendars`：出现 `CAL-4H`、每日工时 240；
`/execution/wo`：出现「计划时间」列且含已排时间；接口回查 `planStartTime/planEndTime` 已回写。零 pageerror、零 4xx。

### 8.4 验收中修掉的缺陷

1. **交期自我参照**：原实现 `due_time` 为空时退回 `plan_end_time`，而应用方案会回写 `plan_end_time`，第二次排程等于拿自己上次的结果当交期，「延期」永远 0。改为只认 `due_time`，建单时固化 + `V33` 回填历史。
2. **方案明细缺交期快照**：应用后详情回读工单 `plan_end_time` 显示成交期。明细加 `due_time` 快照列，`summarize` 读快照。
3. **工作日历列表永远空**：`GET /api/v1/base/calendars` 返回裸数组，而前端 `CrudList` 按 `{records,total}` 渲染，页面显示「暂无数据 / 共 NaN 条」。改为分页返回。
4. **工位类型缺失整单排不出**：真库工位 `station_type` 为空而工序是 `ASSEMBLY`，严格按类型匹配会排不出；改为兜底到全部可用工位并在明细留痕。
5. **前端变量简写用了未声明的 `pageNum`**：`loadPlans(page)` 里写 `{ pageNum, pageSize }`，dev 模式下点「刷新」历史方案只是列表不动（`ReferenceError` 被 catch 吞掉），`npm run build` 才报 `TS18004`。改为 `pageNum: page`，并给浏览器回归补「历史方案列表有数据（含 SC 单号）」断言。
