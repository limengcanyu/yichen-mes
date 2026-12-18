# 倒排排程与交期可行性（APS 二期，M23-APS2）

> 上游：`docs/aps-scheduling-design.md`（APS-1 正排，已交付 `da67a45`）。
> 本文只做「从交期往前推」与「这个交期到底做不做得到」的判断，不改 APS-1 已有的正排行为。

## 1. 问题

APS-1 只回答一件事：**从某个基准往后排，这批工单什么时候能做完**。但车间每天的决策问题是另外两个：

1. **最晚什么时候必须开工**——「这单 12-31 要交，最晚几号必须开？」这是采购催料、班组安排班次的直接依据（SAP 的 backward scheduling）；
2. **这个交期做不做得到**——现在正排出来的完工时间常常晚于交期，但「晚」有两种完全不同的原因：
   - 产能本身不够（就算全厂只做这一单也来不及）→ 承诺必须改，或加人加班；
   - 只是被别的单占着（理论上来得及，是排不进去）→ 调顺序、插单、加班就能救。

这两种原因混在一句「延期 850 分钟」里，计划员没法决策。APS-1 的 `delayMinutes` 只是「计划完工 − 交期」，答不了「为什么」和「改什么」。

## 2. 目标与非目标

**目标**

- 新增倒排模式：以交期为上界，从末工序往前推，给出每张工单的**最晚开工时间**（`latestStart`），方案可预览、可应用（回写工单计划时间）；
- 每张工单给出**无限产能理论最早完工**（`earliestEnd`）——忽略其他工单占用、只保留工单内工序串行，回答「全厂只做这一单要多快」；
- 用两个数把交期结论拆成三态：`FEASIBLE`（来得及）/ `CAPACITY_LATE`（产能就不够）/ `SCHEDULE_LATE`（来得及但排不进去）；
- 正排、倒排两种方案都带这三个结论，方便对照；
- 前端排产页加「方向」切换与三列结论，倒排结果直接可应用。

**非目标（明确不做）**

- 不做求解器、不做多目标优化、不做自动选方向（人要能看到两个结果再决定）；
- 不做产能负荷图（工位 × 时间的热力图）——留到 APS-3；
- 不做插单增量重排（APS-3）；
- 不做「交期自动回写/自动改单」——交期是承诺，系统只报不改（沿用 APS-1 口径）；
- 不引入工作中心、不做并行工位/多机台产能（APS-3）。

## 3. 口径

### 3.1 两个方向，同一套约束

| | 正排 FORWARD（APS-1） | 倒排 BACKWARD（本期） |
|---|---|---|
| 起点 | 基准时间 `anchor` | 交期 `due_time` |
| 工序顺序 | 首工序 → 末工序 | 末工序 → 首工序 |
| 找位置 | 从前向后找第一个放得下的空隙 | 从后向前找最后一个放得下的空隙 |
| 结果含义 | 最早能什么时候做完 | 最晚必须什么时候开工 |
| 排序 | EDD：交期近的先排 | **交期远的先排**（从后往前堆占用，晚交期的先占后面） |
| 无交期工单 | 照常排（EDD 排最后） | `SKIPPED`，message「无交期，无法倒排」，不占工位 |

共享且必须一致的约束（沿用 APS-1，不能因为换方向就松掉）：

- 工单内工序按 `seq` 严格串行，后道不早于前道结束（倒排则前道不晚于后道开始）；
- 同一工位串行占用，不与 `busy`（其他工单的 `APPLIED` 明细）重叠；
- **排除本次参与排程的工单自己的旧占用**（`loadBusySlots` 已按 `workOrderIds` 排除），否则倒排会绕开自己上次的计划，越排越早；
- 只排 `CREATED` / `SCHEDULED`；已下达/已完工的降级 `SKIPPED` 并留痕；
- 应用新方案把同批旧 `APPLIED` 置 `SUPERSEDED`；
- 交期只认 `due_time`，`plan_end_time` 是计划完工（会被应用回写），不能当交期。

### 3.2 倒排算术（`ApsCalendar` 新增两个纯函数）

`advance(from, minutes)` 是「从某刻起占用 N 分钟，什么时候结束」。倒排需要它的镜像：

- `previousWorkingMoment(time)`：返回 ≤ time 的最近可工作时刻。在班中 → 自身；已过下班 → 当日下班；未到开工或非工作日 → 上一工作日下班。
- `rewind(to, minutes)`：返回 `start`，使占用区间 `[start, to)` 恰好 `minutes` 分钟（跨天、跨周末自然得出）。算法：从 `to` 往前，当日可用余量 = `to − dayStart(当日)`；不够就吃掉当日全部余量，再把「上限」挪到上一工作日下班，继续。

两个函数与 `advance` 共用同一份日历参数，跨周末、跨天没有独立分支——APS-1 的教训是**分支越多越容易在「周五下班前 30 分钟」算错**。

### 3.3 倒排找空隙

`findSlotBackward(stationId, latestEnd, minutes, cal)`：

1. `cur = previousWorkingMoment(latestEnd)`；
2. `start = rewind(cur, minutes)`，检查 `[start, cur)` 是否与工位上任何 `busy` 区间相交；
3. 不相交 → 就用 `[start, cur)`；
4. 相交 → 把 `cur` 挪到「所有相交区间中最早那个的 `start`」再 `previousWorkingMoment`，回到 2 重试（带 guard，防死循环）。

一次检查全部 `busy` 而不是逐个避让：逐个避让在「两个区间紧邻」时会退化成多次重试，且容易漏掉后一个。

### 3.4 无限产能基线 `earliestEnd`

定义：**只用本工单自己的工序串行，忽略其他工单占用**，从 `anchor` 起正排，末工序结束时刻。

- 实现上直接复用 `schedule(List.of(该单), calendars, fallback, List.of() /* busy 空 */, anchor)`，不新写一套；
- 不套用该工单的 `plan_start_time`（`notBefore`）——那是上次排程的结果，用它等于自我参照；
- 同理，**倒排模式忽略 `notBefore`**：倒排问的是「最晚必须何时开工」，下限由交期和工期决定，不该被上一次的计划开工顶住（正排保留 `notBefore`，它表示「这张单已经定了不早于某时」）；
- 用途只有一个：回答「产能本身够不够」。它比交期还晚，说明**再怎么调顺序都没用**。

### 3.5 可行性三态

对每张有交期的工单：

```
if (earliestEnd > dueTime)            -> CAPACITY_LATE  // 产能就不够，缺口 = earliestEnd - dueTime
else if (本次方案放不下这个交期)        -> SCHEDULE_LATE  // 理论可行，被占用挤的
else                                  -> FEASIBLE
```

「本次方案放不下」按方向取**本次方案的实际结果**：

- 正排：`计划完工 > dueTime`；
- 倒排：`计划开工 < anchor`（最晚开工被挤到基准之前，说明按当前占用已经来不及）。

> 实现订正（M23-APS2 验收时确认）：初稿写的是倒排看 `latestStart < anchor`，但 `latestStart` 是
> **无限产能基线**（每单单独倒排、不传任何占用），拿它判断「被别的单挤」永远不会成立——
> 第二单单独排总能排在交期前。真正能表达「挤不进去」的是本次方案排出来的实际开工。
> 因此两个方向都用本方案结果：正排看计划完工超没超交期、倒排看计划开工是否早于基准，
> 与 `earliestEnd` 只负责「产能本身够不够」形成分工。

`dueTime == null` → `feasibility = null`，界面显示「—」，**不猜**。这与 APS-1「无交期不给延期结论」一致。
本次方案没排出时间来（`UNSCHEDULED` / `SKIPPED`）同样返回 `null`：没有计划就没有可行性结论。

`CAPACITY_LATE` 的缺口分钟数复用 `delayMinutes`（正排下它已经是 `计划完工 − 交期`），不再新增字段。

**界面呈现**：倒排把工序排到基准之前时，`计划完工` 仍可能早于交期，只按时间比较会显示「按期」，
与可行性 tag 自相矛盾。所以汇总表「交期达成」列**可行性优先**：`CAPACITY_LATE` / `SCHEDULE_LATE`
直接显示红色「来不及」，其余才按时间比较给「按期 / 延期」。

### 3.6 LATE 不裁剪

倒排结果早于基准时**原样返回**，不做「截断到 now 再排」：
把最晚开工拉到现在，等于伪造一个做不到的计划，还看不出「差了多少」。
倒排方案应用后 `plan_start_time` 就是「最晚开工时间」，它落在过去也是事实——界面靠 `SCHEDULE_LATE` 标红提示，而不是靠改数掩盖。

## 4. 改动清单

### 4.1 数据（V34）

```sql
ALTER TABLE wo_schedule_plan      ADD COLUMN direction    VARCHAR(16) NOT NULL DEFAULT 'FORWARD';
ALTER TABLE wo_schedule_plan_item ADD COLUMN earliest_end TIMESTAMP;
ALTER TABLE wo_schedule_plan_item ADD COLUMN latest_start TIMESTAMP;
ALTER TABLE wo_schedule_plan_item ADD COLUMN feasibility  VARCHAR(16);
```

- 三个分析列落在**该工单的每一行**（同值），不让查询方记「哪一行有值」；
- `direction` 给默认值 `FORWARD`，历史方案天然是正排，不用回填；
- 不加订单级子表：方案明细本来就是「工单 × 工序」，为三个标量再开一张表不划算。

### 4.2 后端

| 文件 | 改动 |
|------|------|
| `aps/ApsCalendar` | 新增 `previousWorkingMoment`、`rewind` |
| `aps/ApsScheduler` | 新增 `scheduleBackward(...)`（排序按交期远→近）、私有 `findSlotBackward`；`OrderDemand` 不变 |
| `entity/SchedulePlan` | +`direction` |
| `entity/SchedulePlanItem` | +`earliestEnd` / `latestStart` / `feasibility` |
| `dto/ApsPlanRequest` | +`direction`（缺省 `FORWARD`，非法值按 `FORWARD`） |
| `dto/ApsPlanView` | +`direction` |
| `dto/ApsOrderView` | +`earliestEnd` / `latestStart` / `feasibility` |
| `service/impl/ApsScheduleServiceImpl` | `preview` 按 `direction` 分流；先算 `earliestEnd`（每单单独无限产能正排），再算本次方向；写入三列；`summarize` 读明细列而不是重算 |
| `service/impl/WorkOrderServiceImpl#release` | 不变：仍按 `(工单, seq)` 取最近 `APPLIED` 明细回填计划时间与工位（倒排方案同样适用） |

关键实现点：

- **`earliestEnd` 每单一次调用**：N 张工单就 N 次 `schedule`，N 是「本次勾选的工单数」（十几张量级），不做批内共享，换取逻辑简单；
- **`summarize` 不再重算**：三列已经在明细上，直接取；避免「预览时的算法」和「详情页的算法」两份实现漂移；
- 倒排方案预览后 `plan.planStatus` 仍是 `PREVIEW`，应用走同一个 `apply`，`SUPERSEDED` 规则不变。

### 4.3 前端（`views/execution/Schedule.vue`）

- 工具栏加「方向」单选：`正排（从基准往后）` / `倒排（从交期往前）`，默认正排；
- 方案头加方向标签（`正排` / `倒排`）；
- 汇总表在「交期达成」后加三列：`最晚开工`、`理论最早完工`、`可行性`（三态 tag：绿「来得及」/ 橙「排不进去」/ 红「产能不够」，无交期显示「—」）；
- 说明文案补一句：`倒排给的是最晚开工，正排给的是最早完工；理论最早完工忽略其他工单占用`；
- 明细表不动（时间列本身就是本次方向的结果）。

## 5. 测试计划

`ApsBackwardSchedulingTest`（纯算法，不起 Spring，日历 08:00–16:00 / 480 分钟）：

| # | 用例 | 断言 |
|---|------|------|
| 1 | `rewindStaysInDay` | `rewind(16:00, 120)` → 14:00 |
| 2 | `rewindCrossesToPreviousDay` | `rewind(09:00, 120)`（当日只走了 60 分钟）→ 前一日 15:00 |
| 3 | `rewindSkipsWeekend` | 周一 08:30 `rewind(..., 60)` → 上周五 15:30 |
| 4 | `previousMomentAfterShift` | 18:00 → 当日 16:00；周日 10:00 → 周五 16:00 |
| 5 | `backwardOperatesReverseOrder` | 两道工序各 50 分钟、交期 16:00 → OP20 `[15:10,16:00)`、OP10 `[14:20,15:10)`，`latestStart=14:20` |
| 6 | `backwardAvoidsBusy` | 工位 `[14:30,16:00)` 被占 → OP20 从 `[15:10,16:00)` 退到 `[13:40,14:30)`，OP10 `[12:50,13:40)`，`latestStart=12:50`（占用区间必须真的压到工序要放的位置，否则「避开」无从发生） |
| 7 | `backwardLatenessNotClipped` | 交期 09:00、需 100 分钟 → `latestStart` 早于 08:00（考勤日往前跨），不截断到基准 |
| 8 | `backwardSkipsOrderWithoutDue` | 无交期工单 `SKIPPED` + message「无交期」（服务层在建需求前就拦下，明细落 `SKIPPED` 而不是 `UNSCHEDULED`） |
| 10 | `backwardPicksLatestStation` | 首选工位被占时选结束最晚的空闲工位（倒排的「最晚」语义） |
| 9 | `farDueFirstInBackward` | 同日两单各 100 分钟，A 交期 16:00、B 交期 15:00 → A 占 `14:20-16:00`（`latestStart` 仍 14:20），B 被挤到 `latestStart=12:40`；若先排 B 则 A 会是 12:30，用例能区分排序 |

`ApsBackwardFlowTest`（Spring + 真实 PG）：

| # | 用例 | 断言 |
|---|------|------|
| 1 | `previewBackwardWritesDirectionAndLatestStart` | 方案 `direction=BACKWARD`，明细 `latest_start` 有值、`earliest_end` 有值，工单计划时间**未**被改 |
| 2 | `applyBackwardWritesOrderPlan` | 应用后 `plan_start_time` = `latestStart`、`plan_end_time` = 末工序结束 |
| 3 | `capacityLateWhenTheoreticalTooLate` | 交期早于理论最早完工 → `CAPACITY_LATE` |
| 4 | `scheduleLateForwardWhenSqueezed` | 正排：两单各 60 分钟、交期 11:00，第一单 08:00-10:00 `FEASIBLE`，第二单 10:00-12:00 → `SCHEDULE_LATE` |
| 4b | `scheduleLateBackwardWhenSqueezed` | 倒排：第一单两道 120 分钟占满 08:00-12:00，第二单被挤到基准之前 → `SCHEDULE_LATE`（理想基线 `latestStart` 仍是交期前的 10:00） |
| 5 | `feasibleWhenPlentyOfTime` | 交期很远 → `FEASIBLE`，三列都有值 |
| 6 | `noDueNoFeasibility` | 无交期 → `feasibility=null`、倒排模式 `SKIPPED` |
| 7 | `backwardSupersedesOldPlan` | 倒排方案应用后同批旧方案 `SUPERSEDED` |
| 8 | `backwardExcludesItself` | 已应用倒排方案后用同一批工单再倒排，`latestStart` 不变 |
| 9 | `releaseFromBackwardPlan` | 倒排方案应用后下达，任务计划时间与方案一致 |
| 10 | `invalidDirectionFallsBackToForward` | `direction=BOGUS` → 按正排执行，不报错 |

## 6. 验收标准

- `mvn test` 全绿（新增约 19 例，总数 241 → 约 260）；`npm run build` 通过；
- 真机：同一批 3 张工单分别跑正排 / 倒排，倒排的 `latestStart` 与手算一致；把一张工单交期改到「理论最早完工之前」→ 出现 `CAPACITY_LATE`；把两张工单交期都压到当天上午 → 出现 `SCHEDULE_LATE`；
- 倒排方案应用后工单计划时间回写、旧方案 `SUPERSEDED`、下达任务带出计划时间；
- 浏览器：方向切换 → 倒排预览 → 汇总表三列有值且可行性 tag 正确 → 应用 → 工单列表计划时间变化，零 pageerror 零 4xx。

## 7. 分段

| 分段 | 内容 | 状态 |
|------|------|------|
| APS-1 | 日历 + 工位串行 + EDD 正排 + 方案预览/应用 + 下达带出 | 已完成 |
| APS-2 | 本文：倒排（最晚开工）+ 无限产能基线 + 交期三态 | 本期 |
| APS-3A | 产能负荷图（工位 × 日期的已排/可用） | 已完成（`docs/aps-capacity-load-design.md`） |
| APS-3B | 工位并行产能（`base_station.capacity`） | 已完成（`docs/aps-parallel-capacity-design.md`） |
| APS-3C | 车间资源池（工序绑车间） | 已完成（`docs/aps-workshop-pool-design.md`） |
| APS-3D | 插单增量重排 | 暂缓（用户已决定不做） |

一次只做一个分段。

## 8. 验收记录（2026-12-18）

**迁移与测试**：V34 应用成功（`now at version v34`）。新增 `ApsBackwardSchedulingTest` 10 例（纯算法）+
`ApsBackwardFlowTest` 11 例（Spring + 真实 PG），本批 261 个 `@Test` / 42 个类全绿；`npm run build` 通过。

**真机（锚点 2026-12-18 16:50，周五；工位 ST-M9A 绑 CAL-4H 240 分钟/天）**：

| 方案 | 场景 | 结果 |
|------|------|------|
| `SC20261218011` | 001（50 件，due 12-21 12:00）+ 002（20 件，due 12-21 18:00）倒排 | 002 先排（交期远先排）占 `12-21 09:40-11:20` + `11:20-12:00`，`latestStart=09:40`、`earliestEnd=10:20`、`FEASIBLE`；001 的 OP20 退到 `08:00-09:40`、OP10 跨日 `12-17 11:50 → 12-18 12:00`，`earliestEnd=12-22 09:50`（250 分钟一道工序超过单日 240 分钟）→ `CAPACITY_LATE`。应用后 001 `plan_start=12-17 11:50`、`plan_end=12-21 09:40`，002 `09:40 → 12:00`；下达 001 后任务 `OP10 12-17 11:50-12-18 12:00`、`OP20 12-21 08:00-09:40`，工位 ST-M9A 一并带出 |
| `SC20261218012` | 同批再倒排 | `latestStart` 与 011 完全一致（不挤自己）；应用后 011 → `SUPERSEDED` |
| `SC20261218013/014` | 002 + 新建紧交期工单（50 件，due 12-21 09:00） | 002 `FEASIBLE`；紧交期单 `CAPACITY_LATE`，汇总表「交期达成」显示「来不及」 |

**浏览器回归**（`/tmp/pw/browser-aps2.cjs`，23 断言全绿、零 pageerror 零 4xx）：方向单选可切换、提示文案含倒排语义、
方案头显示「倒排」、汇总表三列齐全、`来得及` / `产能不够` tag 正确、历史方案列表出现「倒排」、应用后状态 `已应用`、
工单页计划时间刷新、接口校验 `direction=BACKWARD` 且计划开工落在交期当天上午。

**验收中订正的三处口径**（已回写 §3.5 与测试计划）：

1. **三态判据改用「本次方案的实际结果」**：初稿写倒排看 `latestStart < anchor`，但 `latestStart` 是无限产能基线，
   第二单单独排总能排在交期前，`SCHEDULE_LATE` 永远不会触发（首版流程测试直接红了）。改为正排看计划完工、
   倒排看计划开工，基线只负责判 `CAPACITY_LATE`；
2. **无交期工单在倒排下应是 `SKIPPED` 而不是 `UNSCHEDULED`**：前者是「不该参与」，后者是「排不下」。服务层
   在建需求前用 `skipReasons` 整单拦下，明细写「工单无交期，无法倒排」；
3. **「交期达成」列可行性优先**：倒排会把工序排到基准之前，此时计划完工可能早于交期，只按时间比会显示「按期」，
   与「产能不够」tag 自相矛盾。LATE 一律显示红色「来不及」。
