# M23-APS3C 车间资源池：工序绑车间，车间内挑工位

> 对标：SAP PP 工序的工作中心（work center 挂在 plant / 工作中心类别下，工序只能在本厂范围内挑能力）、Odoo `mrp.routing.workcenter` 的 workcenter 归属（workcenter 属于 workcenter category，operation 优先在同类能力里选）。中小离散厂的落地形态是「工序归属车间，车间内有多台同类工位」，不做工作中心层级、不做能力类别矩阵。

## 1. 问题

APS-1/2/3B 排程挑工位只有两条规则：**工序的 `default_station_id` 首选工位**，或**全厂按 `station_type` 匹配**。厂里一旦有多个车间（机加、装配、包装），同类型工位在几个车间都有，就出现两个问题：

1. 排程会把工序排到**别的车间**——同类型的最早空闲工位可能在两个车间之外，物理上要跨车间搬运，计划看着可行、现场做不到；
2. 现场只有一个「全厂资源池」的概念，**车间主任看不到「本车间的活」**，也没法表达「这道工序必须在我这儿做」。

`base_station` 只挂 `line_id`（产线），`base_production_line` 已经带 `workshop_id`（车间），主数据链路是通的，缺的只是「工序 → 车间」这一条约束。

## 2. 目标与非目标

**目标**
- 工序可以指定归属车间（`base_operation.workshop_id`，可空 = 不限车间，保持现有行为）；
- 排程时，指定了车间的工序**只在该车间的可用工位里挑**，不再跨车间；
- 车间内挑不出来时**明确不排**并说明原因（不是悄悄排到别处）；
- 工序维护页能填/看车间。

**非目标**
- 不做工作中心（work center）实体与能力类别矩阵——中小厂「工序 → 车间 → 工位」已经够用，多一层没人维护；
- 不做「车间内优先级 / 工位组 / 资源池成员表」——现有 `station_type` + `default_station_id` 已覆盖；
- 不做负荷图按车间汇总（3A 的负荷接口继续按工位 × 日期，需要时再加 `workshopId` 过滤）；
- 不做跨车间转运时间、搬运成本。

## 3. 口径

### 3.1 数据与车间推导

- 新增 `base_operation.workshop_id BIGINT NULL`（空 = 不限车间）。
- **工位属于哪个车间不新增列**，由 `base_station.line_id → base_production_line.workshop_id` 推导。产线已经归属车间，再在工位上手写一份车间就是双份真值，改产线归属时必然漏改。
- 工序指定的车间必须存在，否则创建/更新报 `10001 车间不存在：X`（与其它主数据引用一致）。

### 3.2 候选工位规则（按优先级，命中即止）

| 工序 | 首选工位 `default_station_id` | 候选 |
|------|------------------------------|------|
| 指定车间 W | 有，且该工位**属于 W 且可用** | 只它（尊重首选，不参与比较） |
| 指定车间 W | 无 / 不在 W / 不可用 | W 内 `station_type` 匹配且可用的工位，**按开工时刻比**（3B 的「开工 → 完工 → 工位号」） |
| 未指定车间 | 有且可用 | 只它（现有行为） |
| 未指定车间 | 无 | 全厂 `station_type` 匹配（现有行为）；一个都没有就兜到全部可用工位并留痕（现有行为） |

**首选工位与车间冲突时以车间为准**：工序说「在机加车间做」，首选工位却在装配车间，属于主数据打架；这时按车间约束挑工位，并忽略首选。理由：车间是物理位置约束，首选只是「顺手的偏好」，偏好不该压过「必须在哪做」。

### 3.3 车间内没有可用工位时：不排，不兜底

指定了车间的工序，若车间内**没有类型匹配的可用工位**（工位全故障/维修/停用，或车间里根本没这类工位），候选为空，该工序落 `UNSCHEDULED`，说明写：

> 工序「总装」未排程：车间「机加车间」内没有类型为 ASSEMBLE 的可用工位

**不兜到全厂**。这是与「未指定车间」的关键差别：不限车间时兜底是「主数据缺字段，宁可排出来」，指定车间时兜底等于**伪造一个跨车间的计划**，现场照着做不出来，比排不出来更糟。要救这种情况只有两条路：修工位状态，或把工序的车间改掉。

### 3.4 对三态判定与负荷图的影响

- 三态（`FEASIBLE` / `CAPACITY_LATE` / `SCHEDULE_LATE`）算法一行不改：它们吃的是「计划时间」和「无限产能基线」，候选集合变窄自然反映在结果里（车间内产能不够就会 `CAPACITY_LATE`）。
- 负荷图不动：它按工位 × 日期出格子，车间约束只影响「哪些工位会被选中」，不影响负荷口径。
- 交接点：`ApsScheduler.OperationDemand` 结构不变（仍是候选 id 列表 + 每工位占用分钟），车间过滤发生在**构造需求之前**，排程器对「车间」一无所知。

### 3.5 与并行产能（3B）的关系

先按车间筛候选，再按每台工位自己的并行度折算占用分钟——顺序不能反。车间内有两台工位、一台 ×1、一台 ×3 时，仍然各自折算、比「开工 → 完工 → 工位号」。

### 3.6 生效范围

- 改工序车间只影响**之后的排程**，已 `APPLIED` 的方案不回算（与改并行度、改日历一致）；
- 拆除/改产线的车间归属（`base_production_line.workshop_id`）会立刻影响「工位属于哪个车间」，下次排程生效；
- 历史明细保留当时选中的工位，不会因为今天改了车间而变。

## 4. 改动清单

后端
- `yichen-mes-admin/src/main/resources/db/migration/V36__operation_workshop.sql`：`base_operation` 加 `workshop_id` + `idx_operation_workshop`。
- `entity/Operation.java`：加 `workshopId`。
- `controller/OperationController.java`：`workshopId` 非空时校验车间存在（`10001`）；`PUT` 与人工费率同理，显式 set（清空车间要生效）。
- `service/impl/ApsScheduleServiceImpl.java`：
  - 启动时加载 `base_production_line` 得到 `stationId → workshopId`（一次 `selectList`，不做 N+1）；
  - `candidateStations(op, ...)` 增加车间分支：车间内按类型挑；首选工位必须属于本车间才算；
  - 车间内无候选时不兜底，记 `blockedNotes.put(opId, "工序「X」未排程：车间「Y」内没有类型为 T 的可用工位")`，落 `UNSCHEDULED` 时优先用这条说明；
  - 未指定车间的路径**一行不改**（含兜底与留痕）。

前端
- `views/base/Operation.vue`：列表加「车间」列（空显示「不限」），表单加「车间」下拉（可清空，占位「空 = 不限，全厂按类型挑」）。
- `views/execution/Schedule.vue`：明细表「说明」列已经能显示 `UNSCHEDULED` 原因，不新增列；页脚口径补一句「工序指定车间的，只在该车间内挑工位」。

## 5. 测试计划

算法/服务（真实 PG + Flyway）
1. 工序指定车间 A、全厂 A/B 两车间同类型工位：排到 A 的工位（B 更早空闲也不选）。
2. 车间 A 内有两台同类型工位：选开工最早那台；一台 ×2 并行度时按各自折算比较。
3. 工序指定车间 A，但 A 内只有别的类型工位：该工序 `UNSCHEDULED`，说明含「车间「A」内没有类型为 X 的可用工位」，**工单其余工序照常排**，且 **不会**出现在 B 车间的工位上。
4. 车间 A 的同类型工位状态 `DOWN`：同上，不兜底。
5. 未指定车间：行为与 3B 完全一致（全厂按类型挑；类型无人时兜全部可用 + 留痕）。
6. 首选工位在车间 B、工序指定车间 A：选 A 内类型匹配工位，不用首选。
7. 工序 `workshop_id` 指向不存在的车间：创建/更新报 `10001`。
8. `PUT` 清空 `workshop_id`：库里真的变 `NULL`（`updateById` 跳 null 的坑）。

回归
- 3B 的并行产能用例、APS-1/2 全量 8 个类全绿（车间为空时行为不变）。

## 6. 验收标准

- `mvn test` 全绿，测试容器清零；`npm run build` 通过；
- 真机（18081）：两个车间各一台同类型工位，工序绑车间 A → 明细落 A 的工位；把 A 的工位改成 `DOWN` 再排 → 该工序 `UNSCHEDULED` 且说明点名车间，其余工序照常；
- 浏览器回归：工序页能选/清空车间并存住；排程明细能看到车间相关的未排说明；零 pageerror、零接口 4xx。

## 7. 分段

| 分段 | 内容 | 状态 |
|------|------|------|
| APS-3A | 产能负荷图（只读） | 已完成（`docs/aps-capacity-load-design.md`） |
| APS-3B | 工位并行产能 `capacity` | 已完成（`docs/aps-parallel-capacity-design.md`） |
| APS-3C | 本文：工序绑车间，车间内挑工位 | 已完成 |
| APS-3D | 插单增量重排 | 暂缓（用户已决定不做） |

## 8. 验收记录

### 8.1 迁移与启动

`V36__operation_workshop.sql` 已在开发库执行（启动日志 `Migrating schema "public" to version "36 - operation workshop"` + `Successfully applied 1 migration to schema "public", now at version v36`），窗口期重启后端 pid 变化、`/doc.html` 正常。

### 8.2 真机口径（开发库）

开发库造第二个车间/产线/工位以便验证「不跨车间」：`WS-ASM 装配车间` → `LN-ASM 装配一线` → `ST-ASM 装配工位`（`station_type=ASSEMBLE`、`IDLE`）；原 `采集验收车间` 下仍是 `LINE-M9A / ST-M9A`（本次把 `ST-M9A.station_type` 由空补成 `ASSEMBLY`，否则它永远进不了按类型的候选集）。工艺 `RT-E2E` 两道工序 `OP10 总装 5min`、`OP20 包装入库 2min`，类型均为 `ASSEMBLY`。工单 `WO202612180008`（50 件，`CREATED`）。

| 场景 | 结果 |
|------|------|
| `PUT /base/operations/{id}` 传 `workshopId=999999` | `10001 车间不存在：999999` |
| `OP10` 绑 `采集验收车间`，`OP20` 绑 `装配车间`（该车间只有 `ASSEMBLE` 工位） | `SC20261218026`：`OP10` 已排程 → `ST-M9A`；`OP20` **未排程**，说明 `工序「包装入库」未排程：车间「装配车间」内没有类型为 ASSEMBLY 的可用工位`；**没有**兜到 `ST-M9A` |
| `OP20` 车间传 `null` 清空 | 库里 `workshop_id` 真为 `NULL`（`updateById` 跳 null 的坑已用显式 `lambdaUpdate().set(...)` 兜住）；`SC20261218027` 两道工序都落 `ST-M9A`，回到全厂资源池 |

### 8.3 测试

- 新增 `ApsWorkshopPoolFlowTest` **8 例**（号段 `9_970_*`）：绑定车间后两道工序都落本车间、不跨到装配车间；本车间工位被占后新单选同车间第二台工位；工序类型在本车间不存在 → `UNSCHEDULED` 且说明点名车间与类型；本车间两台工位都 `DOWN` → 两道工序都未排；车间置空回到全厂资源池；首选工位在别车间时以车间为准忽略首选；不存在的车间创建报 `10001`；`PUT` 传空车间库里真变 `NULL`。
- APS 全量 **9 类 84 例全绿**：`ApsSchedulerTest` 10、`ApsBackwardSchedulingTest` 10、`ApsPlanFlowTest` 15、`ApsBackwardFlowTest` 11、`ApsLoadSchedulingTest` 7、`ApsLoadFlowTest` 9、`ApsParallelCapacityTest` 8、`ApsParallelCapacityFlowTest` 6、`ApsWorkshopPoolFlowTest` 8。
- 跑完清理 `label=org.testcontainers=true` 容器，未触碰用户自有容器。

### 8.4 浏览器回归（Playwright + 系统 Edge）

`/tmp/pw/browser-aps3c.cjs` **21 条断言全绿**：工序页有「车间」列头、`OP10` 显示「采集验收车间」、`OP20` 显示「不限」；说明文案含「归属车间留空 = 不限」与「只在该车间内挑」；编辑弹窗有「归属车间」下拉、占位「空 = 不限，全厂按类型挑工位」，选「装配车间」保存后行变「装配车间」，清空保存后回「不限」且接口复核 `workshopId` 真为 `null`；排程页查看 `SC20261218026`，明细 `OP20` 状态「未排程」、说明点名「装配车间」与 `ASSEMBLY`、全表只有一处 `ST-M9A`（证明没跨车间兜底）；排程页说明含「不跨车间兜底」；零 `pageerror` / `console.error` / 接口 4xx。截图 `/tmp/aps3c-operation-workshop.png`。
