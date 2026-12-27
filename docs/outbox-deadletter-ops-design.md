# M110 Outbox 死信台账与一键收敛（设计）

> 状态：已实现（M110，2026-12-27），测试 9 例 / e2e 13 项 / 真机验收见 §11
> 关联：M108（缺口一键重推 DEAD 事件，只覆盖 `MATERIAL_ISSUED`）、M107（首个死信可观测入口）、M34/M35（Outbox 投递器与运维页雏形）
> 对标：SAP 的 IDoc 监控（WE02/WE05 + BD87 重处理）、Odoo 的 `ir.cron` 失败队列、用友/金蝶的「接口日志重发」

## 1. 问题

M108 把「重推死信」做成了 `MATERIAL_ISSUED` 专用的接口，理由是「先解决台账里那 7 行」。真机核实（`yichen_mes`，2026-12-27）后发现死信不止一类：

| topic | 状态 | 条数 | 典型原因 |
|---|---|---|---|
| `MATERIAL_ISSUED` | DEAD | 6 | ERP 库存不足：指定批次可用 0（数据问题） |
| `WO_COMPLETED` | DEAD | 2 | **未配置 `yichen.mes.erp.default-warehouse-id`**（配置问题） |
| `MATERIAL_RETURNED` | SENT | 19 | 今天正常，但没有重推入口 |
| `INSPECTION_DECIDED` | SENT | 1 | 同上 |

而既有的「事件投递」页（`views/system/Outbox.vue`，`/api/v1/execution/outbox`）只能**查 + 重置为 NEW**，五个缺口让好容易查出来的死信仍然收敛不了：

1. **列表没有单号列**：`OutboxEventView` 连 `docNo` 字段都没有（`OutboxOpsServiceImpl.toView` 没设），而关键字搜索**已经在按 `doc_no` LIKE**（`page()` 的 `keyword` 分支）——用户按单号搜到了，却看不到单号，不知道该处理哪张单。
2. **重投只改状态，不投递**：`retry` / `retryBatch` 走 `reset()`，把状态改 `NEW` 后等 5 秒一轮的 `@Scheduled`。页面提示「已重置为待投递」，用户不知道**到底推成功了没有**——M108 真机第一次验收就是栽在这（接口说清零、页面还是 7 行，坑 161）。
3. **没有汇总**：8 条死信分在 2 个主题，要一页页翻才知道「哪类问题多、最早挂了多久」。
4. **只能手工勾选**：`retryBatch` 要传 50 条以内的 `ids`，而「把所有 DEAD 都推一遍」这个最常见的运维动作没有入口。
5. **主题下拉写死三个常量**：`topicOptions = ['WO_COMPLETED','MATERIAL_ISSUED','MATERIAL_RETURNED']`，`INSPECTION_DECIDED` 根本选不出来（真机已有 1 条）。

第六个是配置层的：**`WO_COMPLETED` 的 2 条 DEAD 根因是配置缺失，而这个配置项在仓库里查不到**。`ErpIntegrationProperties` 有 4 个仓库/价格配置（`default-warehouse-id`、`default-issue-warehouse-id`、`default-spare-warehouse-id`、`default-inbound-price`），但 `application.yml` 只暴露了 `default-issue-warehouse-id` 一个占位符，另外三个只能靠「记得环境变量名」注入；`docs/DEPLOYMENT.md` 也没有它们。运维看着「未配置 default-warehouse-id」这句报错，无从下手。

## 2. 目标与非目标

**目标**

1. 死信**看得见**：列表带单号、顶部有按主题的汇总、主题下拉来自真实数据；
2. 死信**一键收敛**：按主题（或全部）把所有 `DEAD`（可选含 `FAILED`）重推一次，**同步投递一轮并返回回执**——推了几条、成功几条、还死几条、还在死的样本原因；
3. 配置**可发现**：4 个 ERP 仓库/价格配置项在 `application.yml` 里都有占位符，`docs/DEPLOYMENT.md` 有清单与各自影响的主题；
4. 把 M108 的特例收敛成通用能力：`MaterialCostGapService.repush` 内部改为调用新的通用重推，不再各写一套。

**非目标**

- 不改投递策略（退避、最大重试次数、调度间隔仍按 `yichen.mes.erp.max-retry/dispatch-interval-ms`）；
- 不做「编辑 payload 后重发」（改载荷等于改历史，应先修数据源再重投）；
- 不做事件重放/归档清理（历史事件保留，另立清理策略时再说）；
- 不动 CostGap 页的按钮与文案（它自动受益于 §4.4 的重构）。

## 3. 现状与依赖方向

```
yichen-mes-openapi  ──▶  yichen-mes-execution  ──▶  yichen-mes-base ──▶  framework ──▶ common
     OutboxDispatcher            OutboxOpsService
     (dispatchOnce)              (page/retry/retryBatch)
```

`OutboxDispatcher.dispatchOnce()`（返回本轮投递条数）在 **openapi** 模块；运维接口在 **execution** 模块。execution 不能反向依赖 openapi，所以「重推后立刻投递一轮」不能由 `OutboxOpsServiceImpl` 直接调 `dispatchOnce()`。

**方案：common 里放一个可选 SPI，openapi 实现，execution 通过 `ObjectProvider` 取。**

```java
// yichen-mes-common/src/main/java/com/yichen/mes/common/spi/OutboxDispatchTrigger.java
public interface OutboxDispatchTrigger {
    /** 同步触发一轮投递，返回本轮处理条数；实现方负责租户上下文的保存与恢复 */
    int triggerOnce();
}
```

- `OutboxDispatcher` 实现该接口（`triggerOnce()` 委托 `dispatchOnce()`，保留原方法名给既有调用方）；
- `OutboxOpsServiceImpl` 注入 `ObjectProvider<OutboxDispatchTrigger>`，`repush` 时 `getIfAvailable()`；
- 取不到实现（单体以外的最小装配、切片测试）就**只重置不投递**，回执里 `dispatched = -1` 表示「未触发投递」，与「触发了但一条没成功（0）」区分开。

为什么不用 `@Lazy` 直接依赖：execution 模块根本没有 openapi 的类，是**模块边界**问题不是循环依赖；为什么不用事件（`ApplicationEventPublisher`）：同步返回「投递了几条」是需求的硬要求，异步拿不到回执。

## 4. 接口设计

### 4.1 列表补单号

`OutboxEventView` 加 `private String docNo;`，`toView` 里 `view.setDocNo(event.getDocNo())`，详情与列表都带。列表在「主题」后加「单号」列（`min-width 170`，`show-overflow-tooltip`）。

### 4.2 汇总

```
GET /api/v1/execution/outbox/summary
→ {
    "total": { "dead": 8, "failed": 0, "pending": 0, "sent": 66 },
    "topics": [
      { "topic": "MATERIAL_ISSUED", "dead": 6, "failed": 0, "pending": 0, "sent": 31, "earliestDeadTime": "2026-12-16T14:22:01" },
      { "topic": "WO_COMPLETED",    "dead": 2, "failed": 0, "pending": 0, "sent": 15, "earliestDeadTime": "2026-12-17T09:41:12" }
    ]
  }
```

一条 `GROUP BY topic, send_status` 的 SQL 在 Java 侧透视成上面的形状；`topics` 同时充当**主题下拉的字典**（替代写死的常量）。

### 4.3 一键重推

```
POST /api/v1/execution/outbox/repush
body: { "topic": "WO_COMPLETED",   // 省略 = 全部主题
        "docNos": ["MB202612170003"],  // 可选：只推这些单号（M108 的按单号重推走这条）
        "includeFailed": false,    // true 时 FAILED 与 DEAD 一起推
        "limit": 50 }              // 上限 50，默认 50

→ {
    "matched": 2,          // 本轮实际取到并处理的事件数（≤ limit）
    "reset": 2,            // 实际重置为 NEW 的条数
    "dispatched": 2,       // 本轮投递处理条数（-1 = 未触发投递，见 §3）
    "stillDead": 0,        // 投递后仍是 DEAD 的条数（= 推了但对方仍拒）
    "stillFailed": 0,      // 投递后是 FAILED 的条数（可重试失败）
    "skipped": 0,          // 状态不允许（如中途被别的会话推成 SENT）而跳过
    "truncated": false,    // 命中数超过 limit（多取 1 条探测）
    "topics": ["WO_COMPLETED"],
    "samples": [ { "id": 2133509107261435905, "topic": "WO_COMPLETED", "docNo": "WO202612170002", "lastError": "..." } ]
  }
```

**事务边界**：`repush` 方法**不加** `@Transactional`。重置走 `retryBatch`（它自己 `@Transactional`），投递在事务外同步执行——两段必须分开，否则「投递失败」会把「已经重置为 NEW」一起回滚，而重置本身是应该留下的（下一轮调度器还要接着推）。同一条原则反过来也成立：不能把投递包在事务里持有连接 5 秒（`timeout-ms`）以上。

执行顺序（**必须按这个顺序**，否则回执数字对不上）：

1. 按 `topic`（可选）+ `docNos`（可选）+ `send_status in (DEAD[, FAILED])` 查出 id 列表，`ORDER BY id`，`limit+1` 条用来判断 `truncated`；
2. 逐条 `reset()`（只重置 `retryable` 的，其余 `skipped++`）——**复用 `OutboxOpsServiceImpl.retryBatch` 的判定，不另写一份**；
3. `trigger.invoke()` → `dispatched`；
4. 回查这批 id 的**现状**：`send_status='DEAD'` 计数 → `stillDead`、`'FAILED'` → `stillFailed`；取其中前 3 条组成 `samples`（带 `lastError`）。

第 4 步是关键：M108 的 `gapLinesAfter` 就是「回查业务结果」而不是「信任投递返回值」，实测抓到了「接口说清零、页面还是 7 行」（坑 161）。此处沿用同一原则，且**回查对象是事件本身**（比回查业务表更直接）。

### 4.4 M108 特例收敛

`MaterialCostGapService.repush` 改为：

```java
OutboxRepushResult r = deadLetterService.repush("MATERIAL_ISSUED", docNos, false, 50);
// 再把 r 映射回 CostGapRepushResult（eventsReset = r.reset，dispatched = r.dispatched，
// gapLinesAfter 仍由缺口台账现查，docsWithoutEvent 仍按「单号有事件但都 SENT」判定）
```

`CostGapRepushTest` 的 10 例是这次重构的安全网：返回字段语义不变、`docsWithoutEvent` 判定不变、`gapLinesAfter` 仍查台账 → 10 例必须原样全绿，不改一行断言。

## 5. 前端（`views/system/Outbox.vue`）

1. 顶部四张卡：**死信 N / 投递失败 N / 待投递 N / 已投递 N**（取 `summary.total`）；
2. 卡下按主题一行一行的汇总（主题名 + 死信数 + 失败数 + 最早死信时间），点某一行 = 把主题下拉设成它并刷新列表——比「先选下拉再查」少两次点击；
3. 工具栏：`[主题 动态下拉] [状态] [关键字] [查询] [重置] [一键重推死信（N）] [批量重投选中的（M）]`；
   - 「一键重推死信（N）」的 N 取当前主题筛选下的死信数（未选主题 = 全部死信数），为 0 时禁用；
   - confirm 文案要写清「会同步投递一轮，不等调度器」「ERP 写接口按幂等键幂等，不会重复扣库存」；
4. 结果条（`el-alert`）：`已重置 A 条，本轮投递 B 条，仍死信 C 条`；`dispatched = -1` 时提示「未触发投递（未装配投递器），请等调度器下一轮」；`samples` 逐条列出「单号 + 原因」；`truncated` 时提示缩小范围；
5. 列表加「单号」列；主题下拉改为 `summary.topics`（保留一个「全部主题」）；
6. 详情抽屉加「单号」一行。

不新增页面、不新增菜单、不新增权限码——沿用 `sys:outbox`（坑 62：已有页面就改对，不要新开一个）。

## 6. 配置可发现性

`application.yml` 的 `yichen.mes.erp` 下补齐四个占位符（与既有风格一致）：

```yaml
      default-warehouse-id: ${YICHEN_MES_ERP_IN_WAREHOUSE_ID:${YICHEN_MES_ERP_DEFAULT_WAREHOUSE_ID:}}
      default-issue-warehouse-id: ${YICHEN_MES_ERP_ISSUE_WAREHOUSE_ID:}
      default-spare-warehouse-id: ${YICHEN_MES_ERP_SPARE_WAREHOUSE_ID:}
      default-inbound-price: ${YICHEN_MES_ERP_INBOUND_PRICE:}
```

> 注意：`default-warehouse-id` 此前**没有**占位符，只能靠 Spring 的宽松绑定从环境变量猜名字注进来（`YICHEN_MES_ERP_DEFAULT_WAREHOUSE_ID` 能生效，但仓库里没有一处写着它）。本次统一命名并写进 yml；**占位符用嵌套默认值同时认旧名 `YICHEN_MES_ERP_DEFAULT_WAREHOUSE_ID`**，这样已经按旧名配置过的环境不会被这次改造弄挂（配置项的「改名」也要向后兼容，与坑 63 的「历史值要能重放」同一条原则）。

`docs/DEPLOYMENT.md` 补一张表：配置项 → 环境变量 → 影响哪个 topic → 缺失时的报错原文（`未配置 yichen.mes.erp.default-warehouse-id，无法入库` 这类必须在表里能查到）。

真机启动命令也要从 6 个变量扩到 7 个（加 `YICHEN_MES_ERP_IN_WAREHOUSE_ID`）——这正好是 `WO_COMPLETED` 那 2 条死信的修复动作。

## 7. 测试清单（`OutboxDeadLetterTest`，8 例）

| 用例 | 断言 |
|---|---|
| `summaryGroupsByTopic` | 造 2 主题 × (DEAD/FAILED/SENT) → `total` 与 `topics` 逐项对上，`earliestDeadTime` 取最早那条 |
| `repushAllTopicsResetsOnlyDead` | 不传 topic → 只重置 DEAD（FAILED 在 `includeFailed=false` 时不动），`reset = DEAD 数` |
| `repushWithTopicFiltersOthers` | 传 `WO_COMPLETED` → 别的主题的 DEAD 一条不动 |
| `repushTriggersDispatchOnce` | 测试替身（`@TestConfiguration` 的 `OutboxDispatchTrigger` 记录实现）被调用 **1** 次，`dispatched` 取返回值 |
| `repushWithoutTriggerReportsMinusOne` | 不装配替身 → `dispatched = -1`，事件仍是 `NEW` 且 `next_retry_at` 为空（调度器下一轮能取到，没被悄悄标 `SENT`） |
| `repushReportsStillDeadWithReason` | 替身把事件改回 DEAD 并写 `last_error` → `stillDead = N`，`samples` 带原因 |
| `repushIsIdempotent` | 连点两次：第二次 `matched = 0 / reset = 0` |
| `repushRespectsLimitAndTruncated` | 造 55 条 → `truncated = true`、`matched = 50`、`reset = 50` |

不用 Mockito（AGENTS 坑 26），用 `@TestConfiguration` 记录型替身（M108 的 `CostGapRepushTest` 同款）。另外：`CostGapRepushTest` 10 例 + `OutboxOpsTest` 既有例必须原样全绿（§4.4 的重构安全网）。

## 8. 真机验收

1. `application.yml` 补占位符 → 重打 jar；
2. 按 7 个环境变量重启 MES（新增 `YICHEN_MES_ERP_IN_WAREHOUSE_ID=2132785395342073858`，与领料仓同仓，成品入库仓暂用同一仓库）；
3. 打开「事件投递」页：四卡应为 `死信 8 / 失败 0 / 待投递 0 / 已投递 66`，按主题汇总两行（`MATERIAL_ISSUED 6`、`WO_COMPLETED 2`），列表能看到单号；
4. 选 `WO_COMPLETED` → 点「一键重推死信（2）」：期望 `reset = 2 / dispatched = 2 / stillDead = 0`，ERP 侧出现 `WO202612170002`、`WO202612170003` 的完工入库流水（`biz_type` 按 M106 的经验核对，不要假设）；
5. 选 `MATERIAL_ISSUED` → 一键重推（6）：期望 `stillDead = 6`，`samples` 显示「指定批次可用 0，其它批次尚有可用量」——**这就是「收敛不了要能说清为什么」的验收点**；
6. 再点一次 `WO_COMPLETED`：`matched = 0`（幂等）。

## 9. 已知不做

- **`MATERIAL_ISSUED` 那 6 条死信不会因为本期变绿**：根因是 ERP 侧领料批次的可用量为 0（M108 已记录）。本期只保证「一眼看出是这批数据的问题」，不在 ERP 造库存；
- **不做自动重推**：死信 причины 里有一半是数据问题，自动重推只会把日志刷满；
- **不做按单据反查全部事件**（一个单号跨主题追踪）：M106 的出入库对账看板已经覆盖了「按单看流水+事件」的主路径，本期不重复建。

## 10. 实施顺序

1. 迁移：无（本里程碑不改表结构；`doc_no` 列 M107 已有）；
2. `common` 加 SPI → `openapi` 实现 → `execution` 加 `summary` / `repush` + DTO；
3. `MaterialCostGapService.repush` 改为委托（§4.4），跑 `CostGapRepushTest` + `OutboxOpsTest` 回归；
4. 新测试类 `OutboxDeadLetterTest` 8 例 + 两条反向验证；
5. 前端「事件投递」页改造 + `npm run build`；
6. `application.yml` + `docs/DEPLOYMENT.md` 配置清单；
7. 真机验收（§8）+ 浏览器回归 `e2e/m110-outbox-deadletter.mjs`；
8. AGENTS.md 新增章节与坑、设计文档状态行更新 → 提交推送 → 查 CI。

## 11. 实测记录（2026-12-27，真机 `yichen_mes`，tenant 1）

### 11.1 上线前

`GET /v1/execution/outbox/summary`：`total = {dead: 8, failed: 0, pending: 0, sent: 66}`，四个主题：
`MATERIAL_ISSUED` dead 6 / sent 31、`WO_COMPLETED` dead 2 / sent 15、`MATERIAL_RETURNED` sent 19、`INSPECTION_DECIDED` sent 1。
最早死信 `2026-12-16T15:47:11`（MATERIAL_ISSUED，已挂 10 天）。

### 11.2 补齐配置后的一次收敛（证明「配置问题」这一类真能救活）

服务启动补上第 7 个变量 `YICHEN_MES_ERP_IN_WAREHOUSE_ID=2132785395342073858` 后，`POST /v1/execution/outbox/repush {}`：

| 字段 | 值 | 说明 |
|---|---|---|
| `matched` / `reset` | 8 / 8 | 8 条死信全部重置 |
| `dispatched` | **2** | `WO_COMPLETED` 两条真的入库成功 |
| `stillDead` / `stillFailed` | 0 / 6 | 6 条领料仍失败（数据问题） |
| `samples[0]` | `MB202612160007 / MATERIAL_ISSUED / ERP 业务错误：库存不足：可用 0，需要 20（同批次…请指定批次出库）` | 对方原文带出 |

收敛后 `summary`：`WO_COMPLETED` dead 0 / **sent 17**（原 15）、`MATERIAL_ISSUED` dead 6 / sent 31。**这 2 条在 M110 之前是「永远重推不掉」的**——因为缺的就是一个没人知道要配的变量。

### 11.3 e2e（`e2e/m110-outbox-deadletter.mjs`，13 项）

四卡数字、汇总表合计=卡片、最早死信显示「10 天前」、主题下拉能选到 `INSPECTION_DECIDED`（写死常量里没有，只能由 summary 带出）、明细表单号列有值、**DEAD 筛选后的明细总数（另一条 SQL）= 死信卡**、点汇总行按主题筛选、重推结果条「已重置 6 条，投递成功 0 条，仍失败 6 条」+ 样本带单号与原因、详情抽屉显示单号、零 pageerror / 零 code≠0。

反向验证：把死信卡写成 `{{ 0 }}` → 第 2、6 项（合计=卡片、明细总数=卡片）双双变红，其余仍绿。

### 11.4 实施中撞到的两件事（已写进 AGENTS 坑 165/166）

- `OutboxSummaryView` 的计数原本是 `long`，被项目全局的「Long → String」序列化策略输出成 `"8"`：前端 `if (!dead)` 判断得力于 `"0"` 是 truthy 而失效，`a + b` 还会变字符串拼接。计数改用 `int`（语义上本来就够），前端再补一层 `Number()` 归一化。
- 集成测试里 `list()` / `updateById()` 都被租户拦截器拼 `tenant_id`，用例没 `TenantContext.setTenantId(1L)` 时「造数看着成功、查询 0 条」，9 例全挂在「expected 2 but was 0」。**造数用 jdbc 直插 + 断言走 Mapper 的用例，必须先把租户上下文设好**。
