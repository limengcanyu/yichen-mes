# M38 设备保养计划与任务（预防性维护）设计

> 状态：设计待评审（未开发）
> 对标：SAP PM（Maintenance Plan / Maintenance Order）、Oracle EAM（PM Schedule / Work Order）、用友 U8 设备管理、金蝶 EAS 设备维护、Odoo Maintenance（preventive maintenance）
> 只对齐中小离散制造的核心：**计划 → 到期提醒 → 生成任务 → 开工（设备进保养态）→ 完成（回写计划）**，不做模板库、备件领用、工时与费用

---

## 1. 现状与缺口

M36-A/B 把「设备哪段时间算上班」做对了（工作日历 + 班次区间 + 例外），M37 又把目标与趋势补上。但整条设备链路里**没有任何「计划保养」的位置**：

| 已有 | 缺什么 | 后果 |
| --- | --- | --- |
| `dev_stop_reason` 种子里 `PM 计划保养`，`planned=TRUE` | **没有任何代码会产生 `reason_code='PM'` 的区间** | 这个原因码永远统计不到；OEE 里「计划停机」恒为 0，可用性的分母 = 全部班次时间，**保养时段被算成设备「空闲/未采集」**，看起来像设备利用率低 |
| 设备状态枚举里有 `MAINTENANCE` | 只有采集信号能写状态，**没有任何业务动作能把设备置为保养态** | 保养时设备仍在派工池里可排产（`ApsScheduleServiceImpl.BLOCKED_STATION` 认 `MAINTENANCE`，但永远不会命中） |
| 设备台账能看编码/日历/目标 | 看不到「这台设备下次该保养是哪天、有没有超期」 | 保养靠 Excel 或口头，超期无人知 |

**M38 要解决的唯一一件事**：让保养这件事在系统里有单据、有到期日、有状态，并且**在落到设备状态区间时被 OEE 正确识别为计划停机**。

---

## 2. 概念映射（对齐主流）

| 本设计 | SAP PM | Oracle EAM | Odoo Maintenance | 说明 |
| --- | --- | --- | --- | --- |
| 保养计划 `base_maint_plan` | Maintenance Item + Maintenance Plan（时间基） | PM Schedule | Preventive Maintenance（frequency） | 我们的计划 = 一台设备 + 一个周期天数 + 提前预警天数，**不建模板库** |
| 保养任务 `base_maint_task` | Maintenance Order（PM01 预防性 / PM03 维修） | Work Order | Maintenance Request → Order | 单号 `MT`，`OPEN → IN_PROGRESS → DONE / CANCELED` |
| 下次到期日 | Scheduling（Next Due） | Next Due Date | Next Expected Date | **派生值，不落库**：`(last_done_date ?: start_date) + cycle_days` |
| 到期看板 | Maintenance Plan Scheduling Overview | PM Schedule Workbench | — | 实时算，不预生成任务 |
| 计划停机区间 | Order 的「停机窗口」 | Shutdown | — | 落 `dev_state_span(state=MAINTENANCE, reason_code=PM, source=MAINT)` |
| 保养类型 | Order Type（PM01/PM03） | Work Order Type | corrective / preventive | `PREVENTIVE` / `CORRECTIVE` |

---

## 3. 设计决策

**D1 计划直接挂设备，不建「保养模板 / 任务清单库」。**
一台设备可有多个计划（如「日常保养 7 天」「换油 90 天」），计划本身写清名字与周期即可。模板库一建就要「适用范围 + 步骤项 + 版本」，而中小企业几十台设备，命名规范（「空压机-换油」）就够区分。SAP 的 Task List 属于 §8 不做。

**D2 到期日不落库，实时算。**
`nextDueDate = (lastDoneDate ?: startDate) + cycleDays`。不存列的理由：一旦存，就必须在「改周期 / 改生效日 / 补录完成」三处同步重算，漏一处就是「页面显示下月到期，实际已超期」；而这台设备数很少，Java 侧算 50 条 <1ms。**派生字段不落库，是避免双写不一致最省心的做法**（与 M40 的 `remainingQty` 口径同一个思路）。

**D3 不预生成任务，也不写调度任务。**
SAP 是后台 job 定期生成 call object。我们不这么做：预生成要处理「计划改周期后已生成的怎么办」「设备停用后堆积的任务」「一年没做堆 12 张」，而这些都是中小企业真实会遇到的状态。做法是**到期看板列出该做的 + 一键生成任务**，生成时才落库、才快照。

**D4 任务生成时快照 `due_date`，之后改计划不影响已生成任务。**
`base_maint_task.due_date` 是「这张任务是补哪一次到期」的事实记录。理由同 ERP 的「累计量 vs 冲减量」：事实不能随主数据漂移，否则历史任务说不出「当时是逾期多久做的」。任务上同时快照 `plan_name`（计划后来改名/删除，任务仍能自解释）。

**D5 开工把设备置 `MAINTENANCE`，并落 `reason_code='PM'` 的计划停机区间；完成时只还原「自己制造的那个状态」。**
- 开工：**两处都写**——① `EquipmentStatePort.applyState(eqId, "MAINTENANCE", now, "MAINT", "PM")` 落区间（`dev_state_span` 的唯一入口仍是 `StateSpanService.apply`，不另写一套区间逻辑）；② `base_equipment.status` 改成 `MAINTENANCE`，**必须用 `lambdaUpdate().set(status, ...).eq(id, ...)`，不能调 `EquipmentService.updateEquipment(entity)`**——那个方法是全量更新，会对 `calendar_id / oee_target / availability_target` 三列显式 `set(null)`（M37 坑 126），传个只带 status 的实体就会把设备日历和目标一起清空。
- 完成：仅当**设备当前 status 仍是 `MAINTENANCE`** 时才 ①`applyState(..., prevState ?: "RUNNING", now, "MAINT", null)` ②用 `lambdaUpdate` 把 `base_equipment.status` 还原成 `prevState ?: RUNNING`；若期间有人把设备改成 `DISABLED`/`DOWN`，**两处都不动**（下面 Q5 说明理由）。
- 价值：`dev_stop_reason.PM.planned=TRUE`，于是这段时长从 OEE 的「可用时间」里扣掉、**不计入停机损失**——这才让「计划保养」和「设备故障」在报表上分开。这是 M38 与 M35/M36 之间唯一的强关联点，测试里必须锁死（§7 第 15 例）。

**D6 计划的三种状态由日期算出来，不落库。**
`OVERDUE`（`nextDueDate < today`）、`DUE_SOON`（`today ≤ nextDueDate ≤ today + advanceDays`）、`OK`。`advanceDays` 是「提前几天进入即将到期」，默认 7。

**D7 完成任务必填 `result`（做了什么），并把计划 `last_done_date` 推到完成日。**
只有「来自计划」的任务才回写；手工建的临时维修（`plan_id` 为空）不动任何计划。回写用 `lambdaUpdate().set(...)` 显式赋值（不依赖 `updateById`，见坑 16）。

**D8 任务状态机：`OPEN → IN_PROGRESS → DONE`，`OPEN → CANCELED`。**
`IN_PROGRESS` **不允许取消**：取消意味着设备状态得有人负责还原，一个「取消」按钮还原不了「中间采集上报过 IDLE」的现实。要中止就走「完成」并在 `result` 写中止原因（SAP 里也是「技术完成」而不是删单）。`DONE` / `CANCELED` 是终态，任何再操作 → `30002`。

**D9 同一计划、同一次到期，最多一张未完成任务。**
靠**部分唯一索引** `(tenant_id, plan_id, due_date) WHERE status IN ('OPEN','IN_PROGRESS') AND deleted = FALSE`，不靠「先查后插」——并发下两个请求都会通过检查（坑 24/52 的同类）。取消或完成后可以再生成（那时索引不再拦）。

**D10 设备被删的计划静默：到期看板不显示，计划本身仍可查可改。**
判据只能是「设备已逻辑删除」——MES 的 `base_equipment.status` 是**运行态**（`RUNNING/IDLE/DOWN/MAINTENANCE`，由采集信号驱动），全库没有任何地方使用 `DISABLED`（查过 base/report 两个模块），拿它当「停用」判据等于写死一个不存在的状态。理由：设备都没了还天天提示「超期 30 天」只会训练用户忽略提醒。

**D11 权限码新增 `base:maint`，挂在「基础建模」下，角色 1 自动授权。**
种子写法沿用 V45 的**动态取号**（`(SELECT COALESCE(MAX(id),0) FROM sys_permission) + 1` + `WHERE NOT EXISTS (code=...)`），不写死 id（ERP 踩过的坑：写死号段撞号后静默 0 行）。

**D12 保养超期不自动开 `wo_exception_event`。**
异常事件的 `type` 是生产异常语义（缺料/倒冲失败/停机/质量），保养超期是计划维护语义；混进去会让安灯看板出现「没人知道怎么处理」的类型，而且异常关闭要写 `resolution`，保养超期「关闭」的含义其实是「做完了」，两套状态机会打架。第一期只做「到期看板 + 侧栏红点式标记」（红点留到 §8）。

---

## 4. 数据模型（迁移 `V49__equipment_maintenance.sql`）

```sql
-- 保养计划：一台设备可多个计划，周期天数 + 提前预警天数
CREATE TABLE IF NOT EXISTS base_maint_plan (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL,
    doc_no         VARCHAR(32),
    version        INT DEFAULT 0,
    status         VARCHAR(16) DEFAULT 'ENABLED',   -- ENABLED / DISABLED
    equipment_id   BIGINT NOT NULL,
    name           VARCHAR(64) NOT NULL,            -- 「空压机-换油」
    cycle_days     INT NOT NULL,                    -- 周期天数
    advance_days   INT DEFAULT 7,                   -- 提前几天算「即将到期」
    start_date     DATE NOT NULL,                   -- 计划生效日（从未完成过时用它推算首次到期）
    last_done_date DATE,                            -- 最近一次完成日（任务完成时回写）
    remark         VARCHAR(500),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    CONSTRAINT ck_maint_plan_cycle   CHECK (cycle_days >= 1),
    CONSTRAINT ck_maint_plan_advance CHECK (advance_days >= 0 AND advance_days <= cycle_days)
);
CREATE INDEX IF NOT EXISTS idx_maint_plan_eq ON base_maint_plan (tenant_id, equipment_id) WHERE deleted = FALSE;

-- 保养任务：可来自计划（plan_id 非空）或临时维修（plan_id 空）
CREATE TABLE IF NOT EXISTS base_maint_task (
    id            BIGINT PRIMARY KEY,
    tenant_id     BIGINT NOT NULL,
    doc_no        VARCHAR(32) NOT NULL,             -- MT + yyyyMMdd + 4 位
    version       INT DEFAULT 0,
    status        VARCHAR(16) NOT NULL DEFAULT 'OPEN', -- OPEN / IN_PROGRESS / DONE / CANCELED
    plan_id       BIGINT,                           -- 空 = 临时维修（不影响任何计划）
    plan_name     VARCHAR(64),                      -- 快照：计划改名/删除后任务仍自解释
    equipment_id  BIGINT NOT NULL,
    title         VARCHAR(128) NOT NULL,
    task_type     VARCHAR(16) NOT NULL DEFAULT 'PREVENTIVE', -- PREVENTIVE / CORRECTIVE
    due_date      DATE,                             -- 快照：本次补的是哪一次到期
    plan_date     DATE,                             -- 计划执行日（手工建时选，默认今天）
    prev_state    VARCHAR(16),                      -- 开工前的设备状态，完成时据此还原
    started_at    TIMESTAMP,
    finished_at   TIMESTAMP,
    result        VARCHAR(500),                     -- 完成说明（DONE 时必填）；执行人取审计 updated_by，不另存列
    remark        VARCHAR(500),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    CONSTRAINT ck_maint_task_type CHECK (task_type IN ('PREVENTIVE','CORRECTIVE'))
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_maint_task_open
    ON base_maint_task (tenant_id, plan_id, due_date)
    WHERE status IN ('OPEN','IN_PROGRESS') AND deleted = FALSE AND plan_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_maint_task_eq ON base_maint_task (tenant_id, equipment_id, plan_date DESC);

COMMENT ON TABLE base_maint_plan IS '设备保养计划（时间基预防性维护）：到期日由 start_date/last_done_date + cycle_days 派生，不落库';
COMMENT ON TABLE base_maint_task IS '设备保养任务：开工置设备 MAINTENANCE 并落 reason_code=PM 的计划停机区间';
COMMENT ON COLUMN base_maint_task.due_date IS '生成时快照的到期日（改计划周期不影响已生成任务）';
COMMENT ON COLUMN base_maint_task.prev_state IS '开工前设备状态，完成时只还原 MAINTENANCE→prev_state';

-- 权限：base:maint（动态取号，勿写死 id；NOT EXISTS 要带 deleted = FALSE，否则被旧删除行挡住会静默不插）
INSERT INTO sys_permission (id, name, code, type, parent_id, path, sort_no, status)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       '设备保养', 'base:maint', 'MENU',
       COALESCE((SELECT id FROM sys_permission WHERE code = 'base:manage' AND deleted = FALSE), 0),
       '/base/maint-plans', 60, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:maint' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id, created_time)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id, CURRENT_TIMESTAMP
FROM sys_permission p
WHERE p.code = 'base:maint' AND p.deleted = FALSE
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
```

**`dev_state_span.reason_code` 的注释要一起改**：V45 写的是「只有 DOWN 区间允许补」，M38 起 `MAINTENANCE` 区间也带原因（固定 `PM`）。迁移里加一句 `COMMENT ON COLUMN ... IS '停机原因编码：DOWN 区间人工补录；MAINTENANCE 区间固定 PM（计划保养）'`。

---

## 5. 后端清单

**模块归属与依赖方向**（关键）：
- 实体/服务/接口放 `yichen-mes-base`（设备主数据在 base，base 只依赖 common）。
- 写设备状态需要 `dev_state_span`，它在 `yichen-mes-collector`（collector → base 单向依赖）。所以**接口定在 base，实现落 collector**，与 M36-A 的 `CalendarSlotPort` 完全同款：
  - `base/service/EquipmentStatePort.java`（新）：`void applyState(Long equipmentId, String state, LocalDateTime at, String source, String reasonCode)`
  - `collector/service/impl/CollectorEquipmentStateAdapter.java`（新）：`implements EquipmentStatePort`，转调 `StateSpanService.apply(...)`
  - `StateSpanService.apply(...)` 加 5 参重载（`source` / `reasonCode`），旧 3 参委托为 `("SIGNAL", null)`；实现里把写死的 `source="SIGNAL"` 改成入参。**这是唯一一处改 collector 的既有代码**，回归必须覆盖 `CollectorPollTest` / `StateSpanTest`。

**实体与 Mapper**：`MaintPlan` / `MaintTask`（继承 `BaseEntity`，**建表列必须与实体字段一一对**，坑 15/60）＋ 两个 Mapper（`selectMaxDocNo` 用自定义 `@Select` 把 `deleted` 行也算进去，坑 17）。

**服务**
- `MaintPlanService`：`page`、`create`、`update`（周期/提前/状态/备注，可空字段显式清空，坑 16/126）、`delete`、`dueView(only)`。
  - `dueView`：一次查「ENABLED 计划 + 设备（非 DISABLED、未删）」→ Java 算 `nextDueDate / remainDays / dueState`，按 `remainDays` 升序，`only` 过滤。
  - 校验：`cycleDays >= 1`、`0 <= advanceDays <= cycleDays`、设备必须存在且未删、同设备同名的计划不允许重复（`10001`，防误建）。
- `MaintTaskService`：`page`（状态/设备/类型筛选）、`createManual`、`generateFromPlan(planId)`（幂等：已存在 OPEN/IN_PROGRESS 的同 `due_date` 任务 → 返回既有那张并标 `reused=true`，不新建）、`start`、`finish`、`cancel`。
  - **执行人取审计字段 `updatedBy`**（`MetaObjectHandler` 自动填），不另设 `executor_id` 列：多一个列就多一处「谁是真的执行人」的口径分歧。
  - `start`：仅 `OPEN`；快照 `prev_state = equipment.status`；`applyState(MAINTENANCE, now, "MAINT", "PM")`；任务 `IN_PROGRESS` + `started_at`。
  - `finish`：仅 `IN_PROGRESS`；`result` 必填；若设备当前 `MAINTENANCE` → 还原 `prev_state ?: RUNNING`；任务 `DONE` + `finished_at` + `executor_id`；有 `plan_id` 则 `last_done_date = finished_at.toLocalDate()`（`lambdaUpdate().set(...)`）。
  - `cancel`：仅 `OPEN`；置 `CANCELED`，不动设备、不动计划。
  - 并发：所有状态流转都用 `updateById` 并**检查返回行数**（0 行 → `30002 已被他人处理，请刷新`，坑 52）。

**DTO**：`MaintDueRow`（planId/equipmentCode/equipmentName/name/cycleDays/advanceDays/nextDueDate/remainDays/dueState）、`MaintTaskView`（任务 + equipmentCode/Name）。

**接口**（base 模块按现有约定不做方法级鉴权：权限码 `base:maint` 用于菜单与路由，与设备台账/日历/工位一致——base 不依赖 framework/spring-security）
| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/base/maint-plans` | 分页（equipmentId / status / keyword） |
| POST | `/api/v1/base/maint-plans` | 建计划 |
| PUT | `/api/v1/base/maint-plans/{id}` | 改计划（周期/提前/状态/备注） |
| DELETE | `/api/v1/base/maint-plans/{id}` | 逻辑删（已生成任务保留） |
| GET | `/api/v1/base/maint-plans/due?only=OVERDUE\|DUE_SOON` | 到期看板 |
| POST | `/api/v1/base/maint-plans/{id}/tasks` | 从计划生成任务（幂等，返回 `reused`） |
| GET | `/api/v1/base/maint-tasks` | 分页（status / equipmentId / taskType / 日期） |
| POST | `/api/v1/base/maint-tasks` | 手工建（临时维修，`plan_id` 空） |
| POST | `/api/v1/base/maint-tasks/{id}/start` | 开工（设备进保养态） |
| POST | `/api/v1/base/maint-tasks/{id}/finish` | 完成（`result` 必填，回写计划） |
| POST | `/api/v1/base/maint-tasks/{id}/cancel` | 取消（仅 OPEN） |

错误码复用：`10001` 参数、`10004` 不存在、`30002` 单据状态。新增 `30040 MAINT_PLAN_CONFLICT`（同设备同名计划已存在）？——**不新增**，直接用 `10001` + 明确消息，少一个码少一处文档。

---

## 6. 前端清单

- `views/base/MaintPlan.vue`（新）：两个 tab ——「计划列表」（设备/名称/周期/提前/最近完成/下次到期/剩余天数/状态/操作）＋「到期看板」（`OVERDUE` 红、`DUE_SOON` 橙、`OK` 灰；行内「生成任务」）。弹窗建/改计划（设备可搜、周期、提前天数、生效日、备注）。
- `views/base/MaintTask.vue`（新）：「任务列表」筛选状态/设备/类型；行操作按状态给（`OPEN` → 开工/取消，`IN_PROGRESS` → 完成）；完成弹窗填 `result`。
- `views/base/Equipment.vue`：**不改**（保养计划在独立页面，台账不塞聚合列，避免每行多一次查询）。
- `src/api/base.ts` 加 `maintPlanApi` / `maintTaskApi`。
- 路由 `base/maint-plans`、`base/maint-tasks`（`meta.permission: 'base:maint'`）。
- 侧栏「基础建模」下加两项：设备保养、保养任务（**侧栏在 `views/layout/Index.vue` 手写数组里，必须手动加**，坑 49）。

---

## 7. 测试清单（16 例）

`MaintPlanTest`（6）—— 集成，真实 PostgreSQL 18
1. `createAndListCalculatesDue`：`start_date=今天-25`、`cycle=30` → `nextDueDate=今天+5`、`remainDays=5`、`dueState=OK`（advance=7 时是 `DUE_SOON`——两个断言分开写清）。
2. `lastDoneDateWinsOverStartDate`：`start_date=今天-100`、`last_done_date=今天-2`、`cycle=30` → 下次到期 `今天+28`（证明优先用完成日）。
3. `dueStatesByDate`：造 3 条计划（昨天到期 / 3 天后到期 advance=7 / 下月到期）→ `OVERDUE / DUE_SOON / OK` 各一，且看板按 `remainDays` 升序。
4. `cycleMustBePositive`：`cycle_days=0` → `10001`（库里 CHECK 是兜底，服务层先拦）。
5. `advanceMustNotExceedCycle`：`cycle=7, advance=10` → `10001`。
6. `deletedEquipmentHiddenFromDue`：设备被逻辑删除 → 到期看板不返回该行，但 `GET /maint-plans` 仍能查到计划（设备缺失不能让计划消失）。

`MaintTaskTest`（10）
7. `generateSnapshotsDueDate`：从计划生成 → `due_date` = 计划当前到期日、`plan_name` 有值、`status=OPEN`、单号 `MT...`。
8. `generateTwiceReturnsSameTask`：同计划连点两次 → 第二次 `reused=true` 且**任务总数仍为 1**（部分唯一索引 + 服务层幂等双保险）。
9. `startSetsEquipmentMaintenance`：开工 → 设备 `status=MAINTENANCE`，且库里多一条 `dev_state_span(state=MAINTENANCE, source=MAINT, reason_code=PM, end_time IS NULL)`。
10. `finishRestoresPrevState`：开工（此前 RUNNING）→ 完成 → 设备回 `RUNNING`，区间 `end_time` 有值，`last_done_date` = 完成日。
11. `finishDoesNotOverrideManualChange`：开工后把设备改成 `DISABLED` → 完成 → 设备仍是 `DISABLED`（D5 的后半句）。
12. `finishRequiresResult`：空 `result` → `10001`。
13. `cancelOnlyOpen`：`IN_PROGRESS` 取消 → `30002`；`OPEN` 取消 → 成功且不动设备。
14. `cancelThenRegenerateAllowed`：取消后同一 `due_date` 再生成 → 新建成功（证明唯一索引只挡在途）。
15. `maintenanceCountsAsPlannedStop`：**跨模块一致性**——设备跑 2 小时 → 开工保养 1 小时 → 完成 → 查 `/report/equipment-oee` 同区间：`plannedStopMinutes >= 60`、`downMinutes` 不含这 60 分钟、`availability` 的分母里已扣除（锁死 D5 的价值点）。
16. `manualTaskDoesNotTouchPlan`：手工建（`plan_id` 空）→ 完成 → 所有计划 `last_done_date` 不变。

`CollectorPollTest` / `StateSpanTest` 加回归断言：`apply(3 参)` 行为不变（`source=SIGNAL`、`reason_code=null`）。

**前端/回归**（`e2e/mes38-maint.mjs`，脚本内断言不单独计数）：① 侧栏两项入口；② 建计划 → 列表显示下次到期与剩余天数；③ 到期看板 `OVERDUE` 行红色 + 「生成任务」；④ 任务开工 → 状态变「进行中」、设备台账状态变「维修」；⑤ 完成（填结果）→ 任务「已完成」、计划的「最近完成」变成今天；⑥ 无 `code≠0`、无 pageerror。

---

## 8. 自审

**Q1 为什么不预生成任务？**
预生成把「到期」这件可以随时重算的事变成了持久状态，随之而来全是补偿逻辑（改周期、停用设备、堆积、删计划）。中小企业设备几十台，到期看板实时算够用，且用户能一眼看到「该做的」；任务只在「决定要做」时才落库。SAP 用后台 job 是因为它有几千台设备与跨工厂排程需求。

**Q2 为什么 `nextDueDate` 不落库？**
派生值落库就要保证三处同步（改周期、改生效日、完成回写）。任何一处漏了，页面和事实就不一致，而且这种不一致「看起来完全正常」。不落库则永远自洽。代价是不能按到期日做 SQL 排序/分页——我们设备量小，Java 排序可接受。

**Q3 保养区间会不会把 OEE 算错？**
不会，链路是既有的：`dev_state_span(state=MAINTENANCE, reason_code=PM)` → `EquipmentLossCalculator` 按 `dev_stop_reason.planned` 把它归到「计划停机」→ 从可用时间扣除、不进停机损失。唯一前提是 `PM` 的存在与 `planned=TRUE`，V45 已灌。第 15 例就是把这个链路钉住。

**Q4 采集端同时在报状态会怎样？**
`apply` 的语义是「关旧开新」，谁后到谁生效。设备保养中若采集仍在上报 `IDLE`，区间会被切成 `MAINTENANCE → IDLE`，OEE 里那段就算空闲而非计划停机。这是真实世界的常态（保养时没断信号），本设计**不猜不补**：给运维的正确答案是「保养前把设备停机 / 拔信号」，在页面脚注写明。不做的：强行锁状态（会让采集数据失真，比算错一段 OEE 更糟）。

**Q5 完成时为什么只还原 `MAINTENANCE`？**
因为「自己制造的状态自己负责」。如果保养期间有人因为故障把设备置 `DOWN`，完成保养就把 `DOWN` 冲掉，等于掩盖了一条故障记录。判据：只还原「当前仍是 MAINTENANCE」的情况。

**Q6 为什么不允许 `IN_PROGRESS` 取消？**
取消的语义是「这件事不做了」，而开工已经改了设备状态与 OEE 区间；一个取消按钮无法决定「那段时间算不算保养」。要中止就完成并写原因，单据留痕、区间闭合，责任清楚（SAP 里也是技术完成 TECO，不删单）。

**Q7 部分唯一索引能挡住并发重复生成吗？**
能，因为冲突键是等值（`plan_id + due_date`），不是区间重叠。两个请求同时插入，一个会拿到 `DuplicateKeyException`——服务层捕获后转成「已存在任务」返回（与 D9 的幂等同一出口）。注意**不要**用「先查后插」当唯一防线（坑 52）。

**Q8 计划删了，已生成的任务怎么办？**
保留。任务上有 `plan_id`（可能指向已删计划）与 `plan_name` 快照，列表按 `equipment_id` 取设备名，不 JOIN 计划表，所以任务永远能显示。`GET /maint-tasks` 不因计划删除而报错。

**Q9 为什么同设备同名计划不允许重复？**
真实事故是「换油」建了两条（周期 30 与 90），到期看板同时提示，做一次只回写一条，另一条继续超期。用 `10001` 拦在入口，用户改个名就能建（「空压机-换油(季度)」）。

**Q10 为什么不做点检？**
点检是另一套数据形状：一张表头 + 多个检查项 + 每项「正常/异常 + 数值 + 上下限」，还要处理「NG 自动开异常」。塞进保养任务会让 `result` 变成一个自由文本的垃圾桶。留给 M39，那时可以直接复用本期的任务骨架（`IN_PROGRESS` 时挂检查项）。

---

## 9. 不做（本期明确排除）

- 点检表 / 检查项模板 / NG 自动开异常（M39）
- 备件领用与备件库存联动、保养成本、人工工时（要接 ERP 领料与成本，单独一期）
- 按累计运行小时 / 累计产量触发（counter-based plan）：`dev_state_span` 能算出累计运行时长，但要维护「计数器快照 + 重置」，先不做
- 周期性自动生成任务（调度 job）、邮件/企微/短信通知、侧栏红点未读计数
- 保养模板库 / 任务清单 / SOP 步骤、附件与图片
- 保养历史统计页（MTBF/MTTR）、设备台账的「保养计划数」聚合列
- 多级审批（保养任务不走 workflow）、保养计划导入导出

---

## 10. 交付记录

### 10.1 落地清单

| 层 | 文件 | 说明 |
|----|------|------|
| 迁移 | `V49__equipment_maintenance.sql` | `base_maint_plan` / `base_maint_task` 两表 + 部分唯一索引 `uk_maint_task_open` + 两个设备索引 + 改 `dev_state_span.reason_code` 注释 + 权限 `base:maint`（动态取号） |
| 实体 | `base/entity/MaintPlan.java`、`MaintTask.java` | 计划 5 个展示字段、任务 3 个展示字段（`@TableField(exist=false)`） |
| 口径 | `base/service/support/MaintDues.java` | **到期唯一出处**：`nextDue / remainDays / dueState`，页面与看板都调它 |
| SPI | `base/service/EquipmentStatePort.java` + `collector/service/impl/EquipmentStateAdapter.java` | base 写设备状态/区间的唯一出口（base 不依赖 collector） |
| 服务 | `base/service/impl/MaintPlanServiceImpl.java`、`MaintTaskServiceImpl.java` | 计划 CRUD + `dueView`；任务 `createManual / generateFromPlan / start / finish / cancel` |
| 接口 | `MaintPlanController`（`/base/maint-plans`，含 `GET /due`、`POST /{id}/tasks`）、`MaintTaskController`（`/base/maint-tasks`，含 `start/finish/cancel`） | finish body `{"result": …}` |
| 报表 | `report/service/EquipmentOeeCalculator.java`、`EquipmentLossCalculator.java` | 各补一个 `case "MAINTENANCE"`（否则落 `idle`） |
| 采集 | `collector/service/StateSpanService(+Impl)` | 3 参 `default` 委托 5 参，新增 `source/reasonCode` |
| 前端 | `views/base/MaintPlan.vue`（计划 + 到期看板两页签）、`views/base/MaintTask.vue`；`api/base.ts` 加两组 api；路由两条 + 侧栏两项 | 权限码 `base:maint` |

### 10.2 测试实跑

- `MaintPlanTest` **7 例**：周期/提前天数校验、同名计划拒绝、下次到期实时算（从未完成 / 已完成两种起点）、改周期立即生效、到期看板排序与 `only` 过滤、设备已删不进看板。
- `MaintTaskTest` **10 例**：生成任务快照 `due_date`/`plan_name`、同到期重复生成返回 `reused`、开工写 `MAINTENANCE` + `MAINT/PM` 区间、开工时 `prev_state` 快照、完成必填 `result`、完成还原状态并回写 `last_done_date`、进行中不允许取消、`OPEN` 取消后可重新生成、`maintenanceCountsAsPlannedStop`（保养进 OEE `plannedStop`，用**昨天**完整窗口，见 AGENTS 坑 130）。
- 合计 **17 例全绿**；**全量回归 74 类 571 例 0 失败**（13 批 × 6 类，批 2/5/11 因同机其他仓库清容器各重试一次后通过）；受影响既有类 `EquipmentOeeTest` / `EquipmentOeeShiftTest` / `EquipmentOeeTrendTest` / `EquipmentLossCalculatorTest` / `EquipmentLossShiftTest` / `CollectorPollTest` / `CollectorSignalTest` / `StopReasonTest` 全部通过。

### 10.3 真机验收（PG16 容器 `yichen-mes-postgres`，V49 自动迁移）

1. `POST /base/maint-plans`（EQ-M9A，周期 30、提前 7、生效日 2026-11-01）→ 列表 `nextDueDate=2026-12-01`、`remainDays=-22`、`dueState=OVERDUE`。
2. `POST /{id}/tasks` → `MT202612230001`；再点一次 → `reused=true`，未产生第二张。
3. `start` → 设备台账 `MAINTENANCE`，`dev_state_span` 开区间 `state=MAINTENANCE, source=MAINT, reason_code=PM`；此时 `cancel` 返回 `30003`、空 `result` 的 `finish` 返回 `10001`。
4. `finish` → 设备回 `RUNNING`（新区间 `source=MAINT`，原保养区间闭合），计划 `lastDoneDate=2026-12-23`、`nextDueDate=2027-01-22`、`remainDays=30`、`dueState=OK`。

### 10.4 浏览器回归

`yichen-drama/e2e/mes38-maint.mjs` **30 项断言全过**（0 pageerror / 0 `code≠0`）：侧栏两个入口 → 新建超期计划（红字「超期 N 天」）→ 到期看板生成任务（含幂等提示）→ 开工确认「算计划停机」→ 设备台账「维修（MAINTENANCE）」→ 空说明被拦 → 完成后任务「已完成」、设备「运行（RUNNING）」、计划「最近完成=今天」「正常」→ 看板该行由「已超期」变「正常」。截图 `mes38-00` ~ `mes38-12`。

### 10.5 已知限制（本期不做，见 §9）

- 保养超期**不**自动开 `wo_exception_event`；侧栏无红点计数。
- 采集端同时上报状态会覆盖 `MAINTENANCE` 区间（不锁状态，靠 `reason_code=PM` 留痕）。
- 保养只按「日历天数」触发，不支持按累计运行小时/产量触发。
- 没有点检表、备件领用、附件、MTBF/MTTR 统计与通知。
