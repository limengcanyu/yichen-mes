# M9-B 设备实时 OEE（采集口径）设计

> 对标基线：SAP PM/OEE 与 OEE 行业标准（ISO 22400 / API 881）。
> ISO 22400 的设备口径是「时间驱动」：可用性看设备真实运行与停机时间，不看工单时间窗。
> 一期报表的 OEE 是「工单口径」近似（`OeeCalculator` 注释里写明是占位），
> 本设计用 M9-A 采集到的设备状态把可用性换成真实时间，工单口径保留不动，两套并存互相对照。

## 1. 问题

现有 `OEE 分析` 页面（`/report/oee`）的可用性 =（任务时间窗 − 异常停机）/ 任务时间窗，有两个硬伤：

1. **任务时间窗不是设备运转时间**：任务挂了三天但设备只干了两小时，可用性仍接近 100%；
2. **停机只认异常事件**：设备空转、待料、换型导致的可用性损失完全看不见，OEE 虚高。

M9-A 已经能把 `STATE=RUNNING/IDLE/DOWN` 信号打进来（`dev_signal`），现在需要把它变成**时间区间**，才能算真实可用性。

## 2. 边界

**做**
- 新增设备状态区间表 `dev_state_span`：状态变化即关闭旧区间、开新区间；
- 设备口径 OEE 接口：可用性/性能/质量/OEE + 运行/停机/闲置时长 + 停机次数；
- `/report/oee` 页面加「工单口径 / 设备口径」页签；
- 采集信号 `STATE` 落区间（复用 M9-A 的 `handleState`）。

**不做（记入待办）**
- 停机原因分类（换型/待料/故障/保养）——需要设备侧推原因码或人工补录，一期不做；
- 计划停机日历（班次、午休、周末）——没有班次主数据，先按「区间内全部时间」算，IDLE 视作计划停机；
  副作用是「设备一天只跑 8 分钟」时可用性仍为 100%，因此额外输出**时间利用率**（运行 / 窗口）用于识别长期空转；
- 设备口径的成本/能耗指标；
- 历史回补：`dev_state_span` 只从上线时刻开始积累，之前的时间按「无数据」处理。

## 3. 数据模型（V22）

```sql
CREATE TABLE dev_state_span (
    id BIGINT PRIMARY KEY,                 -- 雪花
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32), status VARCHAR(16), version INT,
    equipment_id BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,            -- RUNNING / IDLE / DOWN
    start_time TIMESTAMP NOT NULL,
    end_time TIMESTAMP,                    -- NULL = 仍在进行（开区间）
    source VARCHAR(16) DEFAULT 'SIGNAL',   -- SIGNAL / MANUAL
    created_by BIGINT, created_time TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE INDEX idx_dev_state_span_eq ON dev_state_span (tenant_id, equipment_id, start_time DESC);
-- PG 额外：同一设备只能有一条开区间
CREATE UNIQUE INDEX uk_dev_state_span_open ON dev_state_span (tenant_id, equipment_id) WHERE end_time IS NULL;
```

**为什么单独建表而不是查询时从 `dev_signal` 现推**：
- 信号流水只记「变化时刻」，每算一次 OEE 都要把区间全部重排一遍，跨月查询会扫几十万行；
- 区间是「状态机产物」，落表后可以退化成一条 `SUM(duration)`，也能给后来的停机原因分析直接挂外键；
- 代价是多一次写入与一致性维护，一期信号量很小（每次状态变化一行）。

**H2 测试库差异**：H2 不支持 `WHERE` 部分唯一索引，测试 `schema.sql` 里只建普通索引（与之前 `uk_*` 的处理一致），唯一性靠代码保证。

## 4. 写入：状态信号 → 区间

在 `CollectorSignalServiceImpl.handleState` 里追加，顺序固定：

1. 读该设备当前开区间（`end_time IS NULL`）；
2. **同状态连续信号**：什么也不做。开区间本身没有 `end_time`，无需「顺延」；若真的写 `end_time=信号时间` 反而会把区间闭合，下一条同状态信号又会新开，切出一堆碎片行；
3. **状态变化**：关闭旧区间（`end_time = 信号时间`），插入新区间（`start_time = 信号时间`）；
4. 没有开区间（首次上线）：直接插入新区间，`source=SIGNAL`。

区间写入与设备状态更新在同一个 service 方法内，不包事务（与 M9-A 冲账同理：状态更新失败只需重推信号，不能因为区间写失败把已落库的信号回滚）。

## 4.1 实现落地差异（写完代码回填）

| 设计写法 | 实际实现 | 原因 |
|---|---|---|
| 同状态信号「顺延 end_time」 | no-op，不碰区间 | 开区间无 end_time，写值等于闭合，会造成碎片 |
| 只有可用性/性能/质量 | 额外输出 `utilization = run / 窗口分钟` | 闲置不计入可用性，需要另一个指标暴露空转 |
| 汇总行 | 按合计分钟与合计数量重算，不做行内平均 | 两台设备可用性 100%/0% 平均成 50% 会掩盖最差那台 |
| 设备列表来源 | 有区间 ∪ 有报工的设备，纯无数据设备不出行 | 避免整屏 0% 噪音 |

## 5. 计算口径

查询窗口 `[from, to]`，对每台有采集数据或在窗口内有报工的设备出一行。

| 指标 | 公式 | 说明 |
|---|---|---|
| 运行时长 `runMinutes` | Σ 裁剪到窗口的 RUNNING 区间 | |
| 停机时长 `downMinutes` | Σ 裁剪到窗口的 DOWN 区间 | |
| 闲置时长 `idleMinutes` | Σ 裁剪到窗口的 IDLE 区间 + 无任何区间的窗口时间 | 无数据按 IDLE 处理，避免把「没采集」算成「满负荷」 |
| 负荷时间 `plannedMinutes` | `runMinutes + downMinutes` | 不含 IDLE（视作计划停机），对齐 ISO 22400 的 Planned Production Time |
| 可用性 A | `runMinutes / plannedMinutes` | 负荷时间为 0 → `null` |
| 理想产出时间 `idealMinutes` | Σ（该设备窗口内报工合格数 × 工序标准工时） | 标准工时取 `base_operation.std_minutes` |
| 性能 P | `min(1, idealMinutes / runMinutes)` | 与工单口径一致封顶 100%，原始值另给 `performanceRaw` |
| 质量 Q | `合格 /（合格 + 报废）` | 取该设备窗口内的 `wo_work_report` |
| OEE | `A × P × Q` | 任一项为 null 则 OEE 为 null，前端显示「—」 |
| 停机次数 | 窗口内 DOWN 区间条数 | 辅助判断「小停机多」还是「一次长停」 |

**裁剪规则**：区间与窗口求交；开区间（`end_time IS NULL`）按 `min(now, to)` 收口。

**产出归属**：按 `wo_operation_task.equipment_id` 归属，时间取 `wo_work_report.reported_at`。采集自动报工时 `reported_at` 是**冲账时刻**（攒批后统一提交），不是真实产出时刻——性能指标因此有系统性偏差，页面注脚要写明，二期由信号时间归集解决。

## 6. 接口与页面

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/report/equipment-oee?from=&to=&equipmentId=` | 设备口径 OEE，返回 `summary` + `rows` |
| GET | `/api/v1/report/equipment-spans?equipmentId=&from=&to=` | 设备状态区间（页面「明细」抽屉用） |

返回结构：

```json
{
  "from": "2026-12-01", "to": "2026-12-16",
  "summary": { "runMinutes": 0, "downMinutes": 0, "idleMinutes": 0,
               "availability": 0.0, "performance": 0.0, "quality": 0.0, "oee": 0.0 },
  "rows": [
    { "equipmentId": 1, "equipmentCode": "EQ-M9A", "equipmentName": "采集验收设备",
      "runMinutes": 120, "downMinutes": 20, "idleMinutes": 40, "plannedMinutes": 140,
      "availability": 0.8571, "performance": 0.6667, "quality": 0.8, "oee": 0.4571,
      "performanceRaw": 0.6667, "downCount": 1, "goodQty": 8, "scrapQty": 2,
      "dataSource": "COLLECTOR" }
  ],
  "note": "可用性取设备采集的真实运行/停机时间；无采集区间的时段按闲置计入"
}
```

`dataSource` 三种：`COLLECTOR`（窗口内有状态区间）、`REPORT_ONLY`（有报工无状态数据，只给产出与质量）、`NONE`（两者都没有，不出行）。

页面：`/report/oee` 顶部加 `el-tabs`「工单口径 / 设备口径」，设备口径为表格 + 汇总卡片 + 行「明细」抽屉（拉 `equipment-spans` 展示状态时间轴）。复用 `rpt:oee` 权限，不新增权限种子。

## 7. 测试

`EquipmentOeeTest`（report 模块纯计算 + 一个接口用例）：
1. 纯计算：RUNNING 60 / DOWN 20 / IDLE 40，合格 8 报废 2，标准工时 5 分钟 → `A=0.75、P=0.6667、Q=0.8、OEE=0.4`
2. 区间裁剪：span 00:00–02:00 落在窗口 01:00–03:00 内 → 只计 60 分钟
3. 开区间收口：`end_time=null` 的 span 按 `min(now,to)` 计算
4. 无采集数据但有报工 → `dataSource=REPORT_ONLY`、`availability=null`、`oee=null`
5. 区间为 0 → 全部 null，不抛异常、不出 `NaN`
6. 接口：`GET /report/equipment-oee` 返回 200 且 `code=0`

`CollectorSignalServiceImpl` 侧补 3 例到 `CollectorSignalTest`：
7. DOWN → RUNNING：产生 2 条 span，第一条 `end_time` 非空
8. 连续两次 RUNNING：只有 1 条 span，且 `end_time` 被顺延
9. 首次上线直接 RUNNING：插入 1 条开区间

## 8. 验收标准

- `mvn test` 全绿（129 → 约 138）；`npm run build` 通过
- 真机：`EQ-M9A` 推 `RUNNING → DOWN → RUNNING`，库内 3 条 span 首尾相接（前一条 `end_time` = 后一条 `start_time`）；设备报工 3 件后调 `/report/equipment-oee`，该设备行 `runMinutes > 0`、`dataSource=COLLECTOR`、`quality` 与报工一致
- 浏览器：OEE 页切「设备口径」能看到设备行、可用性/性能/质量/OEE 四列与「明细」抽屉，0 `pageerror`

## 9. 风险与取舍

- **无数据按 IDLE 计**：新接设备或断线时会拉低可用性。这是刻意的——把「没数据」当「满负荷」会让 OEE 假高，宁可显性变差再补采集。
- **性能指标时间错位**：采集报工是攒批冲账，`reported_at` 晚于真实产出；只要批量和超时不大（默认 10 件 / 60 秒），偏差在可接受范围，页面注脚明示。
- **标准工时不维护就没性能**：`base_operation.std_minutes` 为空时 `idealMinutes=0`，性能算不出来（返回 null 而不是 0），避免误导。
- **不做班次日历**：负荷时间包含夜班/周末，MES 里设备连轴转的场景结论仍成立，但两班制工厂的可用性会偏低。二期上「班次 + 计划停机日历」后再校准。
- **`dev_state_span` 无限增长**：一台设备一天最多几次状态变化，年增万级，PG 完全扛得住；后续要归档再按 `start_time` 分区。
