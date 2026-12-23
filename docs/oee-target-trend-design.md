# 设备 OEE 目标与趋势（M37）设计

> 目标：让 M36-B 修正过的班次口径 OEE 变成「能判断好坏、能看趋势」的管理指标。
> 本文只覆盖设备维度的目标值与逐日趋势，不含全厂合并趋势、不含周/月聚合、不含推送预警。

## 1. 现状与缺口

### 1.1 现在能看什么（M36-B 之后）

| 能力 | 实现 | 局限 |
|------|------|------|
| 单区间设备 OEE（A/P/Q/OEE/TEEP + 装备装载） | `ReportService.equipmentOee(from, to, equipmentId)`，`EquipmentOeeCalculator`，日历走 `EQUIPMENT → DEFAULT → FALLBACK` | 只能看「一段时间的汇总数字」，一个比率孤立存在，无从判断高低 |
| 损失瀑布 17 行 + 停机原因帕累托 | `ReportService.equipmentLoss(...)`，`EquipmentLossCalculator` | 同上：一次只能看一个区间 |
| 工作日历（一天多班次 + 日期例外） | `base_calendar` / `base_calendar_shift` / `base_calendar_exception`，`CalendarSlotPort.slots(spec, from, to)` | 已被 OEE 用上，但没有「按天拆」的消费方 |
| 设备台账 | `views/base/Equipment.vue`（M36-B 新建，可绑日历） | 设备只能绑日历，没有目标值 |

### 1.2 缺口

1. **没有目标**：OEE 显示 62.4%，用户接着一定问「这算好还是差」。没有目标值，这个数字只能靠经验判断，而 M36-B 已经证明「凭直觉算产能」正是这套报表之前最大的问题。
2. **没有趋势**：三班制工厂最关心的是「这周比上周好没好」。现在只能反复改日期范围、抄数字、自己记。
3. **没有达标口径**：即使给了目标，也需要一个明确的「达标天数 / 有效天数」，否则「平均 63% 但一半天数低于 50%」这种情况会被平均数盖掉。
4. **日历没被按天消费**：`CalendarSlotPort` 已能切任意区间，但没人用它算「今天这个日历到底开多少分钟」，趋势页天然是第一消费方。

## 2. 设计决策

### D1 目标值放设备主数据，不建参数表（V48）

`base_equipment` 加两列：

```sql
ALTER TABLE base_equipment ADD COLUMN oee_target           DECIMAL(5,2);
ALTER TABLE base_equipment ADD COLUMN availability_target  DECIMAL(5,2);
-- CHECK (oee_target IS NULL OR (oee_target > 0 AND oee_target <= 100))，可空性同 availability_target
```

- 语义：`NULL` = 不设目标（页面提示「未设目标」，不给默认值，见 D13）。
- 为什么不建 `base_equipment_target` 表：目标就是设备的一个属性，一设备一组值，没有生效区间、没有多版本需求（见 D2）。建表会带来第二个页面 + 第二套权限 + 一次 join，收益不足。这与「不追配置化」一致。
- 为什么只有 OEE 与可用性两个目标：可用性是设备侧最能动的因子（换型、点检、保养），OEE 是复合结果。性能/质量的目标在中小企业里几乎都靠「产量计划 + 质量目标」表达，再挂两个字段只会让人不知道看哪个。要加时按 D1 同款加列即可。

### D2 目标是「当前设置」，不做变更历史

趋势线画的是「按今天的目标看历史」。改了目标，历史达标判定会跟着变。

- 不存快照的理由：一个目标快照表意味着「每次改目标都要写一行」，而目标一年改不到两次；真正需要审计的场景是「为什么这个月目标从 85 降到 75」，那属于绩效谈判，不属于系统事实。
- 页面必须写清：目标线脚注「目标值为当前设备设置，历史区间同样按当前目标判定」。这句话不写，用户改完目标再来对账就会以为系统改了历史数据。
- 与既有的同类否决一致：客户额度变更历史、价格表版本历史都没做，理由相同。

### D3 逐日趋势的窗口与日历

每天一个点，窗口固定为 `[d 00:00, d+1 00:00)`（不随班次起止移动）：

- 这样「12-15」这一天在任何设备上都是同一个日历日，跨设备、跨页面可对齐。
- 日历分钟仍走 `CalendarSlotPort.slots(spec, from, to)`：整天窗口里跨夜班次的首尾会自然相抵（凌晨段属于前一天班次、夜里段属于当天班次），所以**单日整天窗口不会踩坑 124 那个「单日窗口少算跨夜补偿」的雷**——那条坑的前提是「窗口从班次起点开始切」，这里窗口是自然日边界。
- 未来时间收口沿用 M36-B：`effectiveTo = min(d+1 00:00, now)`，今天这一天的点是「到今天此刻为止」，页面对今天这一行加「进行中」标记，且**不参与达标判定**（见 D5）。

### D4 趋势点必须等于「OEE 页同设备同日」的结果

这是本设计最重要的一致性约束，用集成测试锁死（`trendPointMatchesOeeReport`）：

```
GET /report/equipment-oee-trend?from=D&to=D&equipmentId=E 的 points[0].oee
  == GET /report/equipment-oee?from=D&to=D&equipmentId=E 的 rows[0].oee
```

实现上直接复用 `EquipmentOeeCalculator.compute(...)`，把当天切出来的 spans / outputs / intervals 传进去，`equipmentCount` 传 1。**不允许为趋势另写一套比率算法**——两套算法迟早给出两个数，用户看到两个页面两个数字先怀疑系统坏了（同坑 62 的判据）。

### D5 无效日返回 `null` 点，且不进达标率

一天可能以三种方式「无效」：

| 情形 | 判定 | 页面 | 达标率 |
|------|------|------|--------|
| 非工作日（日历分钟 = 0） | `calendarMinutes == 0` | 灰点 + 「休」 | 不计入分母 |
| 没有采集（当天无 `dev_state_span`） | `collected == false` | 空心点 + 「未采集」 | 不计入分母 |
| 有采集但分母为 0 | `plannedProductionMinutes == 0` | 同上 | 不计入分母 |
| 今天（进行中，且未到 24:00） | `date == today` | 「进行中」标记 | 不计入分母 |

三类都不算「不达标」。反面做法（把非工作日当 0% 算进去）会让一个正常双休的工厂永远不可能达标，这正是 M36-B 修分母的同一个问题的翻版。

`points[].valid` 是单一布尔，同时给出 `holiday` / `collected` / `inProgress` 三个细分标志，前端据细分标志决定文案，不靠 `valid==false` 猜原因。

### D6 达标率 = 达标天数 / 有效天数

- `targetDays`：`valid && oee >= oeeTarget` 的天数。
- `validDays`：`valid` 的天数。
- `achievementRate` = `targetDays / validDays`，`validDays == 0` 时返回 `null`（不是 0）。
- 未设 `oeeTarget` 时 `targetDays` / `achievementRate` 都为 `null`，页面不显示达标卡片，只显示区间值。
- 为什么按天而不是按分钟：目标是「日常运营水平」，一天里好坏参半应该算「这一天没达标」，用分钟加权会把「半天开满半天停机」平成一个漂亮的数。

### D7 每个点都返回可加量，比率一律派生

`points[]` 里同时给出「可加量」与「派生比率」：

```
可加量：calendarMinutes, plannedProductionMinutes, runMinutes, downMinutes, idleMinutes,
        idealMinutes(BigDecimal), goodQty, scrapQty
派生  ：availability, performance, quality, oee
```

原因是**比率不可加**：三天 OEE 分别是 60% / 70% / 80%，区间 OEE 不是 70%。区间值必须回到可加量重算：

```
A = Σrun / ΣplannedProduction
P = min(1, Σideal / Σrun)
Q = Σgood / (Σgood + Σscrap)
OEE = A × P × Q
```

注意本项目的 OEE **不是时间基**（不是 `Σ良品分钟 / Σ日历分钟`），而是 ISO 22400 的三率相乘，所以可加量里必须有 `idealMinutes`（标准工时合计）——只给良品分钟和日历分钟是算不出 OEE 的。第一版设计就是在这里写错过一次。

- 区间汇总（`summary`）同样用上面这套公式作用于「全部有效日的可加量」，并**与 `/report/equipment-oee` 同区间的 summary 逐字段对齐**（测试 `summaryMatchesOeeReport` 锁死）——两条路径共用 `EquipmentOeeCalculator.ratios(...)` 这一个公式实现，不各写一份。
- 点里存全部可加量，是为了「将来加周/月聚合时不用改接口」：届时只做「按 ISO 周对可加量求和、再套同一公式」。
- 约定写进代码注释：**任何聚合只能对可加量求和，禁止对比率字段求平均。**

### D8 只做单设备趋势，不做全厂合并趋势

- `equipmentId` 必填。页面设备下拉默认取列表第一台，用户自己切。
- 不做的理由：全厂 OEE 的合并口径本身就有争议（按分钟加权？按设备平均？含不含未绑日历的设备？），而 M36-B 的 `/report/equipment-oee` 已经给了「全厂汇总 + 逐设备明细」，把全厂数字放在那里就够了。趋势页的定位是「盯一台设备（或一条线的关键设备）这一周怎么样」。
- 若将来要做「一条产线的趋势」，正确做法是按产线的日历（M36-A 已支持产线绑日历）+ 产线内设备加权，属于另一个设计，不在 M37 里顺手加。

### D9 粒度只做「日」，范围默认 14 天、上限 92 天

- 默认 14 天（两个自然周，够看出周内节律），上限 92 天（一个季度）。
- 超出上限报 `10001 查询区间不能超过 92 天`；起止反了就交换（沿用 `equipmentOee` 的既有行为，别在这里独树一帜）。
- 不做周/月聚合：一周聚合必须先解决「周从周一还是周日算」「跨月的周怎么归月」，而日曲线 + 前端缩放已经能满足「这周比上周好不好」。等真有人抱怨点太密再加。

### D10 取数不 N+1：一次查整段，Java 侧按天分桶

```
1 条  repository.equipmentSpans(tenantId, from, effectiveTo, equipmentId)   -- 整段
1 条  repository.equipmentOutput(tenantId, from, to)                        -- 整段
1 条  calendarService.specs(List.of(equipmentId))  +  CalendarSlotPort.slots(...)  -- 整段
```

然后一次遍历把 spans / outputs 按 `start.toLocalDate()` 分桶（跨天的 span 按天切，与计算器内部同款逻辑，抽一个私有 `splitByDay` 复用），再对每天调一次 `compute`。

- 数据量：92 天 × 单设备（约 20 span/天）= 2 千行，可忽略。**即使 10 台设备一起查也只有 2 万行**，不做「每天一条 SQL」的分页式取数。
- 注意跨天 span：`start` 在 D、`end` 在 D+1 的区间要切成两段分别落桶，否则每天的分母对不上（M36-B 已把这段逻辑写在计算器里，这里抽出来共用，避免两份）。

### D11 复用 `report:analysis` 权限，不新增权限码

新接口与新页面都用 `report:analysis`。理由：这是报表模块内部的第二个视图，不是新业务能力；新增权限码要动 `sys_permission` 种子 + 角色授权 + 前端路由 + 手写侧栏（坑 48/49），而收益只是「能单独关掉一张图」。

- 路由 `report/oee-trend`，`meta.permission: 'report:analysis'`。
- 侧栏「报表分析」下加「OEE 趋势」一项（`views/layout/Index.vue` 手写 `menus`，坑 49 的三处里真正要改的是这两处 + 路由）。

### D12 前端：折线四比率 + 目标 MarkLine + 明细表

- 图表：`/utils/echarts` 已按需注册 `LineChart` + `MarkLineComponent`，直接可用。
  - 四条折线：OEE / 可用性 / 性能 / 质量（0–100%，`yAxis.max=100`）。
  - OEE 目标画 `markLine`（虚线 + 右侧标注「目标 85%」），可用性目标同理（第二张图或同图第二 markLine，实现取「同图两条虚线，颜色分别对应 OEE 与可用性」）。
  - 无效日 `value: null`，echarts 自动断线（**不补 0**，补 0 等于把休息日画成 0% 的塌陷）。
  - tooltip 显示当天全部可加量（日历/运行/净运行/良品分钟/产量），这样用户不用开表格也能看「为什么这天掉了」。
- 表格：日期 / 状态（休·未采集·进行中）/ 日历分钟 / 运行 / 净运行 / A / P / Q / OEE / 产量 / 达标。低于目标的行加浅红底（`row-class-name`），无效行灰字。
- 顶部卡片：区间 OEE、区间可用性、达标天数 `x/y`、达标率；未设目标时第四张卡显示「未设目标 · 去设置」链接到设备台账。
- 页面脚注：目标为当前设置；非工作日与未采集日不计入达标率；今天进行中不参与判定（D2 + D5）。

### D13 未设目标时不画目标线、不给默认值

给 85% 这种「行业惯例」当默认值是危险的：默认值会变成隐性口径，用户没设过目标却看到「不达标」，反过来质疑系统。正确做法是显式「未设目标」+ 一个明确入口（设备台账编辑弹窗里的两个数字框）。

## 3. 迁移（V48）

```sql
-- V48__equipment_oee_target.sql
ALTER TABLE base_equipment ADD COLUMN IF NOT EXISTS oee_target DECIMAL(5,2);
ALTER TABLE base_equipment ADD COLUMN IF NOT EXISTS availability_target DECIMAL(5,2);
COMMENT ON COLUMN base_equipment.oee_target IS 'OEE 目标（百分比，NULL=未设目标）';
COMMENT ON COLUMN base_equipment.availability_target IS '可用性目标（百分比，NULL=未设目标）';
ALTER TABLE base_equipment
    ADD CONSTRAINT ck_equipment_oee_target CHECK (oee_target IS NULL OR (oee_target > 0 AND oee_target <= 100)),
    ADD CONSTRAINT ck_equipment_avail_target CHECK (availability_target IS NULL OR (availability_target > 0 AND availability_target <= 100));
```

不灌数据。真机现有 1 台设备（`EQ-M9A`）保持未设目标，验收时手工设置再清回。

## 4. 后端清单

| 文件 | 改动 |
|------|------|
| `db/migration/V48__equipment_oee_target.sql` | 新建（见 §3） |
| `base/entity/Equipment.java` | 加 `oeeTarget`、`availabilityTarget`（`BigDecimal`） |
| `base/dto/EquipmentRequest.java`（或等价入参） | 加两个字段 + `@DecimalMin/@DecimalMax` 校验（0 排除、≤100） |
| `base/service/impl/EquipmentServiceImpl.java` | `create/update` 落两个字段；**清空要显式 `lambdaUpdate().set(col, null)`**（坑 16 第 N 次） |
| `base/controller/EquipmentController.java` | 无需改（沿用 update） |
| `report/dto/EquipmentOeeTrendPoint.java` | 新建：`date, valid, holiday, collected, inProgress, calendarMinutes, plannedProductionMinutes, runMinutes, netRunMinutes, goodMinutes, plannedQty, goodQty, scrapQty, availability, performance, quality, oee, metTarget` |
| `report/dto/EquipmentOeeTrendResult.java` | 新建：`equipmentId/code/name, calendarSource, oeeTarget, availabilityTarget, from, to, summary, points, note` |
| `report/service/EquipmentOeeTrendService.java` | 新建：`trend(from, to, equipmentId)`，D10 的取数与分桶 + D4 的逐日 `compute` |
| `report/service/ReportService.java` | 加 `equipmentOeeTrend(from, to, equipmentId)` 薄委托（沿用现有 Controller 注入方式，不新开 Controller） |
| `report/controller/ReportController.java` | 加 `GET /report/equipment-oee-trend`（`@RequestParam` from/to/equipmentId，equipmentId 必填） |
| `report/repository/ReportRepository.java` | 复用 `equipmentSpans` / `equipmentOutput` / `equipmentRefs`，**不加新 SQL** |

`summary` 直接用 `equipmentOee(from, to, equipmentId)` 的 `summary`（D7 单一真值源）。

## 5. 前端清单

| 文件 | 改动 |
|------|------|
| `src/api/report.ts` | 加 `equipmentOeeTrend(params)` |
| `src/views/report/OeeTrend.vue` | 新建：筛选（设备下拉必选 / 日期范围默认 14 天 / 快捷 7·14·30 天）+ 四张卡 + 折线图 + 明细表 + 脚注 |
| `src/router/index.ts` | 加 `report/oee-trend`，`meta.permission: 'report:analysis'` |
| `src/views/layout/Index.vue` | 侧栏「报表分析」下加「OEE 趋势」 |
| `src/views/base/Equipment.vue` | 编辑弹窗加「OEE 目标 / 可用性目标」两个 `el-input-number`（`precision=2`、`min=0.01`、`max=100`、可清空） |

## 6. 测试清单（16 例）

### `EquipmentOeeTrendTest`（集成，13 例）

基类 `PostgresIntegrationTest`；造数复用 `EquipmentOeeShiftTest` 的 helper（`insertCalendar` / `insertShift` / `insertEquipment` / `insertSpan` / `insertOutput`）。**必须用过去日期**（`to` 会被 now 收口）。

1. `sevenDaysAllCollected`：7 天三班制、每天 720 分钟全 RUN，返回 7 个有效点、`validDays=7`、每天 `calendarMinutes=720`、OEE=100。
2. `pointMatchesOeeReport`：**D4 一致性**——单日趋势点（A/P/Q/OEE 四个值）与 `/report/equipment-oee` 同设备同日逐字段相等。
3. `holidayMarkedInvalid`：`work_days=1111100` 的日历里，周末两天 `valid=false, holiday=true, calendarMinutes=0`，且不进 `validDays`。
4. `noCollectionMarkedInvalid`：某天故意不插 span → `collected=false`，不进 `validDays`。
5. `todayInProgressExcluded`：`to = 今天` 且今天只有半天数据 → 今天那个点 `inProgress=true`，不进 `validDays`，但可加量照常返回。
6. `achievementRateByDay`：设目标 85%，造 3 天 90% + 2 天 60% + 2 天休息 → `targetDays=3, validDays=5, achievementRate=60`。
7. `noTargetGivesNull`：不设目标 → `oeeTarget=null, targetDays=null, achievementRate=null`，点里 `metTarget=null`。
8. `rangeOver92DaysRejected`：`from/to` 跨 93 天 → `10001`，消息含「92」。
9. `crossDaySpanSplit`：一段 20:00→次日 04:00 的 RUN 区间，两天各算各的（前一天 240 分钟、后一天 240 分钟），总和等于区间总长。
10. `fallbackCalendarUsed`：设备不绑日历 → `calendarSource=DEFAULT/FALLBACK`，且 7 天日历分钟等于兜底日历（`1111100/08:00/480` → 工作日 480/天）。
11. `summaryMatchesOeeReport`：同区间 `summary` 的 A/P/Q/OEE 与 `/report/equipment-oee` summary 逐字段相等（区间口径不由前端或趋势页另算）。
12. `summaryQualityWeighted`：质量比率按可加量加权（一天 100 件全合格 + 一天 10 件 5 报废 ≠ 两次质量率的算术平均）。
13. `equipmentRequired`：`equipmentId` 缺失 → `10001`「请先选择设备」（区间 92 天的校验在海量设备场景没有意义，必须先定设备）。

### `EquipmentTargetTest`（集成，3 例）

14. `targetSavedAndCleared`：设 85%，读回 85；置 null 后读回 null（坑 16：清空要显式 set）。
15. `targetOutOfRangeRejected`：110 → `10001`；0 → `10001`。
16. `pointMetTargetReflectsCurrentTarget`：同一批数据，目标 40% 时 `metTarget=true`，改成 60% 后同一天 `metTarget=false`（锁死 D2 的「按当前目标判定历史」）；**造数必须整行提交**（`getById` → 改目标 → `updateEquipment`），只带 `id + oeeTarget` 的裸实体会把 `calendar_id` 一起清空（坑 126）。

### 前端/回归（脚本内断言，不单独计数）

浏览器回归 `yichen-drama/e2e/mes37-oee-trend.mjs`：
① 侧栏有「OEE 趋势」入口；② 进页面默认加载 14 天、有折线和目标虚线；③ 无效日表格显示「休」/「未采集」；④ 未设目标时显示「未设目标」且无目标线；⑤ 设目标后重载出现 `markLine` 与达标卡片；⑥ 设备台账弹窗能保存并清空目标；⑦ 无 `code != 0`、无 pageerror。

## 7. 自审

**Q1 为什么不直接对日 OEE 求平均得到区间 OEE？**
比率不可加。两天分别 100% / 50%，算术平均 75%，而按可加量重算出来是 66.7%（`Σideal×Σgood / (Σpp×Σtotal)` 的那一边）。所有区间值都从可加量重算（D7），且与 OEE 页 summary 逐字段对齐。

**Q2 趋势页和 OEE 页会不会给出两个数字？**
单日必然相等（D4 用测试锁死）。区间值直接复用 `equipmentOee` 的 summary，同一条代码路径，不可能分叉。

**Q3 目标改了对历史的影响，用户能理解吗？**
页面脚注 + 设备台账上的「目标」字段可见。这是显式取舍（D2），不是遗漏。

**Q4 为什么不做周聚合？**
见 D9。日曲线已经能看趋势，周聚合要先定「周界 + 跨月归属」，在没人抱怨之前不引入第二套口径。

**Q5 92 天上限怎么来的？**
一个季度。超过就该换报表（用损失瀑布/月度分析），而不是画 365 个点。上限存在是为了避免「顺手选一年」把页面拖死。

**Q6 每天一次 `compute` 会不会慢？**
单设备 92 天 = 92 次纯内存计算，每次几千行以内，总耗时在几十毫秒量级。取数只有 3 条 SQL（D10）。

**Q7 跨天 span 会不会算重？**
不会：`splitByDay` 把一段切成 `[start, d+1 00:00)` 与 `[d+1 00:00, end)`，两段互斥且并集等于原段，测试 9 锁死。

**Q8 今天这个点为什么要展示但不算达标？**
展示是因为用户白天就想看「现在跑得怎么样」；不算达标是因为一天还没过完，分母不完整，达标判定无意义（且会把达标率往下拉）。

**Q9 为什么无效日不补 0 而是 `null`？**
补 0 会在图上画成「掉到 0% 的塌陷」，读者会以为设备那天彻底停了。`null` 断线是唯一不会误导读者的画法（D12）。

**Q10 目标值为什么只给两个，不给 P 和 Q？**
见 D1。P/Q 的目标在中小企业实践中由「班产计划」和「质量目标」承担，再挂两个字段会让用户面对四个目标线不知道看哪个。要加时同款加列。

**Q11 设备台账能清空目标吗？**
能。`el-input-number` 清空后传 `null`，服务层显式 `set(null)`（坑 16）。测试 11 锁死。

**Q12 权限为什么不新增？**
见 D11。报表内的第二个视图复用 `report:analysis`，避免一次改动牵出权限种子 + 角色授权 + 手写侧栏三处（坑 48/49）。

## 8. 不做

- 全厂/产线合并趋势（D8）。
- 周/月/季聚合（D9）。
- 目标变更历史与生效区间（D2）。
- 低于目标自动推送/待办（要接消息中心，另立设计）。
- P（性能）/ Q（质量）独立目标（D1）。
- 按班次粒度的趋势（一天多班分别成点，会让点数翻三倍且与日历日对齐冲突）。
- 导出 Excel、图表图片下载。
- 停线原因与趋势的联动分析（点进去看当天瀑布）——留给以后，本期点不可下钻。

## 9. 交付记录

### 落地清单

- 迁移 `V48__equipment_oee_target.sql`：`base_equipment` 加 `oee_target` / `availability_target`（`DECIMAL(5,2)`），两条 `>0 AND <=100` 的 CHECK + 列注释，不灌数据。
- 后端 `report`：`EquipmentCalendarPlanner`（从 `ReportService` 抽出，OEE / 损失 / 趋势三处共用同一份「哪台设备哪段时间算上班」）；`EquipmentOeeCalculator` 抽出 `Ratios` + `static ratios(...)` 作为唯一公式实现（主循环、`summarize`、趋势 summary 都走它），并把设备全集改为 `bucket ∪ equipmentMap ∪ outputMap`（否则无采集的一天 `rows()` 为空、趋势 `.get(0)` 越界）；`EquipmentOeeTrendService`（逐日 `compute` + `slice` 切段 + 达标率 + 区间汇总）；`ReportRepository.equipmentOutputByDay` 与 `EquipmentRefRow` 扩两列。
- 接口：`GET /api/v1/report/equipment-oee-trend?from&to&equipmentId`（`equipmentId` 必填、区间默认 14 天、上限 92 天、未来日期收口到今天）；复用 `rpt:oee` 权限，不新增权限码。
- 设备主数据：`EquipmentService.createEquipment` / `updateEquipment`（目标校验 + 三列显式清空语义）、`EquipmentController.create` 改走 service。
- 前端：`views/report/OeeTrend.vue`（6 张指标卡 + 四比率折线 + 目标 MarkLine + 无效日灰底 + 逐日明细 + 口径脚注）、`api/report.ts` 加 `equipmentOeeTrend`、路由 `report/oee-trend`、侧栏「报表分析 → OEE 趋势」、设备台账加「目标 OEE / 可用性」列与两个 `el-input-number`。

### 测试实跑

- `EquipmentOeeTrendTest` 13 例 + `EquipmentTargetTest` 3 例 = **16 例全绿**（真实 PostgreSQL 18 / Testcontainers）。
- 全量回归：**72 类 554 例 0 失败 0 错误**。

### 真机验收（EQ-M9A，2026-12-10 ~ 12-23）

- 设备未绑日历 → `calendarSource=FALLBACK`，页面出黄条；12-12/13、12-19/20 周末 `holiday=true, calendarMinutes=0`；12-23 今天 `inProgress=true` 不进达标率。
- 区间 `summary` 与 `/report/equipment-oee` 同区间**逐字段相等**（`cal=2590 run=2150 oee=0.3867 a=0.8301 p=0.4837 q=0.963 good=208 scrap=8`）。
- 目标 20/50：`achievementRate=0.0`（0/5 个有效日达标）、`availabilityAchievementRate=80.0`；清空目标后两者变 `null`、`metTarget=null`、页面显示「未设目标」。

### 浏览器回归

`yichen-drama/e2e/mes37-oee-trend.mjs`：**17 PASS / 0 FAIL / 0 error**（侧栏入口、默认 14 天出图、6 张指标卡、14 行明细、无效日与进行中标注、台账目标列 `20% / 50%`、弹窗改目标保存生效、接口清空后回显 `— / —` 且趋势页「未设目标」）。

### 已知限制（按设计不做）

- 目标只有「当前值」，没有变更历史与生效区间；改目标会改变历史点的达标判定（D2，脚注已写明）。
- 只做单设备、日粒度；不做全厂合并、周/月聚合、低于目标推送、P/Q 独立目标、按班次粒度、导出。
- 目标不参与 OEE 计算，只用于达标判定与目标线。
