# M26 粗能力计划 RCCP（由 MRP 需求折算资源负荷）

> 状态：设计待确认（MES 单仓组件，ERP 零改动，**无迁移**——纯只读）
> 前置：M24-A/B/C/E 净需求与落单、M23-APS1/2 排程、APS-3A 产能负荷图、APS-3B 工位并行产能、APS-3C 车间资源池
> 对标：SAP **RCCP**（Rough-Cut Capacity Planning，`CM01`/`CM21`/`CM25`，按**工作中心**汇总关键资源负荷）、Oracle ASCP 的 **Rough Cut** 计划、用友「粗能力计划」/金蝶「关键工作中心负荷」；Odoo 无 RCCP，只有 `mrp.workcenter.load`（已排工的负荷），故不参考其口径

## 1. 为什么要有这一段

MRP 回答的是「什么时候要多少」，APS 负荷图回答的是「已经排下去的活把工位塞成什么样」。中间缺一环：

- 计划员在 MRP 页看到「12-23 缺口 150」，点了落单，一次性生成工单；
- 三天后 APS 排程，方案里全是 `CAPACITY_LATE`，才发现那几天的车工组根本干不完；
- 此时交期已经对客户承诺过了。

RCCP 要在这中间加一道**落单前的粗筛**：拿 MRP 的净需求，按工艺路线的工序工时折算成「资源组 × 日期」的负荷，与这些资源组的可用产能比一比，回答「按现在这份计划，未来两周哪几组会爆、爆多少分钟」。

它与 APS 负荷图的分工是**互斥且互补**的：

| 页面 | 回答什么问题 | 数据来源 | 时间精度 |
|------|--------------|----------|----------|
| MRP 净需求 | 缺多少、什么时候要 | 销售订单 + 预测 − 供给 | 需求日（日） |
| **RCCP（本段）** | **还没开工的活，车间干得完吗** | 净需求 + 已落单未排程工单 | 工序倒推（日） |
| APS 产能负荷图 | 已排下去的活，每台工位还剩多少 | `APPLIED` 方案的 `SCHEDULED` 明细 | 排程结果（日） |

三者串起来是「要什么 → 干得完吗 → 具体谁哪天干」。

## 2. 范围界定（最重要的取舍）

| 对象 | 做什么 | 不做什么 | 理由 |
|------|--------|----------|------|
| 资源粒度 | **工位类型（`base_station.station_type`）= 资源组**，一组同类设备算一个池 | 不按具体工位分摊，不做「第 3 台车床」这种粒度 | 净需求还没落单、工单还没排程，**具体哪台工位由排程决定**，现在硬分是伪造精度。SAP 的 work center 本来也是「一组同类设备」，不是单机 |
| 需求源 A | MRP **净需求**的 MAKE 行（`netQty > 0`、供给已知、有 `routingId`） | 不含 BUY 行；未知行不算 | 采购件不占车间产能；`netQty = null` 是「算不出来」，拿它折工时等于编数字 |
| 需求源 B | **已落单但还没排程**的工单：未开工（`CREATED`/`SCHEDULED`）按余量倒推；已下达（`RELEASED`/`IN_PROGRESS`/`ON_HOLD`）按**工序任务**的未完成量**从今天正排** | 不做工序重叠、不按任务级计划时间反推 | 见 §3.2：只做 A 会出现「落单后压力凭空消失」的黑洞；已开工的活必须从今天起算，倒推回交期等于告诉车间「还能拖两周」 |
| 时间口径 | 工序**逐道逆序倒推**（backward），落到具体工作日 | 不做无限产能正排、不做工序重叠、不做换型优化 | 把所有工序都压在需求日当天，会让「提前两周就该开工」的活显示成最后一天，前几天一片空白——那不是粗，是错 |
| 时间桶 | **按天**（与负荷图、MRP 一致） | 不做周/月桶切换 | 周聚合可以由前端按天求和；后端再叠一层口径，两个页面又会不一致 |
| 关键资源过滤 | 可选 `onlyKey`，按工序 `is_key_operation` 过滤 | 不做「按工位 `is_key_station` 过滤」、不做多套关键资源方案 | 粗能力的经典用法就是「只看瓶颈工序」；工位级的关键标记留给排程，两处都用会让「同一需求在一页是瓶颈、在另一页不是」 |
| 结果处置 | 只读，超载只提示 | 不阻断落单、不做产能均衡（leveling）、不写任何表 | 粗能力是决策参考。拿它卡落单，计划员只会绕过去手工建单 |
| 迁移 | **无**（无表、无字段） | 不做负荷快照 | 净需求/工单/工艺路线都是事实，随取随算；快照只会多一份会漂移的真值 |

## 3. 口径

### 3.1 需求源 A：MRP 净需求（不重算，直接复用）

调用 `MrpPlanService.netDemand(from, to, 0)`（与 MRP 页**同一个 service、同一份算法**），只取 `makeLines`：

```
参与条件：netQty > 0  &&  unknownReason == null  &&  routingId != null
数量 = netQty（不是 demandQty —— 毛需求已经把被供给覆盖的部分算进去了，按毛需求折工时等于重复开工）
日期 = earliestDate（null 的行跳过，并计入 noDueDateCount）
```

**为什么不另写一套取数**：净需求里有 BOM 展开、供给分档、安全库存并入、预测冲销一整套口径（M24/M25 六段），重写一遍必然与 MRP 页对不上。同一 service 保证「RCCP 里那 150 件，就是 MRP 页上的那 150 件」。

`routingId` 由 `MrpLine` 直接给出（BOM 绑定优先，展开时已确定），这里不再查一遍 BOM。

### 3.2 需求源 B：已落单、还没排程的工单

**为什么必须有**：落单（M24-C）会把缺口变成 `CREATED` 工单，而 `plannedQty` 立刻作为供给把净需求压到 0。如果 RCCP 只看净需求，落单那一秒资源压力就从图上消失——而 APS 还没排、活还没干。「落单了就没压力了」是最容易被当真的一次误判。

```
参与条件：wo_order.status ∉ {COMPLETED, CLOSED, CANCELED}
          且 routingId != null
          且 该工单还有「没被 APPLIED 方案覆盖的工序」

已排工序集 = { item.seq | item.work_order_id = 本工单
                       且 item.item_status = 'SCHEDULED'
                       且 item.plan_id ∈ 方案集(plan_status = 'APPLIED') }
B 源只算 (本工单要干的工序 − 已排工序集) 这部分。
```

排除集是**三个**终态，不是两个：`COMPLETED` 之后还能转 `CLOSED`（`States.WORK_ORDER`），只排 `COMPLETED` 会让结案工单继续占产能。

**判据必须落到工序，不能落到工单**：一张工单 3 道工序、2 道排上了、1 道 `UNSCHEDULED`（工位不够被排程跳过），按「工单有明细就整单不算」会让那 1 道彻底消失——既不在负荷图（它不是 `SCHEDULED`），也不在 RCCP。这正是本段要解决的问题之一，不能自己再制造一次。

B 源内部分两档，**放置方向相反**：

| 档 | 判定 | 分钟来源 | 放置 |
|----|------|----------|------|
| B1 未开工 | `CREATED` / `SCHEDULED`（无工序任务） | 工单余量 `max(0, planQty − producedQty − scrapQty) × stdMinutes`，只算未排工序 | 从 `dueTime` **倒推**（还能拖到交期前，与 A 源同向） |
| B2 已下达 | `RELEASED` / `IN_PROGRESS` / `ON_HOLD`（有工序任务） | **工序任务**：未完成任务（跳过 `COMPLETED`/`SKIPPED`/`CANCELED` 与已排工序）的 `max(0, planQty − qualifiedQty − scrapQty) × stdMinutes` | 从**今天正排**（已经开工，没有「还能拖」这回事） |

B2 为什么必须走到工序任务级：一张 1000 件的工单已做 900 件、前两道工序已完成，按整单余量折工时会把已完成工序的工作量也算一遍；按任务算才对得上「车间还剩多少活」。任务上没有 `station_id` 时退回工序定义的 `station_type` 定位资源组。

B2 的正排如果超出 `dueTime`，计入 `lateOrderCount` 并红色提示——这正是「已下达的活赶不上交期」的答案。

**与 APS 负荷图严格互补（按工序，不按工单）**：负荷图取的就是「`APPLIED` 且 `SCHEDULED`」的明细（`loadBusySlots` 同款判据），这里取「同一工单里没被这些明细覆盖的工序」。同一条工序不会同时出现在两页，也不会两边都不出现。

**为什么不与 A 重复计数**：A 的净需求已经把 `plannedQty`（`CREATED`/`SCHEDULED` 余量）与 `wipQty`（`RELEASED`/`IN_PROGRESS`/`ON_HOLD` 余量）作为供给扣掉了（M24-B/C/E）。所以「扣掉的那部分」和「B 里列出来的那部分」是同一批量的两个视角，不是两批量。

> 边界要说清：MRP 的供给是按「可用日 ≤ 需求日」分档抵减的（M24-E），B 源则按工单自己的交期/今天落桶。当某张工单的可用日晚于某个需求日时，MRP 不拿它抵那行（缺口还在 A 里），B 又把它算了一次工作量——**这个方向是保守的**（多预警，不会漏预警），与 M24-F「晚到的在途只提示不抵减」是同一套保守哲学。

### 3.3 工时到资源

对一条需求（物料 × 数量 × 需求日 × `routingId`）：

1. 取 `base_operation` 按 `seq` 升序（**同一路由的工序集合**）；
2. `onlyKey = true` 时先过滤掉 `is_key_operation != true` 的工序；某需求的工序被**全部**过滤掉时不产生负荷，也不进 `unassigned`（被主动筛掉，不是定位失败）；
3. 每道工序的**工作分钟**：

   ```
   perUnit = op.stdMinutes；空或 ≤ 0 → 兜底 yichen.mes.aps.default-operation-minutes（默认 60，与排程同一个配置项）
   workMinutes = max(1, ceil(qty × perUnit))
   ```

   与排程 `ApsScheduleServiceImpl.minutes()` **完全同式**：RCCP 折出来的分钟，就是排程会占用的分钟，不允许有两套。
4. 资源组 = `op.stationType`；为空 → 计入 `unassigned`（原因 `NO_STATION_TYPE`）；
5. 该资源组**没有任何可用工位**（无该类型工位，或全部 `DISABLED`/`DOWN`/`MAINTENANCE`）→ 计入 `unassigned`（原因 `NO_AVAILABLE_STATION`）。

`unassigned` 的分钟**不静默丢弃**，必须在接口和页面里点名（物料/工单号 + 工序 + 原因），否则「主线看着很空」就是假的。

### 3.4 工序放置（时间口径）

两个方向共用同一个「逐日装」内核（`RcpPlanner.fill(steps, cursor, direction, capacity)`），差别只在工序顺序与游标方向：

- **倒推（backward）**：A 源（净需求）与 B1（未开工工单）——从交期往回，后道先占交期附近的日子；
- **正排（forward）**：B2（已下达工单）——从今天往后，前道工序先干。

#### 3.4.1 倒推

单件产品的工序有先后顺序，所以从需求日往回排，**后道工序先占交期附近的日子**，前道工序依次往前退：

```
cursor = 需求日（含当天）
for op in ops 按 seq 倒序:
    remaining = op.workMinutes
    date = cursor
    while remaining > 0:
        cap = 该资源组当日可用分钟（0 = 非工作日 → date -= 1 继续）
        take = min(remaining, cap)
        记录片段 (资源组, date, take)
        remaining -= take
        if remaining > 0: date -= 1
    cursor = date      // 前道工序不得晚于后道工序的开工日
```

#### 3.4.2 正排

已下达的工单没有「还能拖」这回事，从**今天**开始装；超过交期的部分照实落格，并累计 `lateOrderCount`：

```
cursor = 今天
for op in steps 按 seq 升序:
    remaining = op.workMinutes
    date = cursor
    while remaining > 0:
        cap = 该资源组当日可用分钟（0 = 非工作日 → date += 1 继续）
        take = min(remaining, cap)
        记录片段 (资源组, date, take)
        remaining -= take
        if remaining > 0: date += 1
    若 date > 工单交期日 → lateOrderCount++
    cursor = date
```

四条硬口径（两个方向通用）：

1. **每日可用分钟 = Σ（该组可用工位当日日历分钟 × 并行度）**，按 §3.5 的等价性证明。日历逐台取（工位 `calendarId` → 默认日历 → 内置 480，与 `ApsLoadService.resolveCalendar` 同一回退链），所以同组两台不同班次也能算对，不需要「取多数日历」这种近似。
2. **放置时假设本单可以独占该资源**（无限产能视角），负荷是之后叠加出来的。多个产品同时放会在同一天堆起来，**这正是要暴露的冲突**——如果放置时还去扣别人的占用，就变成排程了。
3. **一天装不完就继续下一天/上一天**（跨天片段逐日落格），不出现「负余量」或「一天装 300% 的活」；循环有上界（超过 365 天视为数据异常，落 `unassigned` 而不是死循环）。
4. 倒推到**比今天还早**时，片段仍落在那个过去的日期，并计入 `overdueMinutes` 与 `overdueDemandCount`（页面提示「已过开工日，来不及了」）。不挪到今天：挪了就掩盖了「这个需求已经该开工了」。

### 3.5 负荷、产能与利用率（口径等价性）

```
load[组][日]     = Σ 该日所有片段的工作分钟
capacity[组][日] = Σ(该组可用工位 当日日历分钟 × 并行度)      // 非工作日无格子
utilization      = load / capacity（3 位小数），overloaded = load > capacity
```

> **订正（M26 实现时发现）**：初稿写「`full = load ≥ capacity`，不存在 >100%」，漏了一层——**同一产品多道工序
> 倒推可能落在同一天**（例：3 道工序各 200 分钟、需求日 D，seq30/seq20 装满 D 的 480，seq10 剩 120 压到 D-1），
> 单内已靠「本单当日已占用」扣减，所以单内不会超；但**跨需求叠加后会超**：两张工单各 300 分钟同压 D，就是 600/480。
> 这正是 RCCP 的核心输出，压成 100% 等于把要看的结论抹掉。字段因此叫 `overloaded`、统计叫 `overloadedCells`。

**为什么 `load` 用工作分钟、而 `capacity` 乘并行度**：排程里「占用分钟 = ceil(工作分钟 ÷ 并行度)」，APS 负荷图的 `capacityMinutes` 是**单台**日分钟（不乘并行度），两张表看起来不一样。但在「满 / 不满」这个唯一有业务意义的判断上两者恒等：

```
单台：占用 ≥ 日分钟  ⇔  ceil(w / p) ≥ d  ⇔  w ≥ p · d
组级：Σw ≥ Σ(d · p)  ⇔  逐台相加的「满」          （p 为并行度、d 为日分钟）
```

组级只有「工作分钟 vs Σ(d×p)」这一种写法能与逐台判断逐条等价；写成「Σceil(w/p) vs Σd」会在 p 不同的工位之间产生偏差。文档留等式，测试里锁住。

**超载与「排不进去」是两件事，都要说**：
- `overloaded` / `overloadedCells`：跨需求叠加超过当日产能（可以是 125%、200%），回答「这组会不会爆」；
- `overdueMinutes`：倒推穿过今天，回答「这活已经该开工了」；
- `outOfWindowMinutes`：片段落到查询窗口之外，保证「表格负荷之和 + 窗口外 = 真实工作量」，不静默丢。

**窗口外的片段不能悄悄丢**：倒推出来的片段可能早于 `from`（`from = 今天` 时就是逾期，`from` 设成下周时是「窗口外但还没逾期」）。处置：

```
cells 只含 [from, to] 内的格子
summary.totalLoadMinutes = Σ cells.load                   // 与表格逐行相加相等
summary.outOfWindowMinutes = 所有落窗口外的片段之和
summary.overdueMinutes     = 其中日期早于今天的部分（含在 outOfWindowMinutes 内）
```

若把窗口外的分钟直接扔掉而不计数，`totalLoad` 会小于「真实要干的活」，用户又回到「看着挺空」的误判。

### 3.6 参数与上限

| 参数 | 默认 | 约束 |
|------|------|------|
| `from` | 今天 | — |
| `to` | `from + 13` | 与 `from` 跨度 ≤ 62 天（与 APS 负荷图同上限） |
| `onlyKey` | `false` | 只看关键工序 |
| `includeUnscheduled` | `true` | `false` 时只算需求源 A（落单前的纯视图） |

## 4. 接口契约

```
GET /api/v1/execution/mrp/rough-cut?from=&to=&onlyKey=&includeUnscheduled=
权限：hasAuthority('exe:workorder')     // 沿用计划域，不新增权限种子
```

```java
RcpView {
    LocalDate from, to;
    Integer days;                 // 查询天数
    boolean onlyKey;
    boolean includeUnscheduled;
    List<RcpCell> cells;          // 资源组 × 日期（非工作日不产出行）
    RcpSummary summary;
    List<RcpUnassigned> unassigned;   // 最多 20 条明细 + 总数
    List<String> notes;               // 口径提示（无工艺路线、无工位类型等）
}

RcpCell {
    String stationType;           // 资源组
    LocalDate date;
    Long loadMinutes;             // 工作分钟
    Long capacityMinutes;         // Σ(日分钟 × 并行度)
    Integer stationCount;         // 该组可用工位数（提示「这个池里有几台」）
    BigDecimal utilization;       // load / capacity，3 位（可 > 1）
    Boolean overloaded;           // load > capacity
}

RcpSummary {
    Integer groupCount, cellCount, overloadedCells;
    Long totalLoadMinutes, totalCapacityMinutes;
    Long overdueMinutes;          // 倒推落到今天之前的分钟（含在 outOfWindowMinutes 内）
    Long outOfWindowMinutes;      // 落在 [from,to] 之外的分钟合计（逾期是它的子集）
    Integer overdueDemandCount;
    Integer demandCount;          // 参与折算的需求条数（A + B1 + B2）
    Integer unscheduledOrderCount; // B1 工单数（未开工、未排程）
    Integer releasedTaskCount;    // B2 参与的未完成工序任务数
    Integer lateOrderCount;       // B2 正排后超过工单交期的工单数
    Long unassignedMinutes;       // 无法定位资源的分钟（含 NO_STATION_TYPE / NO_AVAILABLE_STATION）
    Integer unassignedCount;
    Integer noRoutingCount;       // 有缺口但没有工艺路线（A 源）或工单无 routing（B 源）
    Integer noDueDateCount;       // 没有需求日/交期，无法落桶
    Integer unknownSkippedCount;  // 净需求未知（供给算不出来）而跳过的行数
}

RcpUnassigned { String source; String docNo; String materialCode; Integer seq; String operationName; String reason; Long minutes; }
```

**接口不返回「需求数量」列**：一个资源组某天的数量是不同物料、不同单位加起来的，只对分钟有意义（与负荷图只给分钟同理）。

## 5. 落点（文件清单）

| 层 | 文件 | 说明 |
|----|------|------|
| 算法 | `execution/rcp/RcpPlanner.java` | **纯静态**：`placeBackward(List<Step>, LocalDate due, RcpCapacity)` / `placeForward(List<Step>, LocalDate today, RcpCapacity)` → `PlaceResult(slices, earliest, latest, abandoned)`；`Step(type, seq, minutes)`、`Slice(type, date, minutes)`、`RcpCapacity` 接口（`minutes(type, date)` / `isWorkingDay(date)`）。不依赖 Spring，可单测 |
| 服务 | `execution/service/RoughCutService.java` + `impl/RoughCutServiceImpl.java` | 取 A（`MrpPlanService.netDemand`）、取 B（工单 + APPLIED 明细反查）、查工艺路线与工位池、调 `RcpPlanner`、汇总 |
| DTO | `RcpView` / `RcpCell` / `RcpSummary` / `RcpUnassigned` | 只读 |
| 接口 | `MrpController` 增 `GET /rough-cut` | 与净需求同控制器、同权限 |
| 配置 | 复用 `yichen.mes.aps.default-operation-minutes` | 不新增配置项 |
| 前端 | `views/execution/RoughCut.vue`、`api/execution.ts` 增 `rcpApi`、路由 `/execution/rough-cut`、菜单「粗能力」 | 表格 + 统计卡 + 未定位提示 |
| 迁移 | **无** | 纯只读 |

## 6. 前端

- 筛选：日期区间（默认今天 ~ +13，进 URL query）、「只看关键工序」开关、「含已落单未排程」开关（默认开）；
- 统计卡：资源组数 / 超载格数 / 未排负荷（分钟）/ 已过开工日（分钟 + 需求数）/ 正排超交期（工单数）/ 无法定位资源（分钟 + 条数）；
- 主表：`资源组 | 日期 | 负荷(分钟) | 可用(分钟) | 利用率 | 工位数 | 状态(满/有余量)`，按「资源组 → 日期」排序；利用率 ≥ 80% 黄色、`overloaded` 红色（显示原百分比，不截断成 100%）；
- 提示条：① 「负荷 = 净需求 + 已落单未排程（未开工倒推 / 已下达从今天正排）；已排程部分请看产能负荷图」；② `unassignedMinutes > 0` 时黄色条点名（最多列 5 条）+ 「去补工位类型 / 工艺路线」；③ `overdueMinutes > 0` 时红色条「有 X 分钟工作量已过开工日」；④ `lateOrderCount > 0` 时红色条「有 N 张已下达工单按今天起排赶不上交期」；⑤ `noRoutingCount > 0` 提示补工艺路线；
- 底部「未定位资源明细」折叠表（物料/工单 + 工序 + 原因 + 分钟）；
- 口径 hint：资源组 = 工位类型、倒推按工序逆序、并行度计入可用分钟。

## 7. 测试

**纯函数 `RcpPlannerTest`（9 例）**

1. 单工序刚好一天装完 → 一个片段，日期 = 需求日；
2. 单工序 360 分钟、日可用 240 → 两片段（240 落在需求日、120 落前一天）；
3. 三道工序逆序：后道落需求日、中道落前一天、前道再前一天（`cursor` 前进逻辑）；
4. 需求日是非工作日 → 从「前一个工作日」开始落；
5. 倒推穿过今天 → 片段日期落在今天之前（纯函数只负责落格，`overdue` 由服务侧累计并断言）；
6. 日历分钟为 0 / 无工作日的资源组 → 不产生片段、不死循环（有界循环保护）；
7. 单道工序分钟为 1 → 仍占 1 分钟（`max(1, …)` 与排程同口径）；
8. 正排：从今天起按 `seq` 升序装，前道先占今天、后道顺延；
9. 正排跨过交期 → 片段继续向后装（不截断），由服务用 `PlaceResult.latest > 工单交期` 累计 `lateOrderCount`。

**集成 `RoughCutCapacityTest`（10 例，`@Import` 真实库 + stub 净需求）**

1. 净需求 MAKE 行 → 按 routing 折算，负荷与手算一致（2 工序 × 数量）；
2. `onlyKey = true` 时只算关键工序，负荷变小、非关键工序的分钟不出现；
3. 已落单未排程工单进 B1；给工单生成 `APPLIED` 方案的 `SCHEDULED` 明细后**B1 消失**（互斥自证）；
4. `includeUnscheduled = false` 时 B 源整体不计；
5. 无 `routingId` 的缺口行 → 计入 `noRoutingCount`、不产生负荷；
6. 工序 `stationType` 为空 → `unassigned`（`NO_STATION_TYPE`），分钟不丢；
7. 该类型工位全部 `DOWN` → `unassigned`（`NO_AVAILABLE_STATION`）；
8. 并行度 2 的工位 → 该组 `capacityMinutes` = 日分钟 × 2，利用率按 §3.5 等式（同一份工作量在 p=1 时利用率翻倍）；
9. 已下达工单带工序任务：**已完成任务不计**、余量按「任务计划量 − 合格 − 报废」算，负荷落在今天及之后（B2 正排）；
10. B2 正排超过交期 → `lateOrderCount = 1`，负荷片段仍全部产生。

既有回归：`ApsLoadTest`（负荷图不受影响）、M24 系列 74 例。

## 8. 真机验收

1. 选一个有工艺路线的成品（MAT-001/MES-E2E-001），造 1 张销售订单落在窗口内 → MRP 净需求有缺口；
2. `rough-cut` 接口：负荷分钟 = Σ(netQty × std_minutes 逐工序)，日期落在需求日及之前；
3. 落单后再查：A 源消失、B1 出现，**总量不变**（同一物料的前后对照）；
4. 把该工单下达（生成工序任务）→ B1 变 B2：负荷从「交期前」挪到「今天起」，`releasedTaskCount > 0`；把一道工序任务报完工 → 该任务分钟从负荷里消失；
5. 对工单跑一次 APS 排程并应用 → B 源消失，负荷图（APS）出现该工单；
6. 把某工序 `station_type` 改空 → 该工序分钟进 `unassigned`；
7. 浏览器回归：页面统计卡与接口一致、主表有超载/有余量两种行、「只看关键工序」切换生效、未定位提示条与「已过开工日」提示条出现。

## 9. 明确不做

- 产能均衡（leveling）、拖拽调整、按 RCCP 结果自动拆单/改期；
- 按具体工位分摊未落单需求（那是排程，不是粗能力）；
- 周/月桶、多套关键资源方案、按班组/班次维度的产能；
- 换型时间、批量策略、工序重叠（overlap）、传送批；
- 用工序任务上的 `plan_start_time` 反推（它可能来自已失效的方案，按今天正排更诚实）；
- B2 按任务派工工位细分产能（仍汇总到工位类型的池里，与 A/B1 同口径）；
- 采购件（不占车间产能）、外协；
- 负荷快照表与历史趋势；
- 拿 RCCP 卡落单（超载只提示）。

## 10. 自审

| # | 问题 | 回答 |
|---|------|------|
| Q1 | 为什么资源粒度是「工位类型」而不是工位？ | 未落单的需求没有工单、没有排程，具体哪台由排程决定；硬分到某台是伪造精度。SAP 的 work center 也是一组同类设备。真正要看单台时用 APS 负荷图 |
| Q2 | 为什么不复用 APS 负荷图，直接加个「未排程」来源？ | 负荷图的粒度是工位 × 日、来源是 `APPLIED` 明细的时刻切分；RCCP 是类型 × 日、来源是工时倒推。两者共用一张表就必须在同一个接口里塞两套取数口径，最后谁都不信。分页 + 各自只讲自己那一段，边界反而干净 |
| Q3 | A 源直接用 `netQty` 而不是 `demandQty`？ | 净需求已经扣过库存/在途/在制/已计划，按毛需求折工时会把我方已有供给覆盖的部分也算成「要干的活」，直接高估产能压力 |
| Q4 | B 源会不会和 A 重复？ | 不会。A 的净需求扣掉了 `plannedQty` + `wipQty`（正是 B 列出的那批量）；两者是同一批量的两个视角。边界上（工单可用日晚于需求日）B 会略保守，方向是「多预警」，与 M24-F 一致 |
| Q5 | 倒推假设独占产能，会不会低估冲突？ | 是「粗」的定义。逐单倒推、之后叠加，冲突自然表现为同一天超载；若倒推时就扣别人占用，那就已经是排程了（且必然与 APS 结果不一致） |
| Q6 | 所有工序压在需求日不行吗？ | 不行。前道工序要提前开工，全压最后一天会让前两周显示空白，等于告诉计划员「这两周还能接单」——这是错误信息，不是粗略信息 |
| Q7 | 并行度为什么放在产能而不是负荷？ | §3.5 的等价性：组级只有「Σw vs Σ(d×p)」能逐台等价于「ceil(w/p) ≥ d」。放在负荷侧（Σceil(w/p)）在 p 不同的工位间会偏 |
| Q8 | 为什么允许负荷落在今天之前？ | 倒推穿过今天 = 这个需求已经来不及了，这是要暴露的事实。挪到今天会让「逾期」变成「本周正常负荷」 |
| Q9 | 无工位类型 / 无可用工位怎么办？ | 进 `unassigned` 并点名（物料 + 工序 + 原因）。静默丢弃会让主表看起来还有余量，是最危险的一种错 |
| Q10 | 净需求未知行（`netQty = null`）怎么办？ | 跳过并计入 `unknownSkippedCount`。拿一个「库存未知」去折工时，等于编一个缺口 |
| Q11 | 没有需求日的行？ | 跳过并计入 `noDueDateCount`（与 M24-C 落单时 `MISSING_DUE_DATE` 同一处理）。没有日期无法倒推 |
| Q12 | 同组工位日历不同怎么办？ | 逐台取日历、按天求和，天然处理，不需要「取多数日历」这种近似 |
| Q13 | 关键工序过滤会不会让「总量对不上」？ | 会，且是预期的：`onlyKey=true` 时只回答「瓶颈够不够」，页面提示明确写「已隐藏非关键工序」。不把它当默认值，避免有人拿它当全量 |
| Q14 | 为什么不按 `is_key_station` 过滤？ | 关键与否是「工序在这条路线里是不是瓶颈」，属性在工序上；工位的关键标记是设备重要度，两者不是一回事。两处都用来筛会出现「同一需求在一页是关键、在另一页不是」 |
| Q15 | 性能与上限？ | 一次请求：1 次净需求重算 + 1 次工单查询 + 1 次方案明细 + 2 次工艺路线/工位批量查询，全部按 id `in` 批量，不做 N+1。天数上限 62（与负荷图一致）；需求条数超 500 时只算前 500 并给 `notes` 提示（与开放平台上限一致的保守做法） |
| Q16 | 为什么不缓存 / 不落快照？ | 净需求、工单、工艺路线都是事实，随取随算；快照会多一份会漂移的真值，且「改一条工序工时」后必须记得重算（M25 已用同一理由拒绝落库） |
| Q17 | 余量为 0（全部报废/完工未结）的工单？ | `max(0, plan − produced − scrap)` 为 0 就不算，也不落桶 |
| Q18 | 落单会不会因为 RCCP 超载被拦？ | 不会。粗能力只提示；拦截会让计划员绕开系统手工建单，反而失去可见性 |
| Q19 | 多级 BOM 会不会重复展开？ | 不会。净需求行本身就是展开后的结果（每个子件一行，带自己的 `routingId`），RCCP 只做「行 → 工序」，不再展开 BOM |
| Q20 | 与 M25 预测的关系？ | 预测冲销后已经并进净需求（`forecastRemainingQty`），RCCP 用净需求即自动包含，不再单独处理预测 |
| Q21 | 权限为什么要沿用 `exe:workorder`？ | 与 MRP 页是同一批计划数据，`MrpController` 已明确不新增权限种子；新拆码会让「有 MRP 没 RCCP」的组合变多 |
| Q22 | 前端表格会不会太宽/太高？ | 资源组（4~8 组）× 天数（14）= 56 行以内，列 7 个，不需要 `fixed`；若组多可按组折叠（本期不做，先保证如实显示） |
| Q23 | B2 为什么要走到「工序任务」级，不按整单余量？ | 1000 件做掉 900 件、前两道工序已完成时，按整单余量折工时会把已完成工序的工作量再算一遍，直接高估；`wo_operation_task` 的 `planQty − qualifiedQty − scrapQty` 才是「这道工序还剩多少活」。任务缺 `station_id` 时退回工序 `station_type`，不让资源定位因此丢失 |
| Q24 | 已下达工单为什么正排而不是倒推？ | 倒推的含义是「最晚什么时候开始还来得及」，对已经开工的工单没有意义——它的真实起点是今天。正排既给出「什么时候能干完」，也顺带回答「赶不赶得上交期」（`lateOrderCount`） |
| Q25 | 任务余量与工单余量不一致怎么办？ | 以任务为准（报工是逐任务累加的），并**不做自动纠偏**；差异本身是现场数据问题，RCCP 不该替它猜。工单级余量只在 B1（还没有任务）用 |
| Q26 | 「已排程」的判据为什么必须落到工序？ | 排程允许部分工序 `UNSCHEDULED`（工位冲突被跳过）。按工单判「有明细就不算」，那几道被跳过的工序会同时从负荷图和 RCCP 消失——两个页面都不认，等于凭空少了工作量。判据落到 `seq` 差集才闭合 |
| Q27 | `onlyKey` 把某需求的全部工序都过滤掉了？ | 该需求不产生负荷，也不进 `unassigned`（它是被主动筛掉的，不是定位失败）。页面提示里已写明「已隐藏非关键工序」，避免有人把它当全量 |

## 11. 交付节奏

1. 本文档确认 → 2. `RcpPlanner` 纯函数 + 单测 7 例 → 3. `RoughCutService` + DTO + 接口 → 4. 集成测试 8 例 + `ApsLoadTest` 回归 → 5. 前端页面 + 菜单 + 路由 → 6. 真机验收（净需求 → 落单 → 排程 三态对照）+ 浏览器回归 → 7. 文档同步（本文档 §12 验收记录、`AGENTS.md`、ERP `docs/progress-log.md` 记一条）→ 8. 提交推送。

ERP 侧**无改动、无迁移、无测试**。

---

## 12. 验收记录（2026-12-20）

**单测**：`RcpPlannerTest` 9 例（`yichen-mes-admin/src/test/java/com/yichen/mes/RcpPlannerTest.java`）——一天装完 / 360 分钟跨天 / 三工序同资源逆序装满顺延 / 需求日周末 / 2000 分钟倒推穿窗口 / 无产能 abandoned / 1 分钟最小格 / 正排升序顺延 / 正排不截断。纯 JUnit，不启 Spring。

**集成测试**：`RoughCutCapacityTest` 11 例（真实 PostgreSQL 18 + Testcontainers）——单日装完 100/480、1000 分钟穿窗口（窗口外 + 逾期各 40）、两张工单同压一天 600/480（利用率 125%）、同一单 3 道工序当日不超（480 + 120 顺延）、已下达 500 分钟正排跨天并计 `lateOrderCount`、APPLIED 覆盖 seq10 后只算 seq20、`NO_STATION_TYPE`、`NO_AVAILABLE_STATION`、`onlyKey`、`includeUnscheduled=false`、跨度 72 天 → 10001。夹具用 `'1111111'` 全周日历（否则「今天 + N」撞周末随机失败）。

**真机（18081 + 真实库 yichen_mes）**：

1. `GET /execution/mrp/rough-cut?from=2026-12-20&to=2027-01-02` → 2 个资源组（`ASSEMBLY` / `ASSEMBLE`，主数据里两种写法并存）、20 格（10 个工作日 × 2）、`demandCount=18`（8 张未排程工单 + 10 张已下达）、`releasedTaskCount=12`；
2. **超载被看见**：`ASSEMBLY` 连续 6 天超载，12-21 为 `3945 / 480 = 822%`（此前版本会把它压成「满」）；
3. 净需求侧为 0 行——M25 的净需求已全部落单，供给被「已计划」抵掉，负荷整体转入 B 源。这正是「三页互斥」的实证：**同一批活只在粗能力里算一次**；
4. 窗口外：`outOfWindowMinutes = overdueMinutes = 2127`、`overdueDemandCount = 4`，页面提示「有 2127 分钟工作量已过开工日」；
5. `noDueDateCount = 5`：真机有 19 张未结工单没填交期（`WO202612150003` 等），无法落桶，按设计提示而非默认今天；
6. **未定位点名**：把 `base_operation 2132781513668861953`（OP10「总装」）的 `station_type` 临时置空后，接口立刻返回 `unassignedCount = 14 / 6330 分钟`、`load` 从 11815 降到 6950，`reason = NO_STATION_TYPE`，工单号/工序名逐条列出；恢复后回到 0；
7. `onlyKey=true` → 真机未维护关键工序，负荷 0（被主动筛掉，不计 `unassigned`）；`includeUnscheduled=false` → 0。

**浏览器回归**（`/tmp/pw/browser-m26.cjs`，Edge headless）：21/21 通过——菜单「粗能力」、两个资源组、统计卡「超载格 6」、6 个 `.cell.over` 且显示 `3945 / 480 822%`（不截断）、日期列带星期、提示条「已过开工日」、「含已落单未排程」开关切换后超载格消失、接口与页面负荷之和一致（11815）、跨度 72 天被拒、未登录 10002；`pageerror` / `console.error` 均为空。截图 `docs/images/m26-rough-cut.png`。

**一条主数据观察**：`ASSEMBLE` 与 `ASSEMBLY` 被当成两个资源组，是因为 `base_station.station_type` 大小写/拼写不一致。RCCP 按字符串分组，不做模糊匹配——这也顺带把主数据问题暴露出来了（`ASSEMBLE` 那组 10 格全空）。
