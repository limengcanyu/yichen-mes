# M32 安灯呼叫（Andon）设计

> 目标：让一线工人能**主动呼叫**（缺料 / 设备 / 质量 / 换型），并让车间和主管**知道谁在等、等了多久、谁去处理了**。
> 对标：SAP ME/DM 的 Andon、用友/金蝶 MES 的「安灯呼叫」；只做中小离散制造需要的「呼叫 → 响应 → 关闭 → 统计」四步，不做灯控硬件、不做推送网关。

## 1. 缺口（为什么现在做）

`wo_exception_event` 早就存在（V5），但它今天是一条**只由系统写入、没有任何人能看到**的暗线：

| 现状 | 证据 |
|------|------|
| 只有 3 个接口：建 / process / close | `ExceptionEventController` 三个方法，且**类上没有 `@PreAuthorize`** |
| 建单必须挂工单 | `ExceptionEventServiceImpl.open` 第一句 `if (event.getWorkOrderId() == null) throw 10001`；DDL 也是 `work_order_id BIGINT NOT NULL` |
| 只有系统会写 | 调用点全是自动链路：`WorkOrderServiceImpl`（缺料强制下达）、`BackflushServiceImpl`（缺料/倒冲失败）、采集网关（`DOWNTIME`） |
| 前端 0 处使用 | `api/execution.ts` 封装了 `create/process/close`，但全仓 `.vue` 里一次都没有调用；`Board.vue` 无异常区；PDA 无呼叫入口 |
| `ESCALATED` 是死状态 | `States.EXCEPTION_EVENT` 里有 `"ESCALATED" → Set.of()`，全仓无任何代码写入它 |
| 答不了「等了多久」 | 没有响应时间、响应人；只有 `closed_at`，连 MTTR 都要靠 `updated_time` 猜 |

后果：设备坏了、料没到、首件不合格，工人**只能离岗去找人**；主管看不到「哪个工位在等」，事后也无法回答「这个月缺料等了多少工单·多少小时」。这是车间落地时第一个被问的问题，也是 MES 目前唯一的「人的链路」空白。

## 2. 真机现状核对（2026-12-22）

- `wo_exception_event` 列：`id / tenant_id / doc_no / version / work_order_id / operation_task_id / equipment_id(V21) / type / description / resolution / closed_at / 审计 / deleted / remark / status`。**没有 station_id、没有 source、没有响应字段**。
- `type` 现有取值：`MATERIAL_SHORTAGE / BACKFLUSH_SHORTAGE / BACKFLUSH_FAILED / DOWNTIME / QUALITY_ISSUE / OTHER`。
- 状态机：`OPEN → PROCESSING → CLOSED`（`ESCALATED` 无出边）。
- 工单挂起联动：`ON_HOLD` 必须关联异常事件、`resume` 要求异常已 `CLOSED` —— **这条规则不动**。
- `OperationTask` 有 `workOrderId / operationId / seq / stationId / equipmentId`，PDA「待办」已经按工位取任务，**呼叫时能自动带出这三项**。
- 权限：`exe:workorder`（id 31）是工单管理的权限码，`MrpController` / `AtpController` 等计划类接口都复用它，不新增种子。

## 3. 决策

| # | 决策 | 理由 |
|---|------|------|
| D1 | **不建第二张表**，扩 `wo_exception_event` | 安灯呼叫与「缺料/停机」本质是同一个东西：现场发生的一件需要人处理的事。建 `mes_andon_call` 会让看板、工单挂起、OEE 停机各认一套数据（坑 78 精神） |
| D2 | 加 `source`（`AUTO` / `MANUAL`，默认 `AUTO`）区分机器产生与人工呼叫；**不新造一套 call_type** | 两套类型码必然漂移；看板按 `type` 统计即可 |
| D3 | `type` 增一个 `CHANGEOVER`（换型/换工装）；其余沿用既有值。人工呼叫允许的 4 类：`MATERIAL_SHORTAGE / DOWNTIME / QUALITY_ISSUE / CHANGEOVER`（外加 `OTHER`） | `BACKFLUSH_*` 只可能由系统产生，人工报无意义，服务端拒绝 |
| D4 | `work_order_id` 改为**可空**；新加 `station_id`；校验「`workOrderId` 与 `stationId` 至少一个」 | 换型、首件确认、来料异常可以发生在「没有在制工单」的工位；反过来系统自动事件仍然带工单 |
| D5 | 加 `responded_at` / `responded_by`，`process()` 时**只在首次**写入 | MTTA = `responded_at − created_time`；重复 process（换人接手）不能把首次响应时间冲掉 |
| D6 | **允许 `OPEN → CLOSED`**（补进状态机白名单） | 误报/自己就好了是常态，逼人先点「处理中」再关闭只是形式主义；`resolution` 照旧必填 |
| D7 | `ESCALATED` 启用：`OPEN → ESCALATED`（超时未响应）、`ESCALATED → PROCESSING / CLOSED` | 界面上「超时未响应」必须是持久状态，而不是前端每秒算一次（换个人打开看板结论要一致） |
| D8 | 超时阈值**按类型配置**，`yichen.mes.andon.sla-minutes.*`，默认 缺料 10 / 设备 5 / 质量 15 / 换型 20 / 其他 30；定时任务 60s 扫一次 | 缺料等 5 分钟和等料 30 分钟是两种事；配置化避免以后改代码 |
| D9 | 统计口径：MTTA 只算有 `responded_at` 的行，MTTR 只算已 `CLOSED` 的行，**都按 `created_time` 落在自然日** | 未响应的行算进平均会把 MTTA 稀释成假的 |
| D10 | **呼叫不自动挂起工单**，也不写 `dev_state_span`（采集口径） | 缺料呼叫 ≠ 停线；人工报设备故障若同时改设备状态，会和采集网关的停机区间**双计**，OEE 立刻错（M9-B 口径） |
| D11 | 管理端**新建 `/execution/andon` 页面**（未关闭呼叫 + 今日统计 + 按类型/工位分组），权限沿用 `exe:workorder`，**不新增权限种子** | 管理端没有任何异常页面可承载（`Board.vue` 是只读大屏）；不新增码就不必改角色授权（M25/M26 同口径） |
| D12 | 侧栏三处同批：`sys_permission` 不动、`router/index.ts` 加路由、`views/layout/Index.vue` 手写 `menus` 加一项 | 坑 49：只做前两处 = 页面可达但点不到 |
| D13 | 既有三个端点**补 `@PreAuthorize('exe:workorder')`**（类级） | 现在完全裸奔；补鉴权是同一次改动的最低价 |
| D14 | 不推 ERP、不出凭证、不动库存 | 异常事件是现场记录，不是账务事实 |

## 4. 数据落点（V41）

```sql
ALTER TABLE wo_exception_event ALTER COLUMN work_order_id DROP NOT NULL;
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS station_id BIGINT;
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS source VARCHAR(16) DEFAULT 'AUTO';
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS responded_at TIMESTAMP;
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS responded_by BIGINT;
ALTER TABLE wo_exception_event ADD COLUMN IF NOT EXISTS escalated_at TIMESTAMP;
CREATE INDEX IF NOT EXISTS idx_exception_station ON wo_exception_event (station_id);
CREATE INDEX IF NOT EXISTS idx_exception_status_created ON wo_exception_event (status, created_time);
```

- **零新表、零权限种子、零单据号**（沿用 `doc_no` 现有生成方式，不给安灯单独造号）。
- `status` 不新增值（仍是 OPEN/PROCESSING/ESCALATED/CLOSED），只补状态机白名单。
- 历史行：`source` 默认 `AUTO`（它们确实是系统产生的），无需回填。

## 5. 接口（全部在 `/api/v1/execution/exceptions`）

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `` | 建事件（既有）。改造：`workOrderId` 可为空、`stationId` 参与校验、`source` 服务端置 `MANUAL` 当无工单时；`type` 白名单校验 |
| POST | `/{id}/process` | 认领（既有）。改造：首次写 `responded_at/by`，允许从 `ESCALATED` 进入 |
| POST | `/{id}/close` | 关闭（既有）。改造：允许 `OPEN` 直达 |
| GET | `/andon` | **新**：`summary`（unresponded / processing / escalated / closedToday / overdue）、`open[]`（未关闭，按等待时长倒序，含 `waitedMinutes` / `overdue` / 工位名 / 工单号 / 工序名）、`byType[]`、`byStation[]`、`mttaMinutes` / `mttrMinutes`（今日）、`slaMinutes`（当前配置透出给前端显示） |

参数：`stationId`（可选，只看某工位）、`hours`（默认 24，返回 `open` 的范围不限、`closedToday` 固定今日）。

## 6. 前端

1. **PDA `/pda` 新增「呼叫」tab**：四个大按钮（缺料 / 设备故障 / 质量问题 / 换型）+ 备注；若当前有在制任务，自动带 `workOrderId / operationTaskId / stationId`（服务端也能从 `operationTaskId` 反查，前端只为显示）；下方列「我在等的呼叫」（本工位未关闭），可点「处理中 / 关闭（填结果）」。
2. **管理端新页 `/execution/andon`**：
   - 顶部 5 个统计卡：未响应 / 处理中 / 超时升级 / 今日已关闭 / 今日平均响应（MTTA）
   - 主表：未关闭呼叫（等待时长进度条 + 超时标红 + 类型 tag + 工位 / 工单 / 工序 + 呼叫时间）
   - 右侧：按类型、按工位两个小表（今日呼叫数 / 已关闭 / 平均响应）
   - 行内操作：处理中 / 关闭；自动刷新 30s（可关）
3. **大屏 `Board.vue` 加一块「安灯」**：未关闭呼叫按工位列出，超时标红闪烁；无数据时显示「车间正常」。
4. 侧栏「生产执行」下加「安灯看板」入口（坑 49 三处同批）。

## 7. 测试计划（14 例，`AndonCallTest`）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 工位呼叫（无工单） | 建成，`source=MANUAL`、`status=OPEN`、`stationId` 落库 |
| 2 | 工单呼叫（无工位） | 建成，`stationId` 为空 |
| 3 | 两者都空 | `10001` |
| 4 | 人工报 `BACKFLUSH_FAILED` | `10001`（只允许 5 个人工类型） |
| 5 | 工位不存在 / 工单不存在 | `10004`，且一行不落库 |
| 6 | `process` 首次 | `responded_at/by` 写入、`status=PROCESSING` |
| 7 | `process` 二次 | `responded_at` **不变**、状态不倒退 |
| 8 | `OPEN` 直接 `close` | 允许，`closed_at` 写入、`resolution` 必填 |
| 9 | 升级任务：超 SLA 的 `OPEN` | 置 `ESCALATED` + `escalated_at`；未超时的不动 |
| 10 | `ESCALATED` 后 `process` / `close` | 两条都能走通 |
| 11 | 看板 `open[]` 排序 | 等待最久的在前；超时的 `overdue=true` |
| 12 | 看板 `summary` | 未响应/处理中/升级/今日关闭计数与造数一致 |
| 13 | MTTA / MTTR | 只算已响应 / 已关闭；未响应的行不进分母 |
| 14 | `type` 未知值（如 `FOO`） | `10001` 并列出可选范围 |

回归：`WorkOrderFlowTest`（挂起必须关联异常、恢复要求已关闭）、`BackflushTest`（失败流水仍能落事件）、`CollectorSignalTest`（`DOWNTIME` 开/关不受影响）。

## 8. 自审

- **Q1 为什么不直接给 `wo_exception_event` 加页面，而叫「安灯」？** 是同一件事的现场名字。加页面不够——真正的缺口是「工人发不出呼叫」和「超时没人管」，所以改动必须包含 `work_order_id` 放开、`source`、响应字段、超时状态。
- **Q2 会不会与采集网关的停机双计？** 不会：D10 明确人工呼叫不写 `dev_state_span`；OEE 仍只认采集区间。人工呼叫只是「有人报了一声」，`DOWNTIME` 类型的自动事件仍是采集写的。
- **Q3 `OPEN → CLOSED` 放开会不会让 `ON_HOLD` 工单绕过守卫？** 不会：守卫要求的是「存在关联异常且已 CLOSED」，直接关也算关，语义正确。
- **Q4 超时升级靠定时任务，机器没开会怎样？** 只是不升级；看板的 `overdue` 由服务端按 `slaMinutes` 实时算，不依赖升级是否已写库（两者互补：`overdue` 给实时真相，`ESCALATED` 给持久留痕）。
- **Q5 为什么不给安灯单独的单号？** `doc_no` 已能容纳；再起一套 `AD` 号只是多一个要维护的唯一索引。
- **Q6 为什么 `responded_by` 用 `BaseEntity` 的 `updated_by` 不行？** 因为 process 之后还可能被改（关闭时 `updated_by` 变成关闭人），首次响应人必须独立落列。
- **Q7 看板 24 小时窗口够吗？** `open[]` 不限时间（挂着 3 天的呼叫更要看见），只有统计卡按今日。参数 `hours` 只作用于「已关闭」的统计展示。
- **Q8 会不会有人靠「关掉再看板就没了」逃避？** 关闭必须填 `resolution`，且 `closed_at` 留下；今日已关闭计数与 MTTR 会暴露。
- **Q9 PDA 没有当前任务时能呼叫吗？** 能，但要选工位（下拉），D4 的「至少一个」就是这么来的。

## 9. 明确不做

- 灯控硬件 / 音频播报 / 短信或 IM 推送（无通道，且不该把核心逻辑挂外部）
- 多级升级链（一级超时 → 班长 → 厂长），只做单次 `ESCALATED`
- 按班次/班组统计（没有班组主数据）
- 呼叫与工单状态自动联动（不自动挂起/恢复）
- 安灯原因与质量 NCR / 设备保养单自动互转
- 呼叫 SLA 的可视化配置页（先走配置文件）
- ERP 侧任何改动

## 10. 交付记录（M32，2026-12-22）

### 10.1 落地文件

| 层 | 文件 | 说明 |
|----|------|------|
| 迁移 | `V41__andon_call.sql` | `wo_exception_event` 放开 `work_order_id`、加 `station_id`/`source`/`responded_at`/`responded_by`/`escalated_at`，两个索引 + 列注释 |
| 实体 | `execution/entity/ExceptionEvent.java` | 5 个新字段 |
| 状态机 | `execution/statemachine/States.java` | `EXCEPTION_EVENT`：`OPEN→{PROCESSING,ESCALATED,CLOSED}`、`PROCESSING→{CLOSED}`、`ESCALATED→{PROCESSING,CLOSED}` |
| 支撑 | `execution/support/AndonTypes.java` | 人工 5 类 + `LABELS`（含 `BACKFLUSH_*`/`EQUIPMENT_DOWN` 历史值）+ `manualAllowed/manualRange` |
| 支撑 | `execution/support/AndonSla.java` | 五档 SLA（`@Value` 注入）+ `of()/snapshot()` |
| DTO | `execution/dto/AndonBoardView.java` | 7 个统计 + `open[]` + `byType[]` + `byStation[]` |
| 服务 | `ExceptionEventService(+Impl)` | `open` 校验「工单/工位至少一个」、`process` 首次写响应人、`close` 必填结果、`board()` 聚合 |
| 控制器 | `ExceptionEventController` | 类级 `@PreAuthorize("hasAuthority('exe:workorder')")`、`POST /exceptions`、`/{id}/process`、`/{id}/close`、`GET /andon` |
| 任务 | `execution/job/AndonEscalationJob.java` | 60s 扫超 SLA 的 `OPEN + MANUAL` → `ESCALATED` |
| 配置 | `application.yml` / `application-test.yml` | `yichen.mes.andon.sla-minutes.*` + 两个 delay（测试设 1 小时，用例自己调 `run()`） |
| 测试 | `AndonCallTest`（14 例）、`WorkOrderFlowTest`（同步 3 例） | 见 §7 |
| 前端 | `api/execution.ts`、`pda/Index.vue`、`execution/Andon.vue`、`report/Board.vue`、`router/index.ts`、`layout/Index.vue` | 呼叫 tab / 安灯看板 / 大屏面板 / 路由 / 侧栏（三处同批） |

### 10.2 实现期修正（与 §3 设计的差异）

1. **`process` 二次调用是幂等的，不是报错**：`States.assertTransition` 对 `from.equals(to)` 直接放行，因此「重复点处理中」不抛异常。用例改断言「不抛异常 + 状态仍 `PROCESSING` + `responded_at/by` 不被覆盖」，这正是想要的语义（谁先响应算谁的），测试随之从 13/14 变 14/14。
2. **看板与升级任务只认 `source = MANUAL`**：真机 32 条历史事件里 30 条是 AUTO（强行下达缺料、倒冲缺料/失败、完工未清缺口），从未关闭，第一版 `board()` 把它们一起算进「未响应/超时」，升级任务还把 30 条全扫成 `ESCALATED`——大屏会长期刷满红色垃圾行，「安灯」变成「系统自说自话」。修正：`board()` 两条查询与 `AndonEscalationJob` 全部加 `source = MANUAL`。AUTO 事件继续留在台账（工单详情里可见），但不进安灯口径。**这条是本轮最重要的产品判断**：安灯回答「有没有人在等」，AUTO 回答「系统发现了什么」。
3. **`OPEN` 可直接 `close`**（D6）导致 `WorkOrderFlowTest.holdResumeCycle` 的一条负例失效（原断言「异常未处理完不可直接关闭」）。属旧用例随语义变更同步，不是回归。

### 10.3 真机验收

- 迁移：`yichen_mes` Flyway 到 **V41**，自动执行成功。
- 接口口径（curl）：工位缺料呼叫 → `source=MANUAL / status=OPEN`；人工报 `BACKFLUSH_FAILED` → `10001` 并列出五类可选；`FOO` → `10001`；工位与工单都不传 → `10001`「安灯呼叫必须关联工单或工位（至少一个）」；`process` 成功写 `responded_at/by`。
- 回归前把被旧进程误升级的 30 条 AUTO 事件回滚为 `OPEN`、`escalated_at = null`（`UPDATE 30`）。
- 验收造数（6 条 MANUAL）已物理删除；结束时库内为 **AUTO 30 OPEN + 2 CLOSED、MANUAL 0 条**，`admin` 密码哈希已还原。

### 10.4 测试与浏览器回归

- `AndonCallTest` 14 例全绿；`WorkOrderFlowTest` 3 例、`BackflushTest` 5 例、`CollectorSignalTest` 11 例回归全绿。
- 浏览器回归 `yichen-drama/e2e/mes32-andon.mjs`（Playwright + Edge，MES 前端 **5174**）：**28 项断言全绿、0 pageerror、0 接口 code≠0**。覆盖登录 → 侧栏入口 → 造数 → 7 个统计卡 → 主表中文类型/工位名/等待时长 → 关闭必填结果 → 关闭后计数 +1 → 大屏安灯面板「车间正常」 → PDA 五个呼叫按钮 → 未选工位被拦 → 呼叫成功 → 处理中 → 关闭 → 列表回空。
- 回归抓到并修掉一个**与安灯无关的既有缺陷**：`userStore.setLogin` 里 `fetchMe()` 未 await，登录后若立刻刷新（或 `/me` 首请求失败），`permissionCodes` 为空 → 整个侧栏只剩「工作台」且永不恢复。改为 `setLogin` 返回 `fetchMe()` 的 Promise、登录页 `await` 后再跳转，并在布局挂载时「有 token 但权限为空」补拉一次。
