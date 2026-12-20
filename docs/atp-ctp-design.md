# M27 交期承诺 ATP / CTP（可承诺量与产能可承诺）

> 状态：设计待确认（MES 单仓组件，ERP 零改动，**无迁移**——纯只读）
> 前置：M24-A/B/F 销售需求与供给口径、M24-C 落单、M25 预测冲销、M26 RCCP 负荷模型
> 对标：SAP **ATP**（Availability Check，`CO09` / `V_V2`「可用量确定」）与 **CTP**（Capable-to-Promise，按产能确认交期）；Oracle ASCP「可用量计算 / 承诺能力」；Odoo 的 `stock.forecasted_product`（可用量预测表，按日滚动）与 `sale.order` 的 `commitment_date`；金蝶/用友的「可用量查询 / 交期承诺」

## 1. 为什么要有这一段

M26 做完之后，计划员能回答「未来两周哪组会爆」，但**销售问的是另一个问题**：

> 「客户要 30 台，10 天交，能不能接？」

现在的答案是「去 MRP 页看缺口，去 RCCP 页看负荷，再自己估一估」——三页三个口径，人工拼出来的日期没人敢签。这一段就把这个问题做成一次点击：

- **ATP**：不动生产计划、只靠现有货 + 在途 + 已落单未完工的产出，最早哪天能交？
- **CTP**：ATP 不够，那就得新做——材料什么时候齐、车间排到哪天？

两者的关系是**先后**：先算 ATP（便宜、几乎必然可行），达标就结束；不达标才进 CTP（贵、要展开 BOM 与产能）。这也是 SAP 的默认行为（先 availability check，CTP 需要显式开启）。

## 2. 范围界定（最重要的取舍）

| 对象 | 做什么 | 不做什么 | 理由 |
|------|--------|----------|------|
| 形态 | **查询服务**：入参「物料 + 数量 + 期望交期」，出参「承诺日 + 卡在哪」 | 不建销售订单、不改任何单据 | 销售订单在 ERP（唯一权威）。MES 若自己建一张「承诺单」，等于造第二份待交量，ATP 立刻自己扣自己 |
| 结果落库 | **不落库**（无迁移） | 不做承诺台账 / 承诺快照 / 承诺审批 | 承诺一旦落库就要有失效机制（改单、插单、设备故障）；随取随算永远与事实一致。要留痕就在 ERP 销售订单行改交期 |
| ATP 供给 | 现有可用量 + **采购在途（按到货日）** + **未结工单按交期余量** | 不用「当前库存够不够」一句话判断 | 「现在 0 件、12-25 到 100」是可承诺的；只看当前库存会把它判成「无货」。SAP 的 ATP 本来就是**按日投影**（`V_V2`） |
| ATP 需求 | ERP 已审核销售订单的**未交行**（按行交期累加占用） | 不把预测（`mrp_demand` FC）算进占用 | 预测不是承诺，把它当占用会让每一单都承诺不出去。预测只影响 MRP 计划，不影响 ATP——与 SAP 一致（PIR 不占用 ATP） |
| 「无日期」供给 | **单列，不进投影** | 不把 null 桶当「无限远」或「当天」 | M24-F 已踩过：null 桶要么被忽略（少算）、要么被当今天（假承诺）。这里的处置是「看得见、不承诺」，并在结果里点名 |
| 安全库存 | **不参与** ATP 扣减，只做「承诺后低于安全库存」提示 | 不用安全库存卡承诺 | 安全库存是 MRP 的投入项（补货触发线），不是销售的围墙。混进来会出现「明明有货但承诺不了」 |
| CTP 深度 | **单层 BOM**：本产品一层展开，子件各自算到位日 | 不递归子件的产能（多级 CTP） | 多级 CTP 要对每层子件配送工单并重排，等于跑一遍完整 APS；中小企业现场不会按这个接单。子件若自制，保守用「现有 + 在途」，并标 `childCapacityIgnored` |
| CTP 产能 | 以 **RCCP 的同一份负荷**为基线，`可用 = max(0, 名义产能 − 已占负荷)`，用 `RcpPlanner.placeForward` 正排 | 不另写一套产能口径、不做工序重叠、不做换型 | 两个页面必须共用一份负荷，否则「RCCP 说这天满、CTP 却往里塞」 |
| 批量 | 一次最多 20 行，**各行独立算** | 不做「批量内相互占量」 | 相互占用需要配货顺序（谁优先），那是销售分配策略，不是承诺查询；硬做会让结果依赖行顺序，无法解释 |
| 权限 | 沿用 `exe:workorder` | 不新增权限种子 | 与 M26 一致，避免再动 ERP 权限表 |

## 3. 口径

### 3.1 ATP：逐日滚动余额投影

对单个物料、单个需求日区间，构造一条按天的余额曲线：

```
projected(d) = onHand
             + Σ 采购在途(bucket.dueDate ≤ d)          // 只算 dated 桶
             + Σ 未结工单余量(工单 due_time ≤ d)         // plan_qty - produced_qty，只算未结
             − Σ 已审核销售未交行(行交期 ≤ d)             // 不含本单（可选排除）
             − qty                                      // 本次要承诺的量
```

- 承诺日 = **最后一个负余额日的次日**（全程 `≥ 0` 则就是起点今天）。
  为什么不是「第一个 `projected(d) ≥ 0` 的日期」：那种写法只保护「到那天为止」，会把**之后**的已承诺需求当成不存在——
  库存 100、第 3 天有一张 30 的已承诺销售行时，承诺今天的 40 会「今天余额 60 ≥ 0」直接通过，实际第 3 天缺 10。
  SAP / Odoo 的可用量曲线都不允许为负，本段按后者实现（实现期修正，见 §12.2 Q9）。
- 区间起点 = 今天，终点 = `max(期望日, 今天) + ATP_HORIZON(90 天)`，超过则 `feasible=false, binding=BEYOND_HORIZON`。
- **未指定交期的在途与工单**：不进曲线，汇总成 `undatedSupply`（数量 + 来源类型），在结果里单独展示——它可能今天就到，但系统不知道，不能拿来承诺。
- **工单只算「有 `due_time` 且未结」**：真机 19 张未结工单没有交期（M26 验收已发现），这些进 `undatedSupply` 的 `WORK_ORDER` 档，并给出计数，提示先把交期补上。

### 3.2 CTP：材料齐套日 → 有限产能正排

1. **展开一层 BOM**（按 `base_bom` 启用版本），每行的需求量 = `qtyPer × (1 + lossRate) × 承诺数量`（与 MRP 展开同式）。
2. 每个子件算 **ATP 到位日**（同一套投影，但需求侧只算该子件自身的已承诺占用），取所有子件的**最大到位日**为 `materialReadyDate`。
   - 子件「无在途、无库存、也未维护提前期（`lead_time_days = 0`）」时，不给假日期：标 `unreliable=true`，并把该子件列入 `materialWarnings`。
   - 自制子件（有 `base_bom` 头）= 也只看现有 + 在途，`childCapacityIgnored=true`（见 §2）。
3. **工序工时**：取产品 `routing` 的工序，`minutes = max(1, ceil(qty × std_minutes))`；`std_minutes` 空则回退 `yichen.mes.aps.default-operation-minutes`（默认 60）。
4. **有限产能正排**：`start = max(今天, materialReadyDate)`，`Capacity(type, date) = max(0, 名义产能 − 已占负荷)`，其中「已占负荷」= M26 RCCP 的负荷视图（A 源净需求 + B 源未排程工单，可只算 B 源，见 §10 Q4）。`placeForward` 的 `latest` = CTP 完工日 = 承诺日。
5. **失败兜底**：正排 365 天仍装不下（资源组日历全 0 / 无工位）→ `feasible=false, binding=CAPACITY, reason=NO_CAPACITY`，并点名资源组。

### 3.3 结论怎么读（`binding`）

| `binding` | 含义 | 页面怎么说 |
|-----------|------|-----------|
| `DUE_DATE_OK` | 不改计划、期望日当天就能交 | 「可按期」 |
| `STOCK` | ATP 在期望日之后才凑够 | 「库存/在途要等到 X」 |
| `MATERIAL` | 材料 Y 要到 X 才齐（CTP） | 「卡在材料 MAT-002 12-25 到货」 |
| `CAPACITY` | 材料齐了，但要排到 X 才做得完（CTP） | 「卡在车工组，要排到 X」 |
| `BEYOND_HORIZON` | 90/365 天窗口内都给不出日期 | 「窗口内无法承诺，请人工确认」 |

一条结果必须能回答「为什么是这个日期」，所以 `binding` 之外还要带 `bindingDetail`（一句话 + 具体单号/资源组）。

### 3.4 参数与上限

| 参数 | 默认 | 说明 |
|------|------|------|
| `ATP_HORIZON` | 90 天 | ATP 投影窗口，超出即 `BEYOND_HORIZON` |
| `CTP_HORIZON` | 365 天 | 由 `RcpPlanner.MAX_SEARCH_DAYS` 兜底 |
| `MAX_LINES` | 20 | 单次批量行数上限 |
| `default-operation-minutes` | 60 | 复用 `yichen.mes.aps.default-operation-minutes` |

## 4. 接口契约

`POST /api/v1/execution/atp/check`（权限 `exe:workorder`；POST 因为入参是结构化的，不是资源查询）

```json
{
  "mode": "AUTO",
  "excludeSalesItemId": null,
  "lines": [
    { "materialId": "2132781512817397761", "qty": 30, "requestDate": "2026-12-30" }
  ]
}
```

`mode`：`AUTO`（先 ATP 后 CTP，默认）/ `ATP_ONLY` / `CTP_ONLY`。

```json
{
  "mode": "AUTO",
  "horizon": { "atpDays": 90, "ctpDays": 365 },
  "lines": [
    {
      "materialId": "…", "materialCode": "MAT-001", "materialName": "…", "unit": "台",
      "qty": 30, "requestDate": "2026-12-30",
      "promiseDate": "2026-12-25",
      "feasible": true,
      "onTime": true,
      "binding": "STOCK",
      "bindingDetail": "现有 0，靠 12-25 到货的 100 件采购在途",
      "atp": {
        "promiseDate": "2026-12-25",
        "onHand": 0, "undatedSupplyQty": 0,
        "projection": [ { "date": "2026-12-25", "supply": 100, "demand": 30, "balance": 70 } ]
      },
      "ctp": null,
      "undatedSupply": [ { "source": "PURCHASE_IN_TRANSIT", "qty": 40, "docNo": "PO20261220-001" },
                         { "source": "WORK_ORDER", "qty": 20, "docNo": "WO202612180007" } ],
      "materialWarnings": [],
      "notes": []
    }
  ]
}
```

CTP 结果结构：

```json
"ctp": {
  "materialReadyDate": "2026-12-24",
  "promiseDate": "2026-12-29",
  "steps": [ { "seq": 10, "name": "总装", "stationType": "ASSEMBLY",
               "slices": [ { "date": "2026-12-26", "minutes": 480 },
                           { "date": "2026-12-29", "minutes": 120 } ] } ],
  "materials": [ { "componentCode": "MAT-002", "requiredQty": 30, "readyDate": "2026-12-24",
                   "source": "IN_TRANSIT", "unreliable": false } ],
  "unassigned": [ { "seq": 20, "stationType": null, "reason": "NO_STATION_TYPE", "minutes": 300 } ]
}
```

要点：
- **`promiseDate` 永远有值**（要么是能给的最早日期，要么 null + `feasible=false`），不是「能/不能」布尔——销售要的是一个日子。
- `atp.projection` 只回**发生变化的日期**（供给到货日、需求占用日、承诺落点），不是 90 行全给，否则页面表格噪音大于信息。
- `undatedSupply` / `materialWarnings` / `unassigned` 都是「必须点名」的集合，不允许静默丢（与 M26 的 `unassigned` 同一条原则）。

## 5. 落点（文件清单）

| 文件 | 作用 |
|------|------|
| `execution/atp/AtpProjector.java` | 纯静态：余额投影，`project(supply, demand, onHand, qty, from, horizon)` → 承诺日 + 变化点 |
| `execution/atp/CapacityLoadView.java` | 从 M26 的负荷计算抽出「资源组 × 日期 → 已占分钟」，供 RCCP 与 CTP 共用（**M26 内部改为调用它，口径只留一份**） |
| `execution/dto/AtpCheckRequest.java` / `AtpCheckLine.java` | 请求 |
| `execution/dto/AtpCheckResult.java` / `AtpLineResult.java` / `AtpProjectionPoint.java` / `CtpResult.java` / `CtpStep.java` / `CtpMaterial.java` / `UndatedSupply.java` | 响应 |
| `execution/service/AtpCheckService.java` + `service/impl/AtpCheckServiceImpl.java` | 编排：ATP → 必要时 CTP |
| `execution/controller/AtpController.java` | `POST /api/v1/execution/atp/check` |
| `yichen-mes-ui/src/views/execution/AtpCheck.vue` | 页面 |
| `yichen-mes-ui/src/api/execution.ts` | `atpApi.check(body)` |
| 路由 + 菜单 | `/execution/atp-check`，title「交期承诺」，permission `exe:workorder` |

复用（不改）：`SalesDemandPort`、`MaterialStockSummaryPort`、`MaterialInTransitDatedPort`、`BomService`、`RcpPlanner`、`base_operation` / `base_station` / `base_calendar`。

## 6. 前端

单页 `/execution/atp-check`：

- 上：多行输入（物料下拉 + 数量 + 期望交期 + 删除行），「+ 加一行」，「查询」。
- 中：结果表——物料 / 数量 / 期望 / **承诺日**（早于期望绿、晚于期望红、null 灰）/ 结论（`binding` 中文）/ 一句话原因。
- 下：点行展开三张子表：ATP 投影（变化点）、CTP 工序（日期 × 资源组 × 分钟）、材料齐套（子件 / 需求量 / 到位日 / 来源）。
- 顶部提示条：「未指定交期的供给 N 笔 / 材料提前期未维护 M 个」——这些会让承诺偏乐观/偏悲观，必须让用户看见。
- CSV 导出（按结果行，裸数字）。

## 7. 测试

**纯函数** `AtpProjectorTest`（8 例）：现有够 / 靠单笔在途 / 多笔在途累加 / 已承诺占用推迟承诺日 / 承诺量为 0 / 窗口内不可行 / 变化点去重 / 需求空。

**集成** `AtpCheckFlowTest`（**实做 18 例**，真实 PG16 + Testcontainers，stub 三个端口）：
1. 现有量足够 → `DUE_DATE_OK`、`onTime=true`；
2. 现有 0 + 12-25 到 100 → 承诺日 12-25、`binding=STOCK`；
3. 已承诺销售行占掉库存 → 承诺日推迟；
4. `excludeSalesItemId` 排除自身 → 承诺日回到期望日；
5. 无交期在途 → 进 `undatedSupply`、不影响承诺日；
6. 未结工单有交期 → 参与供给；无交期 → 进 `undatedSupply`；
7. `ATP_ONLY` 不可行时 `ctp=null`；
8. CTP：材料齐套晚 → `binding=MATERIAL`、`promiseDate` 跟着材料日；
9. CTP：材料齐备但产能紧 → `binding=CAPACITY`、`promiseDate` 晚于材料日；
10. CTP：工序无 `station_type` → 进 `unassigned`、`feasible=false`；
11. 批量 21 行 → 10001；跨度超窗口 → `BEYOND_HORIZON`。

实做时补的 7 例（覆盖 §12.2 的四条修正与两个边界）：空行被拒 / mode 非法被拒 / 多行独立评估互不占量 /
`CTP_ONLY` 不被 ATP 短路 / 材料不齐时齐套日为 null / 子件完全无供给并点名 / 工单余量按交期供且无交期单列。

## 8. 真机验收

- 用真机 MAT 主数据 + 已有销售订单/在途/工单，构造三种场景（有货 / 等在途 / 要排产）各一次，与手工逐单核算对比。
- 交叉验证：**CTP 的 `promiseDate` 不能在 RCCP 已标 100% 超载的格子之前**（同一份负荷口径的自证）。
- 浏览器回归（Edge headless + Playwright-core）：结果表着色、展开三表、提示条、CSV、`pageerror` 为空。

## 9. 明确不做

- 不做销售订单/报价单/承诺台账（ERP 的事）。
- 不做多级 CTP（子件不递归产能）。
- 不做批量内相互占量、不做优先级配货。
- 不做「按仓库 / 按批次的可用量」（当前 ATP 是物料级总量；ERP 的 `stock-summary` 也是物料级）。
- 不做安全库存参与、不做预测参与。
- 不做 ATP 结果缓存、不做历史承诺达成率报表。
- 不做「承诺后自动生成工单/采购申请」（M24-C 落单已经是那条路）。

## 10. 自审

**Q1：为什么不做成「ERP 里点一下」？**
ATP 的供给里有采购在途（ERP 有）、工单产出（MES 有）、产能（MES 有）。任一系统单独做都会缺一半，反而更糟。放 MES 是因为「产能」不可替代，且 MES 已经有 ERP 三个端口的读权限。若将来 ERP 要自己做 ATP，就把它做成 MES 的开放接口。

**Q2：ATP 为什么不算安全库存？**
安全库存是「为波动留的缓冲」，MRP 用它触发补货。若 ATP 也扣它，会出现「库房 100 件、安全库存 100、客户要 10 件却承诺不了」——现场会直接把安全库存改成 0。SAP 的 ATP 同样不含安全库存（那是 MRP 净需求的输入）。

**Q3：为什么供给要分「有日期」和「无日期」，不能都给个日期？**
M24-F 已经证明：硬给日期就是编数据。null 桶按今天算 → 假承诺（明天交不出）；按无限远算 → 等于没有（本可承诺的单被拒）。唯一诚实的做法是「列出来、不参与承诺、让计划员去补交期」。

**Q4：CTP 的负荷基线要不要含 A 源（MRP 净需求）？**
**不含**。A 源是「还没落单的需求」，一旦用它做 CTP 基线，同一批需求会被重复计入（A 源压一次 + 新单再压一次），承诺日偏悲观；而 A 源本身会因为新单落单而消失。**B 源（已落单未排程）必须含**，那是真实要占的产能。所以 `CapacityLoadView` 对 CTP 只取 B 源，对 RCCP 仍取 A+B。这是本段最容易做错的一处，写进验收第 2 条交叉验证。

**Q5：CTP 正排为什么不用 APS 的排程引擎？**
APS 是「把已有工单排进具体工位」，要落 `wo_schedule_plan`；CTP 是「回答一个假设」。跑一次 APS 会改数据、会互相干扰，而且 APS 是工位级、CTP 只需要资源组级。用 `RcpPlanner.placeForward` + 剩余产能是最小可解释实现。

**Q6：`promiseDate` 早于 `requestDate` 有意义吗？**
有。客户说「10 天交」，系统算出「5 天就能交」——这是销售提前收款的谈判筹码。给 `earlierPossible` 而不是把日期顶到期望日，是 Odoo 与 SAP 都这么做的地方。

**Q7：批量为什么不做相互占量？**
若做，结果会依赖行的先后顺序（第一行占掉库存、第二行就没货），而页面上的行顺序是用户随手加的。要么引入优先级字段（销售分配策略），要么不做。M27 选不做，并在界面明确「各行独立评估」。

**Q8：`undatedSupply` 会不会让用户误以为「马上能交」？**
所以它**不进** `promiseDate` 的计算，且在提示条与明细里都标「无交期，未计入承诺」。宁可让用户追问一次，也不要给一个系统自己都不信的日期。

## 11. 交付节奏

1. 设计文档（本文件）→ 自审 → 用户确认；
2. 后端：`AtpProjector` + `CapacityLoadView`（含 M26 改造）+ DTO + Service + Controller；
3. 测试：`AtpProjectorTest` 8 + `AtpCheckFlowTest` 11；
4. 前端：页面 + API + 路由 + 菜单 + CSV；
5. 真机三场景 + 交叉验证 + 浏览器回归；
6. 文档同步（本文件 §12 验收记录 + 两仓 AGENTS.md + ERP `progress-log.md`）→ 提交推送。

## 12. 验收记录

### 12.1 实测结果（2026-12-20）

| 项 | 结果 |
|----|------|
| 纯函数单测 `AtpProjectorTest` | **8/8**（现有够 / 单笔在途 / 多笔累加 / 已承诺需求不透支 / 零承诺 / 超窗口 / 同日合并 / 逾期归起点） |
| 集成测试 `AtpCheckFlowTest` | **18/18**（校验 3 + ATP 7 + CTP 6 + 多行独立 + CTP_ONLY 不短路 + 齐套日不给假值） |
| M26 回归 `RcpPlannerTest` / `RoughCutCapacityTest` | 9/9、11/11（`poolCapacity` 公式被抽出复用，RCCP 数值不变） |
| 全量回归 | 见 MES `AGENTS.md` 的测试数（一次跑完，0 失败 0 跳过） |
| 浏览器回归 `/tmp/pw/browser-m27.cjs` | **31/31**，无 console error、无 `pageerror`、无错误提示条 |
| 截图 | `docs/images/m27-atp.png` |

真机造数（ERP 库存 MAT-001=264、MAT-002=244；MES `BOM-MAT001` 子件 MAT-002 用量 1；工序 OP10 冲压 `ASSEMBLY` 2 分钟；工位 ST-M9A capacity 2、日历 CAL-4H「周一~周五 240 分钟」）：

1. `AUTO` MAT-001 × 10、期望 +5 天 → `promiseDate=今天`、`DUE_DATE_OK`、文案「现有 264 已可满足，承诺后最低余额 244」；`undatedSupplyQty=53`（2 条无交期供给被单列）。
2. `CTP_ONLY` MAT-001 × 243 → 材料齐套日 = 今天（子件 243 全在现有里）、工序 486 分钟被拆成 `2026-12-29 480 + 2026-12-30 6`、`binding=CAPACITY`、承诺 2026-12-30。**为什么 12-21~12-28 一天都不用**：RCCP 里 ASSEMBLY 这些天已超载（最后一个超载日 2026-12-28），静态剩余产能为 0。
3. `AUTO` MAT-001 × 5000 → 子件需求 5000 超过任何供给 → `feasible=false`、`binding=MATERIAL`、`materialReadyDate=null`、点名「材料 MAT-002 在窗口内没有任何供给」。
4. `ATP_ONLY` 同量 → `BEYOND_HORIZON` 且 `ctp=null`（不碰产能）。
5. 21 行 → `10001`；未登录 → `10002`。

交叉验证（同一份 B 源负荷自证）：CTP 承诺日 2026-12-30 **不早于** RCCP 最后一个超载日 2026-12-28；CTP 占用的 2026-12-29 / 12-30 在 RCCP 里都是**未超载**的空天。
这条断言的第一版写成「CTP 占用的每天在 RCCP 里都有负荷」，结果失败——超载格代表「那天装不下」，不是「那天之后也满」，CTP 只能捡 RCCP 没占满的天，见 §12.2 Q11。

### 12.2 实现期修正（设计文档与代码不一致时以本节为准）

| # | 原设计 | 改为 | 原因 |
|---|--------|------|------|
| Q9 | 承诺日 = 第一个 `projected ≥ 0` 的日期 | 承诺日 = **最后一个负余额日的次日** | 前者会把后续已承诺需求当不存在，方案见 §3.1 |
| Q10 | `CTP_ONLY` 只是「允许跑 CTP」 | `CTP_ONLY` **跳过 ATP 提前返回**，强制跑一遍产能 | 否则现有量够时用户选了「强制按产能推」却看不到任何产能结论 |
| Q11 | 材料不齐时 `materialReadyDate` 仍填今天 | 置 `null` | 「今天齐套但排不出来」是误读，材料根本没齐 |
| Q12 | 现有量够时靠「第一个点无供给无需求」判断 | 用 `minBalance ≥ 0` 判断 | 第一个点的 demand 往往就是本次承诺量本身，按它非零判断会输出「靠新增供给补齐」的假话（真机踩到） |

`earlierPossible`（§3.1 早期草稿）**未实现**：承诺日只是「最早能交」，销售要做「客户提前要」需要的是另一套建议，不在本段范围。
