# M42 保养计划自动生成任务（时间基调度）设计

> 状态：设计待评审（未开发）
> 对标：SAP PM（Maintenance Plan：Scheduling indicator / Call horizon / Scheduling period）、Oracle EAM（PM Schedule → Work Order 生成）、用友 U8 设备管理（保养计划自动生成工单）、金蝶 EAS（设备维护计划）、Odoo Maintenance（preventive frequency → request）
> 只对齐中小离散制造的核心：**计划 → 到点自动开单 → 人开工人干完 → 回写下一次**，不做批量补历史、不做预测性维护、不做自动派工

---

## 1. 现状与缺口

M38 把「保养计划 → 到期看板 → 手动生成任务 → 开工（设备进保养态）→ 完成回写」这条路修通了，M39/M40/M41 在它上面继续长（点检、备件、可靠性）。但**「到点自动开单」这一步是缺的**：

| 已有 | 缺什么 | 后果 |
| --- | --- | --- |
| 到期看板按 `OVERDUE / DUE_SOON / OK` 实时算 | 只有人点进来看才发现超期 | 保养是**周期性**动作，靠人每天盯看板，落地一周就断 |
| 计划行有「生成任务」按钮（单条） | 没有「全部到期的都生成一次」的入口 | 20 台设备要手点 20 次；漏点的那台静默超期 |
| 完成任务会回写 `last_done_date`，到期日随之前移 | 到期日推进了，**没有人把它变成下一张任务** | 一张计划实际只会被生成一次，M38 的「周期」语义没闭环 |

**M42 只解决一件事**：让「到期」这件事在没有人的时候也能变成「待执行的保养任务」，且**重复跑不会重复开单**。

---

## 2. 概念映射（对齐主流）

| 本设计 | SAP PM | Oracle EAM | 用友 / 金蝶 | 说明 |
| --- | --- | --- | --- | --- |
| 自动生成开关 `auto_generate` | Scheduling indicator（Time-based）+ 计划状态 | PM Schedule「Auto-generate work orders」 | 计划参数「自动生成工单」 | 计划的属性，**不是全局开关** |
| 提前生成天数 `generate_ahead_days` | Call horizon（调用地平线） | Lead time / Lead days | 提前生成天数 | 到「到期日 − N 天」就开单，给采购备件、排人手留时间 |
| 定时调度 | Scheduling run（deadline monitoring） | PM 批处理 | 定时任务 | 每天跑一次，只处理「已进入地平线」的计划 |
| 生成的单据 | Maintenance Order（PM01） | Work Order | 保养工单 | 复用 M38 的 `base_maint_task`（`PREVENTIVE`） |

**「提前预警天数」`advance_days` 与「提前生成天数」`generate_ahead_days` 是两个字段、两件事**：前者只决定看板上标不标黄（给人看），后者决定什么时候自动开单（给系统执行）。把两者合成一个字段，等于让「页面颜色」去控制「建单据」，改颜色就会多开单——这是 ERP 侧反复踩过的「一个字段承载两个业务口径」（AGENTS 坑 54 的同型问题），本期明确分开。

---

## 3. 设计决策

**D1 自动生成是**计划级属性**，不是全局开关。**
`auto_generate BOOLEAN DEFAULT FALSE` + `generate_ahead_days INT DEFAULT 0`。默认关：存量计划升级后行为不变，谁开谁生效。

**D2 到期口径只有一处：`MaintDues.nextDue(plan)`。**
生成判定 = `nextDue − generate_ahead_days <= today`。看板、单条生成、批量生成、定时任务四处必须同源，否则会出现「看板说该做了、自动开单不开」。

**D3 欠账只补一期，不补历史多期。**
`nextDue` 已过去 90 天（比如系统停机两个月），本期只生成**当前这一次**到期任务。理由：① 保养的目的是「现在把设备维护一遍」，补 3 个月前、2 个月前、1 个月前那三张单没有任何作业意义，只会在台账里堆三条永远不可能按时完成的历史单据；② SAP 的 scheduled/call 语义同样一次一个 order；③ 补多期必须回答「补的那几期也算完成吗」这种业务问题，本期不做（§9）。

**D4 建单逻辑只复用 `MaintTaskService.generateFromPlan`，不另写一套。**
它已经处理了：计划停用校验、设备存在校验、`uk_maint_task_open` 并发兜底、`reused` 标记、设备名回填。批量入口只负责「筛计划 + 循环 + 汇总 + 兜异常」。

**D5 单个计划失败不阻断其他计划（部分成功是一等结局）。**
`generateFromPlan` 在「计划停用 / 设备已删」时抛 `BusinessException`，批量入口逐条 catch 收进 `failures`（带 planId / 计划名 / 原因原文），继续下一条。整体返回而不是抛错——与 M40 备件出库同一条原则（AGENTS 坑 135）：**批量动作的结局必须是可表达的，不是异常**。

**D6 定时任务放 `yichen-mes-admin`，不放 `base`。**
`yichen-mes-base` 的依赖只有 common + web + mybatis-plus（没有 framework），拿不到 `TenantContext`；而定时任务没有租户上下文，必须逐租户 set/clear。任务类放启动模块，按 `CollectorFlushJob` 的写法：跨租户扫 `SELECT DISTINCT tenant_id FROM base_maint_plan WHERE ...`（**不需要 `sys_tenant` 表**，扫的就是要处理的集合），再逐租户处理。

**D7 定时任务与手动按钮走同一条代码路径。**
`POST /api/v1/base/maint-plans/generate-due` 调的就是 job 内部那个 service 方法。差异只有「谁来触发」——人点按钮不会让语义漂移（否则「手动生成」和「自动生成」两套判定，迟早不一致）。

**D8 幂等靠库，不靠先查后插。**
同一计划同一次到期最多一张在途任务，靠 M38 的部分唯一索引 `uk_maint_task_open(tenant_id, plan_id, due_date) WHERE status IN ('OPEN','IN_PROGRESS')`。定时任务重跑、手动按钮连点、并发两个请求，都只会得到 `reused`。

**D9 定时任务默认每天 02:10，可用配置关掉。**
`yichen.mes.base.maint-generate-enabled`（默认 `true`）+ `yichen.mes.base.maint-generate-cron`（默认 `0 10 2 * * ?`）。凌晨跑，避开上班高峰；测试里 `false` 关掉，避免真实调度干扰断言（坑 110 的同类：时序语义不要混进功能断言）。

**D10 手动入口不新增权限码，`base:maint` 复用。**
菜单与路由不动（M38 已有 `/base/maint-plans`），所以不涉及 `sys_permission`、`router/index.ts`、`views/layout/Index.vue` 三处（AGENTS 坑 49）。

**D11 生成结果是一个统计对象，页面直接显示。**
`MaintGenerateResult{ today, scanned, generated, reused, skipped, failures[] }`。`skipped` = 未到期 / 已停用 / 未开自动生成按「未到期」合并计数？——**不合并**：`scanned` 是「扫到的计划数」，`generated + reused + notDue + disabled + noAuto + failures.length == scanned` 必须自证（前端与测试都按这个恒等式校验）。

**D12 时区/日期基准：`today` 用服务器本地日期（`LocalDate.now()`），接口允许显式传 `today` 便于验收与补跑。**
传了就用传的，但**只允许向前 7 天内**（防止误传未来日期把一年的计划全开出来）——超过范围抛 `10001`。

---

## 4. 数据模型（迁移 `V52__maint_auto_generate.sql`）

```sql
ALTER TABLE base_maint_plan
  ADD COLUMN auto_generate BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN generate_ahead_days INTEGER NOT NULL DEFAULT 0;

ALTER TABLE base_maint_plan
  ADD CONSTRAINT ck_maint_plan_generate_ahead
  CHECK (generate_ahead_days >= 0 AND generate_ahead_days <= cycle_days);

COMMENT ON COLUMN base_maint_plan.auto_generate IS '是否参与自动生成任务（默认关；存量计划升级后行为不变）';
COMMENT ON COLUMN base_maint_plan.generate_ahead_days IS '提前多少天生成任务（0=到期当天）；与 advance_days（页面预警标色）语义不同';
```

- 不加索引：计划表在中小企业是几十到几百行，全表扫即可；`idx_maint_plan_eq` 已存在。
- 不新增权限、不新增表、不动 `base_maint_task`。

---

## 5. 后端清单

| 文件 | 动作 |
| --- | --- |
| `yichen-mes-admin/src/main/resources/db/migration/V52__maint_auto_generate.sql` | 新增：两列 + CHECK + 注释 |
| `base/entity/MaintPlan.java` | 改：`autoGenerate` / `generateAheadDays` + `needReview` 之类派生字段不加 |
| `base/dto/MaintGenerateResult.java` | 新增：`today / scanned / generated / reused / notDue / disabled / noAuto / failures[]`（`Failure(planId, planName, reason)`） |
| `base/service/MaintPlanAutoService.java`（接口）+ `impl/MaintPlanAutoServiceImpl.java` | 新增：`generateDue(LocalDate today)` —— 扫本租户「`auto_generate=true` 且未删除」的计划 → 逐条判定 → 调 `generateFromPlan` → 汇总 |
| `base/service/MaintPlanService.java` / `impl` | 改：`create/update` 校验新字段（`0 <= generate_ahead_days <= cycle_days`，`auto_generate=true` 时 `cycle_days` 必填已有）；`page/detail` 回填不变（新字段是库里列，自动带出） |
| `base/controller/MaintPlanController.java` | 改：`POST /api/v1/base/maint-plans/generate-due?today=` |
| `yichen-mes-admin/.../job/MaintGenerateJob.java` | 新增：`@Scheduled(cron = "${yichen.mes.base.maint-generate-cron:0 10 2 * * ?}")` + `@ConditionalOnProperty(...enabled, matchIfMissing = true)`，跨租户扫租户 → 逐租户 `TenantContext` + `generateDue(LocalDate.now())`，异常只 warn |

判定顺序（`MaintPlanAutoServiceImpl.generateDue`）：

```
plans = 本租户 auto_generate=true 且 deleted=false 的全部计划
for plan:
  scanned++
  if status != ENABLED            -> disabled++,  continue
  due = MaintDues.nextDue(plan)
  if due == null                  -> disabled++（计划没生效日，属脏数据，单独计数会误导，并入 disabled 并记 failure? 见 Q3）
  if due - ahead > today          -> notDue++,   continue
  try  task = taskService.generateFromPlan(plan.id)
       task.isReused() ? reused++ : generated++
  catch BusinessException e       -> failures += (plan.id, plan.name, e.message)
```

---

## 6. 前端清单（`views/base/MaintPlan.vue`）

1. 计划列表加两列：「自动生成」（`el-switch`，勾选即时 `PUT` 更新，失败回滚并提示）、「提前生成」（`{n} 天`，`0` 显示「到期当天」）。列宽预算：现有列合计 + 96 + 92，若超出可视宽度，把「提前预警」列的 tooltip 收进「自动生成」列（**先算总和再加列**，AGENTS 坑 38/59）。
2. 编辑弹窗加两个表单项：`el-switch`「参与自动生成」+ `el-input-number`「提前生成天数」（`0..cycleDays`，联动 `cycle_days` 变化时 clamp 并提示）。
3. 页面头加按钮「立即按计划生成」（`el-button type="primary" plain`），点击后调 `POST /generate-due`，用 `ElMessageBox.alert` 展示 `生成 N 张 / 复用 M 张 / 未到期 K 个 / 已停用 D 个 / 未开启 A 个 / 失败 F 个`，失败明细折叠在同一个弹窗里（最多 5 条 + 「等 N 条」）。
4. 「到期看板」页签顶部加一行说明：**「自动生成只处理已开启『自动生成』的计划；到点没开单先看这一列」**——避免用户以为看板有单就一定会自动开。
5. 文案要求：开关旁的说明写「开 = 到期自动开任务单（每天凌晨检查一次）」，不要只写「自动」。

---

## 7. 测试清单（`MaintAutoGenerateTest`，真实 PostgreSQL 18，12 例）

| # | 用例 | 断言要点 |
| --- | --- | --- |
| 1 | `dueTodayGenerates` | `nextDue = today`、`auto=true` → `generated=1`，任务 `PREVENTIVE`、`dueDate=nextDue`、`planId` 正确 |
| 2 | `aheadWindowGenerates` | `nextDue = today+2`、`ahead=3` → 生成；`ahead=1` → `notDue` |
| 3 | `notDueSkipped` | `nextDue = today+10`、`ahead=3` → `notDue=1`、`generated=0` |
| 4 | `autoFlagOffSkipped` | `auto=false` 到期当天 → `noAuto=1`，任务表无该计划的行 |
| 5 | `disabledPlanSkipped` | 计划 `DISABLED` → `disabled=1`，且**不因停用而记录 failure**（停用是正常状态） |
| 6 | `secondRunReuses` | 连跑两次 → 第二次 `reused=1 / generated=0`，任务总数不变 |
| 7 | `overdueGeneratesOnlyOne` | `nextDue = today-40` → 生成 1 张（due 仍是那个历史日期），**不补 40 天里的多期** |
| 8 | `deletedEquipmentFailsOthersContinue` | 计划 A 的设备被逻辑删、计划 B 正常 → `failures=1` + `generated=1`，A 的原因文案含「设备不存在」 |
| 9 | `finishedTaskAdvancesNextCycle` | 生成 → 开工 → 完成（回写 `last_done_date`）→ 再跑生成下一期，任务 `dueDate` 前移一个周期、两张单并存（一张 DONE 一张 OPEN） |
| 10 | `multiTenantScanned` | 租户 2 的到期计划也会被生成（跨租户扫描生效），且任务落在租户 2 |
| 11 | `resultIdentityHolds` | 一批混合数据下 `generated+reused+notDue+disabled+noAuto+failures == scanned` |
| 12 | `todayWindowGuard` | `today` 传未来 30 天 → `10001`；传昨天 → 正常按昨天算（`notDue` 变化） |

> 说明：`today` 一律用**固定日期**（如 `2026-12-20`）配合固定 `start_date`，不用 `LocalDate.now()`——坑 130。

---

## 8. 自审（Q1–Q10）

**Q1 为什么不让计划「预生成未来 N 期」？**
预生成会造出一堆「日期在未来的 OPEN 单」，看板上全是噪音，且计划一改周期就要删一批。SAP 的 scheduling 也是「到期前按 call horizon 生成当期」，预生成是 APS 类的思路，不属于维护管理。

**Q2 为什么定时任务不放在 base 模块，而是要额外一个 job 类？**
不是「放哪更优雅」，是 `base` 拿不到 `TenantContext`（无 framework 依赖，坑 131）。放 admin 是唯一不引入反向依赖的位置。

**Q3 计划没有 `start_date` 时（脏数据）怎么计数？**
`start_date` 在 DDL 里 `NOT NULL`，服务层也校验，理论上不会出现。防御式处理：`MaintDues.nextDue` 返回 null 时计入 `failures`（原因「计划缺少生效日」）而不是静默 `notDue`——**静默跳过等于让一条脏数据永远不被发现**。

**Q4 手动按钮与定时任务同一条代码路径，会不会让人误以为按钮是「只生成我看的这一台」？**
不会：单台的入口是行内「生成任务」按钮（M38 已有）。批量按钮文案写「立即按计划生成」，结果弹窗里列出「扫到 N 个计划」，语义自证。

**Q5 一个人连点两次按钮会不会开出两张单？**
不会，`generateFromPlan` 先查在途 + `uk_maint_task_open` 兜底，第二次得 `reused`。这也是「必须复用 generateFromPlan 而不是自己 insert」的原因。

**Q6 `generate_ahead_days` 允许超过 `cycle_days` 吗？**
不允（CHECK + 服务层校验）。假如周期 7 天、提前 10 天，则「上一张还没到期就生成了下一张」，永远有两张在途，等于把「一计划一期」变成 N 张。上限锁死在周期长度。

**Q7 到期日已过很久（超期）时，任务的 `planDate` 写今天还是到期日？**
写今天（开工计划日 = 现实），`dueDate` 保留真实到期日——这样「超期 40 天才做」在台账上看得出，将来做「按期完成率」也还有数据。与 M38 单条生成一致。

**Q8 定时任务跑失败（数据库抖动）会不会漏掉一整天？**
会漏，但**下一次跑仍会补上**：判定条件是「进入地平线」，不是「今天正好到期」。只要计划还在 `auto_generate=true` 且没生成当期单，下一次调度就会开出来（`reused` 兜重复）。这正是 D2 用「≤」而不是「==」的原因。

**Q9 是否需要给「自动生成的单」加来源标记？**
`plan_id` 非空 + `task_type=PREVENTIVE` 已经能区分来源（手工建单 `plan_id` 恒为 null，M38 已定）。再加 `source` 列属于重复表达，不做。

**Q10 多租户扫描用 `SELECT DISTINCT tenant_id FROM base_maint_plan`，会不会扫到「全部计划都停用」的租户？**
会，然后逐条 `disabled++`，开销是一次空循环。可接受：租户数量在中小企业是个位数，且这个查询本身就是索引扫描。

---

## 9. 不做（本期明确排除）

1. **补生成历史多期**（`nextDue` 晚于今天 N 个周期时批量补 N 张）——理由见 D3。
2. **按运行小时 / 产量 / 计数器的「用量基」保养**（SAP 的 counter-based）：需要设备计数器与累计值主数据，M41 只做到「区间统计」，没有计数器。
3. **自动派工 / 自动指定执行人**：M38 用审计字段记执行人，不建「维护班组」主数据。
4. **提前触发的通知**（站内信 / 邮件 / 企业微信）：全仓只有 Outbox→ERP 一条外发通道，维护通知属新通道。
5. **自动开工**（生成即 `IN_PROGRESS` + 置设备 `MAINTENANCE`）：设备状态必须由人确认（人可能改期），自动开工会让 OEE 里凭空多出计划停机。
6. **计划的「暂停区间」**（某段时间不生成，如设备封存）：需要区间表与判定，本期不做。
7. **批量生成的干跑预览**（`dryRun`）：结果对象已经能回答「会开几张」，先跑再看，不做两阶段。
8. **给 `base_maint_task` 加 `source` 列**：见 Q9。
9. **在设备台账列表里显示「自动生成」状态**：台账是主数据页，混入计划配置会造成「一台设备多个计划」的表达困难（M41 §9 同款理由）。
10. **定时任务的执行历史表**（每次跑了多少单）：日志足够；要有报表再说（避免又一个「两套数字」）。

---

## 10. 交付记录

### 10.1 落地清单

| 层 | 文件 | 说明 |
|----|------|------|
| 迁移 | `V52__maint_auto_generate.sql` | `auto_generate BOOLEAN NOT NULL DEFAULT FALSE`、`generate_ahead_days INTEGER NOT NULL DEFAULT 0`、CHECK `ck_maint_plan_generate_ahead`（`0..cycle_days`） |
| 实体 | `base/entity/MaintPlan.java` | 两列；`createPlan` 补默认值，`updatePlan` 显式 set（null = 不修改） |
| 校验 | `base/service/impl/MaintPlanServiceImpl.java` | 提前生成天数 `0..cycleDays`，越界抛 10001 |
| DTO | `base/dto/MaintGenerateResult.java` | `today/scanned/generated/reused/notDue/disabled/noAuto/failures[]` |
| 服务 | `base/service/MaintPlanAutoService.java` + `impl/MaintPlanAutoServiceImpl.java` | 扫全部计划分桶；建单只调 `MaintTaskService.generateFromPlan`；单条失败收 `failures` |
| Mapper | `base/mapper/MaintPlanMapper.java` | `selectTenantsWithAutoGenerate()`（跨租户取 `DISTINCT tenant_id`） |
| 接口 | `base/controller/MaintPlanController.java` | `POST /api/v1/base/maint-plans/generate-due?today=`，`today` 晚于今天 +7 天直接 10001 |
| 定时 | `admin/job/MaintGenerateJob.java` | `@Scheduled(cron=02:10)`；跨租户 → 逐租户 `TenantContext` → `finally clear`；开关 `yichen.mes.base.maint-generate-enabled` |
| 测试 | `admin/src/test/.../MaintAutoGenerateTest.java` | 15 例 |
| 前端 | `views/base/MaintPlan.vue`、`api/base.ts` | 列表「自动生成」列（`提前 N 天` / `手动`）、弹窗开关 + 提前生成天数、顶部「立即按计划生成」、看板口径说明 |

### 10.2 测试（15 例，全绿）

`MaintAutoGenerateTest`：到期当天 / 提前窗口 / 未到期 / 未开启自动 / 已停用 / 二次跑复用 / 超期只补一期 /
设备已删不阻断 / 完成后推进下一期 / 跨租户隔离 / 恒等式 / 提前天数 > 周期 / 基准日守卫（+7 边界）/ 新增默认值 /
**定时任务跨租户运行且跑完清租户上下文**。

既有 `MaintPlanTest`(7) + `MaintTaskTest`(10) 同批回归全绿（`updatePlan` 改了 set 列表，必须一起跑）。

### 10.3 真机核对（PostgreSQL 18，库 `yichen_mes`）

- 造数：`base_maint_plan` 新增「M42验收-月度保养」（`EQ-ACC-01`，周期 30，`start_date=2026-11-23` → `nextDue=2026-12-23`，`auto_generate=TRUE`，`generate_ahead_days=0`）。
- 第一次 `POST /generate-due`：`scanned=3, generated=1, reused=0, noAuto=2`（另两条是 M38 时代的手动计划）。
- 第二次：`generated=0, reused=1` —— 幂等靠 `uk_maint_task_open` 命中既有单，未产生第二张。
- 落库：`base_maint_task` 新增 `MT202612230006`，`plan_id` 指向该计划、`due_date=2026-12-23`、`status=OPEN`、`tenant_id=1`。
- 守卫：`?today=2027-01-10` → `10001 基准日不能晚于今天 + 7 天`。

### 10.4 浏览器回归

`yichen-drama/e2e/mes42-maint-autogen.mjs`：**16 项全绿**。覆盖侧栏入口、新增列、口径说明、行内标签（`提前 0 天` / `手动`）、
批量生成返回统计（二次跑显示「复用 1 张」）、弹窗开关联动「提前生成(天)」显隐、看板两套口径说明、0 pageerror / 0 `code≠0`。

首轮唯一失败是脚本自己「在首页找侧栏」拿到空文本（layout 尚未渲染），改为进页面后读 `.el-menu` 文本即过。

### 10.5 全量回归

79 类 **631 例**全绿（16 批 × 5 类，每批失败自动重跑 3 次）。过程中的两类假红都不是代码问题：
① 同机 `jxf-boot` / `jxf-cloud` 在跑各自的测试，`docker rm -f label=org.testcontainers=true` 是**全局**的，把本项目的 postgres 容器删掉（Connection refused / `CannotGetJdbcConnection`）；
② Docker Desktop 的 `Docker.raw` 写满（`initdb: could not create directory .../pg_wal: No space left on device`，容器直接 exit 1）。
`docker builder prune -f` 释放 20.46GB 后恢复正常。**判据与坑 50 一致：代码没改、单类绿、批量红 → 先看同机其他仓库的 surefire，再看 `docker exec <pg> df -h`**。

### 10.6 已知限制

1. 定时任务按服务器**当天**判定，容器时区错位会整体偏一天（与 M41 报表的日期口径同源），部署脚本已固定 `Asia/Shanghai`。
2. `planDate` 由 `generateFromPlan` 取 `LocalDate.now()`，补跑历史日期时「计划日 = 今天、到期日 = 历史日」，这是刻意的：单据要反映「今天才安排做」。
3. 同一天内改小 `cycleDays` 可能让 `nextDue` 前移落到「已有在途单」的旧到期日之外，从而再开一张新的（旧单仍在，需人工取消）——批量入口不做「跨到期日取消旧单」，见 §9 第 4 条同理。
