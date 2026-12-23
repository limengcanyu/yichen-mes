# M35 停机原因与损失分析（OEE 二期）设计

> 目标：把「设备停了多久」补成「为什么停、损失落在哪一类」，让 OEE 从三个比率变成可行动的损失瀑布 + 原因帕累托。
> 对标：ISO 22400-2 的六大损失与 TEEP、SAP OEE/DPC 的 downtime reason、Odoo `mrp.workcenter.productivity.loss`。

## 1. 现状与缺口

### 1.1 已有什么（M9-B 打好的底子）

- `dev_state_span`：设备状态区间（`RUNNING / IDLE / DOWN`），状态变化即关旧开新，`end_time IS NULL` 表示进行中；部分唯一索引保证「同一设备只有一条开区间」。
- `EquipmentOeeCalculator` + `GET /report/equipment-oee`：可用性 = 运行 /（运行 + 停机），性能 = 理想产出时间 / 运行，质量 = 合格 /（合格 + 报废）；未接采集的设备可用性为空而不是 100%。
- `GET /report/equipment-spans` + OEE 页设备模式的明细抽屉。
- M33/M34：Modbus/OPC-UA 轮询写入 STATE 信号，`CollectorSignalService` 落区间（连续两次同值才确认，防抖已完成）。

### 1.2 缺口

| # | 缺口 | 后果 |
|---|---|---|
| G1 | 状态区间**没有原因字段** | 只知道「停机 320 分钟」，不知道是故障、换型还是缺料 |
| G2 | 没有停机原因主数据 | 现场口径靠备注自由文本，无法聚合 |
| G3 | OEE 只有三个比率 | 看不到「损失从哪一层掉下来的」（计划停机 / 停机 / 降速 / 质量） |
| G4 | 采集只能判「停了」 | 原因必须由人补，但系统没有补录入口 |
| G5 | 反复抖动产生的短区间 | 直接进报表会把帕累托做成噪声 |

### 1.3 边界（不在本轮）

不做班次日历与 TEEP 完整实现（MES 目前没有班次主数据，见 §8）；不做设备维护工单（PM 工单属 ERP/设备管理域）；不做 AI 归因。

## 2. 设计决策

### D1 原因主数据 `dev_stop_reason`，不塞进字典表

字段：`code`（唯一，租户内）、`name`、`loss_category`、`planned`、`enabled`、`sort_no` + `BaseEntity`。

`loss_category` 取 ISO 22400 六大损失 + 一个 MES 现实需要的外部类：

| 枚举 | 中文 | 是否计入 OEE 损失 |
|---|---|---|
| `EQUIP_FAILURE` | 设备故障 | 是（停机损失） |
| `SETUP_ADJUST` | 换型调整 | 是（停机损失） |
| `IDLE_MINOR` | 小停/空转 | 是（停机损失） |
| `SPEED_LOSS` | 降速 | 是（性能损失，见 D8） |
| `QUALITY_LOSS` | 质量缺陷 | 是（质量损失，见 D8） |
| `STARTUP_LOSS` | 试车/首件 | 是（停机损失） |
| `EXTERNAL` | 外部因素（缺料、无订单、待检） | 停机损失里**单列**，不算设备损失 |

不建 `dev_stop_reason` 的树形层级：中小企业三类就够（设备/换型/外部），加父子只会让补录时多点两下。

### D2 原因落在区间上：`dev_state_span` 加三列（V45）

`reason_code VARCHAR(32)`、`reason_updated_by BIGINT`、`reason_updated_time TIMESTAMP`。

- 只存 `code`，名称与分类**不冗余**（改主数据名称后报表立刻跟着变，避免两张表两副口径）。
- 存 `reason_updated_*` 是为了回答「这条原因是采集给的还是人补的、谁补的」。

### D3 只有 `DOWN` 区间能补原因，且补录不改时间

- `state <> 'DOWN'` → `10001 只有停机区间可以补原因`（RUNNING/IDLE 补原因没有业务含义）。
- 区间已删除 / 不存在 → `10004`。
- 原因不存在或已停用 → `10001 停机原因不存在或已停用`（停用的原因不允许再被**新**补录，但历史行仍照常展示）。
- **补录绝不改 `start_time/end_time`**：区间是采集的客观事实，原因是人对事实的解释，两个东西分开存。
- 幂等：补同一个 `reason_code` 直接返回成功、**不刷新** `reason_updated_*`（避免「谁最后点了一下」覆盖真正的责任人）；换一个原因才覆盖并更新时间。

### D4 「未分类」是一种可见状态，不是「设备故障」

`reason_code IS NULL` 的 DOWN 时长在报表里单列 `UNCLASSIFIED`（不落主数据行），并且：

- 报表顶部给「未分类停机 N 分钟 / 占比 M%」的黄色提示条，附「去补原因」跳转；
- **绝不把未分类折算进设备故障**——那会让帕累托第一名的数字虚高，且掩盖「现场根本没人补原因」这个真问题（与坑 45「0 金额不要塞给下游」同一条原则：没有值就显示没有值）。

### D5 短停机合并阈值（`minStopSeconds`，默认 60）

报表侧把**窗口内单条 DOWN ≤ 阈值的区间**合并成一行「微停（≤60s）」，次数照实计。

- 只在**报表聚合**里合并，不改区间表（区间是采集事实）。
- 阈值参数化（`minStopSeconds=0` 可关闭），因为不同的设备抖动特征差别很大。
- 微停机行**不参与「未分类」占比**的分母（它本来就不值得补原因），单独列在帕累托最后一行。

### D6 新增报表接口，不动 `/report/equipment-oee`

`GET /api/v1/report/equipment-loss?from&to&equipmentId` 返回：

1. `waterfall`：损失瀑布（D7）
2. `pareto`：按原因聚合（D8）
3. `unclassified`：未分类时长与占比
4. `note`

理由：`equipment-oee` 已被 OEE 页与 `EquipmentOeeTest` 9 例锁住，加字段会连带改测试与页面；损失分析是**新问题**（钱/时间从哪掉），独立端点、独立 DTO 更清楚（与坑 62 相反的场景：那两个是同一口径的两套实现，这里是一个口径的两种视图，共用 span 数据但不共用响应体）。

### D7 瀑布必须自洽（这条是硬约束）

```
日历时间
 − 计划停机（planned=true 的原因覆盖的时长）
 = 可用时间
 − 停机损失（planned=false 的 DOWN 时长，含外部因素，按 D8 分两类展示）
 − 闲置（IDLE 时长）
 − 未采集缺口（窗口内该设备没有任何区间覆盖的时长）
 = 运行时间
 × 性能 = 净运行时间        （降速损失 = 运行 − 净运行）
 × 质量 = 合格品时间        （质量损失 = 净运行 − 合格品时间）
```

四条规矩：

1. **每一层都从窗口边界裁剪**：跨窗口的区间按 `overlap` 截断（沿用 `EquipmentOeeCalculator.overlapMinutes` 的做法，但损失分析要精确到**秒**，比率保留四位）。
2. **尾差归「未采集缺口」**：日历与各段之和的差额（含四舍五入）全部进这一行，不允许出现「看着差 3 分钟」的瀑布。
3. **没有采集的设备**：瀑布只给日历与缺口（缺口 = 日历），并在 `note` 里点名「N 台设备未接采集」，不给「100% 可用」的假象。
4. **计划停机只认主数据 `planned=true`**：MES 没有班次/节假日日历，`planned` 是唯一能表达「这段停机不算损失」的开关（§8 明确不建日历）。

### D8 帕累托按「原因」聚合，同时给「损失类别」小计

- `pareto[]`：`reasonCode / reasonName / lossCategory / planned / minutes / seconds / count / ratio / cumulativeRatio`，按 `minutes` 降序，同分钟按 `code` 升序（保证结果稳定可断言）。
- `lossByCategory[]`：六大损失 + 外部 + 未分类 + 微停 的小计，供页面画色块。
- `SPEED_LOSS / QUALITY_LOSS` 这两类原因**不能直接从区间时长得出**（它们不是停机），本轮只作为**分类标签**出现在帕累托里供人标注使用计划；真正的降速/质量损失一律从 OEE 的比率算（D7）。若有人给 DOWN 区间标了 `SPEED_LOSS`，报表照常计入停机损失并在 `note` 里提示「该类应为非停机损失，建议核对」。

### D9 补录入口放在「设备接入 → 停机原因」与 OEE 页，PDA 下一段

- 主数据维护页：`/collector/stop-reasons`（菜单挂「设备接入」下），CRUD + 启停用 + 排序。
- 补录：OEE 页损失分析模式下，帕累托每行可展开该原因的区间明细，每条区间有「补原因」按钮；另给「未分类区间」快捷列表（最近 50 条）批量补同一个原因。
- PDA 扫码补录（现场按工位）本轮不做：PDA 端没有设备上下文，做了也是让工人猜设备（§8）。

### D10 权限：主数据单独一个码，补录复用设备权限

| 动作 | 权限码 |
|---|---|
| 停机原因主数据 CRUD | `collector:stop-reason`（新，只做 MENU——MES 除审批外按钮级权限很少，页面按钮不做细粒度） |
| 给区间补原因 | `collector:device`（既有，补原因是设备域操作） |
| 损失报表 | `rpt:oee`（既有，损失分析就是设备口径 OEE 的下钻） |

不新开 `rpt:loss` 权限：能看设备 OEE 的人本来就该能看损失构成，再拆一个只会多一处授权遗漏（坑 48/49）。

### D11 采集写区间时 `reason_code` 一律为 NULL

`CollectorSignalService` 开新 DOWN 区间时**不猜原因**。若停机前一句安灯呼叫恰好是「设备故障」，也不自动写——安灯是「有人在等」，停机原因是「设备为什么没转」，两个语义混在一起会让帕累托被安灯按钮绑架（与坑 107「AUTO 与 MANUAL 分流」同一类判断）。想做联动，等有真实数据证明「现场确实希望一键带出」再做。

### D12 报表 SQL 一次取区间，聚合在 Java

沿用 `ReportRepository` 的 `equipmentSpans` 取数（一次查询、窗口裁剪在 SQL 里做 `start_time < to AND (end_time IS NULL OR end_time > from)`），聚合与瀑布全在 Java（`EquipmentLossCalculator`，纯函数、可单测）。

理由：把窗口裁剪、原因聚合、微停合并、尾差塞进一条 SQL 会让「自洽」这条硬约束难以测试；Java 侧可断言每一层。

## 3. 迁移（V45）

| 内容 | 说明 |
|---|---|
| `dev_stop_reason` 建表 | `uk_dev_stop_reason_code (tenant_id, code) WHERE deleted=false` |
| `dev_state_span` 加 3 列 | `reason_code / reason_updated_by / reason_updated_time`，均允许 NULL |
| 索引 | `idx_dev_state_span_reason (tenant_id, reason_code)`（报表按原因聚合） |
| 权限种子 | `collector:stop-reason`（**只做 MENU**），**动态取号**（坑 48/56），role 授权用 `MAX(id)+ROW_NUMBER()` + NOT EXISTS |
| 原因种子 | 8 条（见下），`WHERE NOT EXISTS` 幂等 |

种子（`code / name / loss_category / planned / sort_no`）：

| code | name | category | planned |
|---|---|---|---|
| `PM` | 计划保养 | EXTERNAL | true |
| `NO_ORDER` | 无订单 | EXTERNAL | true |
| `BREAK` | 休息/交接班 | EXTERNAL | true |
| `EQUIP_FAULT` | 设备故障 | EQUIP_FAILURE | false |
| `SETUP` | 换型调整 | SETUP_ADJUST | false |
| `MATERIAL_WAIT` | 缺料等待 | EXTERNAL | false |
| `QUALITY_HOLD` | 质量待判 | QUALITY_LOSS | false |
| `TRIAL` | 试车/首件 | STARTUP_LOSS | false |

`IDLE_MINOR` / `SPEED_LOSS` 先不给种子：小停由 D5 的「微停」行覆盖，降速不该落停机区间（D8）。

## 4. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/collector/stop-reasons` | `collector:stop-reason` | 列表（含停用，`enabled` 过滤参数） |
| POST | `/api/v1/collector/stop-reasons` | 同上 | 新增：`code/name/lossCategory/planned/sortNo`；`code` 大写化 + 唯一校验 |
| PUT | `/api/v1/collector/stop-reasons/{id}` | 同上 | 改名称/分类/planned/sortNo/enabled；**不允许改 code**（历史区间靠它） |
| DELETE | `/api/v1/collector/stop-reasons/{id}` | 同上 | 逻辑删除；**被区间引用过直接拒绝**（`30042 STOP_REASON_IN_USE`），要停用请走 `PUT enabled=false`——「删」与「停用」是两个层次，不能替用户猜 |
| PUT | `/api/v1/collector/spans/{id}/reason` | `collector:device` | body `{reasonCode}`；D3 的全部校验 |
| GET | `/api/v1/collector/spans/unclassified?from&to&limit` | `collector:device` | 未分类 DOWN 区间（默认最近 50 条），供批量补录 |
| GET | `/api/v1/report/equipment-loss` | `rpt:oee` | D6/D7/D8 的响应 |

响应骨架：

```json
{
  "from": "2026-12-01", "to": "2026-12-23",
  "summary": { "calendarMinutes": 31680, "plannedStopMinutes": 0, "availableMinutes": 31680,
               "downMinutes": 320, "idleMinutes": 4120, "missingMinutes": 26880,
               "runMinutes": 360, "netRunMinutes": 300, "goodMinutes": 285,
               "availability": 0.5294, "performance": 0.8333, "quality": 0.95, "oee": 0.4191 },
  "waterfall": [ { "key": "CALENDAR", "label": "日历时间", "minutes": 31680, "level": 0 }, ... ],
  "pareto": [ { "reasonCode": "EQUIP_FAULT", "reasonName": "设备故障", "lossCategory": "EQUIP_FAILURE",
                "planned": false, "minutes": 180, "seconds": 10800, "count": 3,
                "ratio": 0.5625, "cumulativeRatio": 0.5625 }, ... ],
  "lossByCategory": [ { "category": "EQUIP_FAILURE", "label": "设备故障", "minutes": 180 } ],
  "unclassified": { "minutes": 40, "count": 2, "ratio": 0.125 },
  "equipmentCount": 4, "collectedCount": 1,
  "note": "..."
}
```

## 5. 前端

| 文件 | 改动 |
|---|---|
| `views/report/EquipmentLoss.vue`（新） | 独立页面而不是塞进 `Analysis.vue` 的第三个 radio：瀑布表（按 `level` 缩进、损失行标红）、帕累托表（含累计占比条）、未分类黄色提示条 + 抽屉补原因、`minStopSeconds` 可调。**路由 `/report/equipment-loss` + `router/index.ts` + `views/layout/Index.vue` 手写 menus 三处同批**（坑 49） |
| `views/collector/StopReasonPanel.vue`（新） | 复用 `views/base/CrudList.vue`：主数据列表 + 新增/编辑弹窗（分类下拉带中文、`planned` 开关）+ 行内启停用（删除被引用会报 `30042`，提示改为停用）+ 「显示停用」开关 |
| `views/collector/ChannelPanel.vue` | 不动（M34 已稳定） |
| `views/layout/Index.vue` | 手写 `menus` 加「停机原因」（与路由、权限三处同批，坑 49） |
| `router/index.ts` | 加 `/collector/stop-reasons` 路由 |
| `api/collector.ts` / `api/report.ts` | 新接口封装 |

页面口径文案（必须写在界面上，不能只写文档）：

- 损失分析顶部：「可用性只看运行与停机，闲置不计入；未采集的设备不显示可用性」
- 未分类提示条：「有 40 分钟停机未补原因，帕累托不完整」
- 微停行：「≤60 秒的停机已合并，不单独补原因」

## 6. 测试（两个类共 15 例）

拆两类：纯计算不启 Spring（快、可断言每一层），主数据与补录走 Testcontainers 集成。

**`EquipmentLossCalculatorTest`（纯计算，6 例）**

| # | 用例 | 断言 |
|---|---|---|
| 1 | `waterfallIsConsistent` | 日历 = 计划停机 + 停机损失 + 闲置 + 缺口 + 运行；可用 = 日历 − 计划；净运行 = 运行 × 性能；合格品 = 净运行 × 质量；瀑布 15 行 |
| 2 | `paretoSortedByMinutes` | 80/40 分钟两原因 → 降序、`ratio` 与 `cumulativeRatio` 累加到 1 |
| 3 | `unclassifiedNotMergedIntoEquipmentFault` | 未分类 40 分钟不并入 `EQUIP_FAULT` 行（该行仍为 60），单列 `UNCLASSIFIED` |
| 4 | `shortStopsMerged` | 3 条 20 秒 DOWN → 一行「微停」`count=3`、`unclassified.count=0` |
| 5 | `plannedStopReducesAvailable` | `PM` 覆盖 120 分钟 → 可用 −120；`downMinutes` 仍含它（与 OEE 对账）、`downLossMinutes` 不含、帕累托为空、可用性 0 |
| 6 | `noSpansNoAvailability` | 无区间 → `availability=null`、缺口 = 日历、`collectedCount=0`、`note` 有值 |

**`StopReasonTest`（集成，9 例）**

| # | 用例 | 断言 |
|---|---|---|
| 1 | `seedReasonsPresent` | V45 后 8 条种子存在、`PM` planned=true / `EQUIP_FAULT` 为 EQUIP_FAILURE |
| 2 | `createRejectsDuplicateCode` | 同 code 再建（小写也归一）→ `10001` |
| 3 | `updateIgnoresCode` | 改名称成功、`code` 不变（请求体带 code 被忽略） |
| 4 | `removeRejectsWhenReferenced` | 被区间引用 → `30042`，且原因没被删掉 |
| 5 | `removeUnused` | 无引用 → 逻辑删除、列表不再出现 |
| 6 | `assignReasonOnDownSpan` | 补 `equip_fault`（小写归一）落库、`reason_updated_by` 有值；同原因重复补 → `reason_updated_time` 不变 |
| 7 | `assignRejectsNonDownSpan` | RUNNING 区间 → `10001` |
| 8 | `assignRejectsDisabledReason` | 停用原因 → `10001` |
| 9 | `unclassifiedOnlyOpenReasonDown` | 未分类列表只返回 `reason_code IS NULL` 的 DOWN，时长按窗口裁剪 |

`dev_stop_reason` 加进 `PostgresIntegrationTest.KEEP_TABLES`（迁移种子主数据，与 ERP 的 `fin_account` 同理）；本类只造 `TST_*` 前缀的编码，不对表做数量断言（坑 74）。

测试基类沿用（Testcontainers PostgreSQL + Flyway），跑完清 `label=org.testcontainers=true`。

## 7. 自审

**Q1：为什么不把 `reason_code` 直接做成自由文本备注？**
A：备注无法聚合，帕累托做不出来；且现场口径会分裂成「故障/坏了/停机」三种写法。主数据是小成本大收益。

**Q2：为什么不允许修改 `code`？**
A：历史区间只存 code。改 code 要么级联更新区间（可能几万行，且与「区间是事实」冲突），要么历史行变成孤儿。代码是稳定标识，名称才是人读的。

**Q3：被引用的原因为什么不能删，只能停用？**
A：逻辑删除会让历史帕累托里的行失去名称，变成「未知原因」。停用 = 不再可选，但历史仍可解释。

**Q4：`planned=true` 的外部因素（无订单）不计入可用性，会不会让 OEE 虚高？**
A：会，所以 D7 把「闲置」单列并在页面写明「请同时看时间利用率」。这正是 ISO 22400 与 TEEP 的分工：OEE 回答「设备转起来时表现如何」，TEEP 回答「设备到底被用了多少」。MES 没有班次日历，强行算 TEEP 只能拍脑袋（§8）。

**Q5：为什么补录不能改时间？现场有时确实是人工登记的停机。**
A：采集区间是「客观事实」，人工补录的停机应该走「人工区间」——`source=MANUAL` 列已在 V22 预留但本轮不做录入入口（§8）。把「改事实」和「加解释」混在一个接口里，之后没人能说清哪条时间是采集的。

**Q6：微停合并在报表做、不改区间，会不会两次口径不一致？**
A：会，但方向是对的：区间表保持「采集原样」，报表按业务可读性聚合，且阈值是参数（0 可关闭）。如果合并进表，等于永久丢掉原始抖动信息。

**Q7：损失分析的 available/down 口径和 `/equipment-oee` 会不会对不上？**
A：必须能对上。两者都从同一批 span 算，D7 的 `downMinutes` 与 OEE 的「停机」定义一致（`state=DOWN` 且非 planned）。测试 `lossWaterfallIsConsistent` + 手工核对同一窗口两个接口的 `downMinutes` 相等（列入验收项）。

**Q8：`SPEED_LOSS / QUALITY_LOSS` 出现在停机原因里怎么办？**
A：照常计入停机时长（人标的就是停机），但 `note` 提示「该类应为非停机损失」。不给拦截：现场可能真用「质量待判」表示停机等判定，这是合理的。

**Q9：报表窗口跨月/跨年怎么办？**
A：按请求窗口裁剪，跨窗口区间截断（D7-1），不做按天切分。按天趋势是另一个需求（§8），混进来会让瀑布变成 N 条。

**Q10：为什么新开 `collector:stop-reason` 权限，而不是复用 `collector:device`？**
A：主数据维护是「配置岗」，补录是「现场岗」，两者经常不是同一批人。权限拆开成本很低（一次迁移），合起来以后想拆要动角色授权。

**Q11：`equipment-loss` 一次查全部设备的 span，数据量大吗？**
A：30 天窗口、4 台设备、每次状态变化一条，实际几千行以内。若真到几十万行，再按设备分页/预聚合（写入 `dev_state_daily`）——不在本轮提前优化。

**Q12：前端把「补原因」放在 OEE 报表页，会不会让报表页变成写操作页？**
A：会，但这是刻意的：看到「未分类 40 分钟」的当下就想补，跳去别的页面再回来成本更高。写操作只对 `collector:device` 开放，纯报表用户看不到按钮。

## 8. 明确不做（M35）

- 班次/节假日日历与完整 TEEP（无主数据，做了也是假的）
- 人工补录停机区间（`source=MANUAL` 的录入入口）
- PDA 现场补原因
- 安灯呼叫自动写停机原因（D11）
- 按天/按班的损失趋势、按工位的损失分摊
- 设备维护工单/PM 计划（ERP 设备域）
- 降速/质量的独立采集（仍从 OEE 比率推算）
- 微停合并写回区间表

## 9. 交付记录

### 9.1 落地清单

| 层 | 文件 | 说明 |
|---|---|---|
| 迁移 | `yichen-mes-admin/src/main/resources/db/migration/V45__stop_reason.sql` | 建 `dev_stop_reason` + `dev_state_span` 三列 + 两索引 + 权限 `collector:stop-reason`（只 MENU，动态取号）+ role 1 授权 + 8 条原因种子 |
| common | `LossCategory.java` | 7 项损失分类 + `labelOf`（null → 未分类）+ `isEquipmentSide` |
| common | `ErrorCode.java` | 新增 `STOP_REASON_IN_USE(30042)` |
| collector | `entity/DevStopReason.java`、`entity/DevStateSpan.java`（+3 字段） | 主数据实体与区间原因列 |
| collector | `mapper/DevStopReasonMapper`、`DevStateSpanMapper.selectUnclassified/countByReasonCode` | 未分类查询与引用计数 |
| collector | `dto/StopReasonRequest/StopReasonView/SpanReasonRequest/UnclassifiedSpanView/SpanRow` | 接口契约 |
| collector | `service/StopReasonService` + `impl` | 编码正则 `^[A-Z][A-Z0-9_]{1,31}$`、编码不可改、`updateById` 检查 rows、删除被引用抛 30042、补原因只认 DOWN 且同原因幂等 |
| collector | `controller/StopReasonController`（`collector:stop-reason`）、`CollectorSpanController`（`collector:device`） | `/api/v1/collector/stop-reasons`、`/api/v1/collector/spans/{id}/reason`、`/spans/unclassified` |
| report | `dto/EquipmentLossResult.java` | summary / waterfall / pareto / lossByCategory / unclassified / equipmentCount / collectedCount / note |
| report | `service/EquipmentLossCalculator.java` | 纯函数、秒为最小单位、瀑布自洽、帕累托累计按「累计秒数/分母」算（不用 ratio 逐项相加，否则尾项累加停在 99.99%） |
| report | `ReportService.equipmentLoss`、`ReportController#equipmentLoss` | `GET /api/v1/report/equipment-loss`，与 `equipment-oee` 同窗口口径 |
| report | `ReportRepository`（`equipmentSpans` 加 `reason_code`、新增 `stopReasons` / `equipmentCount`） | 一次取区间；report 走 JdbcTemplate，SQL 必须显式 `tenant_id` |
| 前端 | `views/collector/StopReasonPanel.vue`（新，复用 `CrudList`） | 主数据 CRUD + 行内启停用 + 「显示停用」开关（`@change` 要先 `nextTick` 再查，否则查的还是旧 `extraQuery`） |
| 前端 | `views/report/EquipmentLoss.vue`（新） | 区间/设备/微停阈值筛选、6 张指标卡、瀑布表（按 level 缩进、损失行标红）、帕累托（累计占比条）、未分类黄条 + 补原因抽屉 |
| 前端 | `router/index.ts`、`views/layout/Index.vue`、`api/collector.ts`、`api/report.ts` | 新增两条路由、两个菜单项（坑 49 三处同批）、API 封装 |

### 9.2 测试（15 例，全绿）

- `EquipmentLossCalculatorTest`（纯计算，6 例）：瀑布自洽、帕累托降序与累计、未分类不并入设备故障、微停合并、计划停机只扣可用、无区间设备可用性为 null。
- `StopReasonTest`（集成，9 例）：8 条种子、编码重复拒绝、编码不可改、被引用不能删（30042）、无引用可删、补原因落库与幂等、非 DOWN 拒绝、停用原因拒绝、未分类列表只返回无原因 DOWN。
- `PostgresIntegrationTest.KEEP_TABLES` 增加 `dev_stop_reason`（迁移种子主数据，与 ERP 的 `fin_account` 同理），本类只造 `TST_*` 编码、不做数量断言（坑 74）。

### 9.3 真机验收（2026-12-23，`yichen-mes-postgres` + 后端 18081）

1. V45 迁移成功（`now at version v45`），`GET /collector/stop-reasons?includeDisabled=true` 返回 8 条种子，`/auth/me` 的 `permissionCodes` 含 `collector:stop-reason`。
2. 造当天区间（1 台设备 `EQ-M9A`）：RUNNING 60 分 / 设备故障 30 分 / 计划保养 10 分 / 未分类 30 分 / 微停 20 秒 / IDLE 49 分 40 秒，其余为缺口。
3. `GET /report/equipment-loss?from=2026-12-23&to=2026-12-23&equipmentId=…`：日历 522、计划 10、可用 512、down 70、downLoss 60、设备侧 30、外部 0、未分类 30、微停 0、闲置 49、缺口 342、运行 60；瀑布 15 行相加 = 522；帕累托 `EQUIP_FAULT 30 / UNCLASSIFIED 30 / MICRO_STOP 0(20s)`，累计占比 0.4972 → 0.9945 → **1.0**。
4. 与 `/report/equipment-oee` 对账：两边 `downMinutes` 都是 **70**；OEE 的 `idleMinutes` 392 = 缺口 342 + 闲置 49（口径差异已写进 `note`，不让用户看到两个数字不知道为什么）。
5. 补原因：`PUT /collector/spans/9000004/reason {"reasonCode":"equip_fault"}` → `equipmentDown 60 / unclassified 0`；重复补同原因成功且不刷新补录人；对 RUNNING 区间补 → `10001 只有停机区间（DOWN）可以补原因`；`DELETE /stop-reasons/1` → `30042 该原因已被 1 条停机记录使用`。
6. 验收后已还原：删掉 6 条造数区间、把 12-16 那条开区间 `end_time` 复位 NULL、删掉界面回归建的原因，真机恢复 3 条区间 / 8 条原因。

### 9.4 浏览器回归（`yichen-drama/e2e/mes35-loss.mjs`，25 项 0 失败）

登录态用 `/tmp/mes_token_m34.txt` 注入 localStorage（真机密码会随验收改动，token 24h 有效）；无 token 时回退账号密码。覆盖：侧栏两个入口、8 条种子与「计划停机/损失分类」文案、新建（小写编码被归一）、编辑时编码只读、改名、停用后默认列表消失、「显示停用」后回来看得到且状态=停用、再启用、删除、损失页瀑布 15 行与 6 张指标卡、帕累托 3 行、未分类黄条文案、补原因抽屉 2 行、抽屉选原因提交成功、0 pageerror / 0 code≠0。

### 9.5 已知限制

- 没有班次/节假日日历，所以「计划停机」只认主数据里勾了 planned 的原因，不是完整的 TEEP（设计 §8 已列）。
- 报告是「1 台设备 × 窗口」的日历口径：全厂窗口 7 天时，没采集的日子全算缺口，`utilization` 会很低——这是真实情况，不做美化。
- `performanceRaw` 可能远大于 1（真机 1708%）：报工的标准工时按工单量算、采集只覆盖很短时段，两者口径不同；页面展示 `performance = min(1, raw)` 并把 raw 作为提示。
- 微停只在 0 分钟时显示「0 分」，秒数在 `seconds` 里（帕累托行有秒级值），前端暂未展示秒。
