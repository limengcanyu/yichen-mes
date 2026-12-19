# M24-C MRP 落单（净需求 → 工单 / 请购单）设计

> 状态：设计待用户确认
> 前置：M24-A（毛需求，`/sales/open-items`）、M24-B（净需求三源抵减，`docs/mrp-net-demand-design.md`）
> 对标：SAP MD04 计划行 → 计划订单/采购申请（MD01→MD04→MD02/MD03）、用友/金蝶 「MRP 运算结果 → 生成生产订单/采购申请」、Odoo MRP「Replenish 生成 MO/RFQ」

## 1. 背景与目标

M24-A/M24-B 已经能算出「每个物料还缺多少」（净需求 = max(0, 毛需求 − 供给)），但算完只能靠人在工单页、需求汇总页手工各建一次。本组件把这一段闭环：

- 自制件（MAKE）净需求 → 直接生成**工单草稿**（`CREATED`）
- 采购件（BUY）净需求 → 合并成**一张请购单**推给 ERP（复用 M11-C 的开放平台 `POST /purchase/requisitions`）
- 落一次单记一个**批次**（`MR` 单号），可追溯、可重试、可重复提交不重复建单

**验收一句话**：在净需求页点「落单」，缺口 3 个物料一键变 3 张工单草稿 + 1 张 ERP 请购单；再点一次不会多建任何单据；再算一次净需求，缺口变 0。

## 2. 范围

做：
- 落单判定、数量取整口径（不取整）、需求日映射到工单交期
- 自制件工单创建（含 BOM / 工艺路线校验）
- 采购件请购单推送（复用现有端口与适配器）
- 批次表、幂等、重试、部分成功（数据不完整行跳过）
- 净需求页新增「已计划」供给源与「落单」按钮、落单结果弹窗、最近批次列表

不做（明确留到以后）：
- 最小批量 / 固定批量 / 整数倍取整（SAP 的 lot-size key），M24-D 再议
- 时间围栏（planning time fence）、安全库存、预测
- 自动下达（`CREATED → RELEASED`）：落单只到草稿，下达要人做（齐套校验、排程在那边）
- 多级 BOM 的「半成品按层级顺序落单」：一次落单只按当前净需求行各建一张，父件/子件顺序由人保证（M24-A 展开已给出 level，页面按 level 升序展示）
- 修改/撤销已落单的工单（走工单页与请购单作废）

## 3. 落单判定

### 3.1 哪些行可落

一次落单的输入是「**当前净需求快照**」的行集合：

| 条件 | 结果 |
|---|---|
| `netQty == null`（未知，`unknownReason != null`） | **不落单**，结果里列为 `SKIPPED` 并说明「库存/在途未知，先修复数据」 |
| `netQty <= 0`（已满足） | 不在候选内（静默略过，不计入 SKIPPED） |
| `netQty > 0` 且 MAKE | 生成一张工单 |
| `netQty > 0` 且 BUY | 进入请购单行集合 |
| MAKE 行 `routingId == null` | `SKIPPED`「物料 X 无可用工艺路线」，不阻塞其他行 |
| MAKE 行 `bomId == null` | `SKIPPED`「物料 X 无已发布 BOM」，不阻塞其他行 |
| 候选为空 | 整单拒绝 `PARAM_ERROR`「没有可落单的净需求」 |

未知行禁止落单是硬规则：净需求未知时落单必然可能与既有供给重复（采购在途查不到时更危险）。宁可让人先修数据。

### 3.2 数量与日期

- 工单 `planQty` = 该行 `netQty`，**不取整**（4 位小数原样落）。
- 工单 `dueTime` = 该行 `earliestDate`（净需求行的最早需求日）的 `23:59:59`。
- 工单 `planStartTime` / `planEndTime` **留空**：这两个字段归排程（`ApsScheduleService`）写，建单时写死会让排程自我参照。
- `productMaterialId` / `bomId` / `routingId` 取净需求行的值；`bomId` 缺失时用 `BomService.findActiveByProduct` 兜一次。
- `sourceType = 'MRP'`、`sourceOrderNo = <MR 单号>`、`remark = "MRP 落单 <MR单号>，净需求 <netQty> @ <需求日>"`。这三项是「这张工单为什么存在」的唯一线索，必须落。
- 采购件：`RequisitionPushLine.quantity = netQty`、`remark = "MRP 净需求 <netQty>，需求日 <earliestDate>"`、`price` 不传（由 ERP 转单时回退物料采购价）。`requestDate` = 今天。

### 3.3 一物料一单

净需求行本身就是「按物料合并」的结果（M24-A 口径），所以一物料一行一工单。同物料不同需求日的细分不做（不按时间分桶，M24-B 已定）。

## 4. 防重复落单：新增「已计划」供给源（本组件核心）

### 4.1 问题

落单生成的工单是 `CREATED`，而 M24-B 的在制供给只算 `RELEASED / IN_PROGRESS / ON_HOLD` 三态。**草稿工单不进净需求抵减** → 落单后净需求仍是 87，人会再点一次，第二天又 87，工单越攒越多。

### 4.2 解法

给自制件加第二个供给侧：**已计划量 `plannedQty`**。

- `plannedQty`（新，自制件专用）= 该物料 `status IN ('CREATED','SCHEDULED')` 工单的 `Σ max(0, plan_qty − produced_qty − scrap_qty)`
- `wipQty`（原样）= `status IN ('RELEASED','IN_PROGRESS','ON_HOLD')` 的同一算式
- 两者状态集**互斥**，同一张工单永远只落在其中一边
- 净需求公式改为：
  - MAKE：`netQty = max(0, demand − (stock + wipQty + plannedQty))`
  - BUY：`netQty = max(0, demand − (stock + inTransitQty))`（不变）

语义对标 SAP：`plannedQty` 是**计划订单**（planned order，未转生产订单），`wipQty` 是**生产订单**（production order）余量；两者都是「已决定要做的量」，只是成熟度不同。状态流转时量自动从 `plannedQty` 挪到 `wipQty`，供给总额不变：

| 动作 | plannedQty | wipQty | 供给合计 |
|---|---|---|---|
| 落单建草稿 | +87 | — | +87（净需求降为 0） |
| 排程 `SCHEDULED` | 不变 | 不变 | 不变 |
| 下达 `RELEASED` | −87 | +87 | 不变 |
| 完工 `COMPLETED`（`produced_qty` +87） | — | −87（余量 0） | −87，同时 ERP 入库库存 +87 |
| 取消 `CANCELED` | −87 | — | −87（净需求恢复，缺口重新暴露） |

最后一行是设计要点：**取消工单必须让缺口重新出现**，否则取消了也没人补货。`CANCELED` / `CLOSED` 都不计入任何供给。

### 4.3 快照指纹：只做追溯，不做回放（自审第二轮修正）

第一版设计过「快照指纹命中就回放历史批次」，自审时否掉了：**回放会把「缺口恢复」的场景卡死**。

- 计划员把落单生成的工单删了/取消了（真实的操作），缺口重新出现；
- 此时再点落单，净需求与上次快照完全相同 → 若回放，就永远落不了单，功能等于锁死。

所以 `snapshot_hash` 只写库做追溯（同指纹出现多个批次 = 有人反复点过，可排查），**不参与控制流**。防重复只靠 §4.2 的 `plannedQty`：落单后净需求立刻变 0，再点得到的是「没有可落单的净需求」，行为正确且无副作用。

真并发双击（两个请求同时算净需求、都还没提交）理论上能建两套单。概率低、后果可见（工单页能看见重复并手工删），换取的是「删单后能重落」这个刚需，取舍认为划算。若将来要治并发，正确做法是按物料行加锁或落唯一约束，不能靠快照回放。

## 5. 批次、幂等键与重试

- 批次号 `doc_no = MR + yyyyMMdd + 4 位流水`（与 `WO` 单号同一 `nextDocNo` 范式，避免与 3 位流水混排）。
- 请购单推送的 `idempotencyKey = "MES-" + MR 单号`、`externalNo = MR 单号`。ERP 侧 `sys_open_idempotency` 天然去重，**本地回滚后重试同一批次号不会在 ERP 重复建单**（回放首次响应）。
- 重试入口：`POST /mrp/release` 传 `releaseNo`（已失败批次号）→ 复用该单号与幂等键，覆盖该批次的 `status` / `message` / 结果列。不传则新建批次。
- 重试时若该批次已有「成功推送的请购单」（本地记录 `requisition_doc_no` 非空）→ 只补建工单，不再推请购单（避免 ERP 侧白跑一次幂等查询）。

## 6. 失败与部分成功

| 场景 | 处理 |
|---|---|
| 数据不完整（缺工艺路线 / 缺 BOM） | 该行 `SKIPPED`，其他行照常落单，批次 `status = PARTIAL` |
| 全部行 SKIPPED | 批次 `status = FAILED`，`message` 列出全部原因，不写任何单据 |
| 工单创建抛异常（如工艺路线刚被归档） | 整批回滚（本地事务），批次记录 `FAILED`（独立事务写入，便于查原因） |
| 请购单推送失败（ERP 不可用 / 鉴权失败 / 校验拒绝） | **整批回滚**（已建工单一起回滚），批次 `FAILED` + `message` 带 ERP 原文，可用同批次号重试 |
| 请购单推送成功、后续写入批次结果失败 | 不该发生（同事务）；若发生，重试同批次号命中 ERP 幂等，安全 |

原则：**「数据不完整」跳过，不阻塞；「外部系统失败」整批原子回滚**。前者是数据质量问题（点在某个物料），后者是环境问题（整批一起重来）。半个批次成功落库会让「这批到底成了没」无从回答。

## 7. 数据模型（MES V37）

`mrp_release`（落单批次，继承 `BaseEntity`，列必须逐列对齐）：

| 列 | 类型 | 说明 |
|---|---|---|
| id / tenant_id / doc_no / status / version / created_* / updated_* / deleted / remark | 继承 | `status`：`SUCCESS` / `PARTIAL` / `FAILED` |
| from_date / to_date | date | 净需求窗口 |
| snapshot_hash | varchar(64) | 快照指纹（§4.3） |
| make_count / buy_count | int | 成功生成的工单数 / 请购单行数 |
| make_qty / buy_qty | numeric(18,4) | 落单数量合计 |
| work_order_nos | varchar(1000) | 工单号逗号串（一物料一单，通常几条到几十条） |
| requisition_doc_no | varchar(64) | ERP 请购单号（PR…） |
| payload_json | text | 落单明细快照（物料/数量/需求日/工单号/跳过原因），用于追溯与页面展示 |
| message | varchar(500) | 失败原因（ERP 原文截断） |

索引：`uk_mrp_release_doc_no (tenant_id, doc_no)`、`idx_mrp_release_time (tenant_id, created_time desc)`。

不做明细表：一物料一单量级小，`payload_json` + 工单自身 `source_order_no` 双向可查，加明细表只会多两处同步点（M12-I 的教训）。

## 8. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/api/v1/execution/mrp/release` | `exe:workorder` | 落单。body `{from,to,materialIds?,releaseNo?,remark?}`；`materialIds` 空 = 全部可落单行 |
| GET | `/api/v1/execution/mrp/releases?limit=10` | `exe:workorder` | 最近批次列表（页面「落单记录」） |
| GET | `/api/v1/execution/mrp/net-demand` | 不变 | 响应行加 `plannedQty`，统计加 `plannedCount` / `releaseableCount` |

`MrpReleaseResult`：`docNo`、`status`、`skipped[]`（`{materialId, materialCode, materialName, reason}`）、`makeOrders[]`（`{materialId, materialCode, workOrderId, workOrderNo, quantity}`）、`requisitionDocNo`、`buyQty`、`idempotent`。

不在 MRP 落单里改工单状态、不直接调 ERP 写接口（一律经 `PurchaseRequisitionPort`）。

## 9. 前端（`Mrp.vue`）

1. 净需求表加「已计划」列（自制件；采购件显示 `-`），供给列改为「库存 + 在制 + 已计划」三段提示（tooltip 写清口径）。
2. 统计卡加「可落单 N」（`releaseableCount`）。
3. 工具栏「落单」按钮：`releaseableCount == 0` 时禁用；点击弹确认框说明「将生成 N 张工单草稿 + 1 张请购单（M 行）」，确认后调用。
4. 结果弹窗：成功行（工单号可点击跳工单详情）、跳过行（原因）、请购单号。
5. 页签「落单记录」：最近 10 个批次（单号/时间/状态/工单数/请购单号/失败原因）。
6. 落单成功后自动刷新净需求（缺口应变 0）。

## 10. 测试计划（`MrpReleaseFlowTest`，约 10 例）

1. MAKE 净需求 → 工单草稿：数量、`dueTime = 需求日 23:59:59`、`bomId/routingId` 取行值、`sourceType=MRP`、`sourceOrderNo=MR单号`、`planStart/End` 为空
2. BUY 净需求 → 请购单：端口收到 1 次调用、行数与数量、`idempotencyKey = MES-MR…`、`price` 为空
3. **落单后重算净需求**：MAKE 行 `plannedQty` 抵减、`netQty` 变 0（防重复落单的核心断言）
4. `plannedQty` 只算 `CREATED/SCHEDULED`；`RELEASED` 落 `wipQty`；`CANCELED` 两边都不算
5. 状态下移无缝：草稿 → RELEASED 后供给总额不变（planned −X、wip +X）
6. 重复落单：落单后再点 → 抛「没有可落单的净需求」（plannedQty 已抵减）；把工单改 `CANCELED` 后 → 缺口恢复、可再落单成功（新批次号）
7. 未知行（`unknownReason` 非空）→ 进 `skipped`，不建单
8. MAKE 行缺 routingId → 该行 skipped、其他行成功、批次 `PARTIAL`
9. 全部行 skipped → 批次 `FAILED`、无任何单据
10. 请购单推送抛异常 → 整批回滚（工单 0 条）、批次 `FAILED`、`message` 含原因；用同 `releaseNo` 重试成功且只建一套单

## 11. 验收口径（真机）

1. 真机净需求：`MES-E2E-001 87`、`MAT-001 761`、`MAT-002 964`
2. 落单一次 → 3 张工单（2 张 MAKE）+ 1 张 ERP 请购单（`MAT-002 964`），批次 `MR20261219-0001` 状态 `SUCCESS`
3. 再算净需求：三行 `netQty` 全 0、`supplyQty` 各 +落单量
4. 再点落单：拒绝「没有可落单的净需求」（plannedQty 已把缺口抵掉）
5. ERP 侧核对请购单：`PR2026…`，行 1 条 `MAT-002 964`，`external_no = MR 单号`
6. 工单页核对 3 张草稿的 `sourceType=MRP` 与来源单号
7. 浏览器回归：落单按钮 → 结果弹窗 → 刷新后缺口 0 → 落单记录页签（新增 8–10 条断言）

### 11.1 实际验收记录（2026-12-19）

与上面预期口径的**差异**，以及原因：

| 预期 | 实际 | 原因 |
| --- | --- | --- |
| 落单一次 3 张工单（2 MAKE） | **2 张**（分两批各 1 张） | 验收时 `MES-E2E-001` 已被在制 311 + 已计划 182 覆盖（净 0），只有 `MAT-001` 可落单；`MES-E2E-001` 的工单是后一步人为取消后才重落的 |
| 批次 `MR20261219-0001` | `MR202612190001` | 单号规则是 `MR + yyyyMMdd + 4 位流水`，中间不加分隔符（与 `WO` / `PR` 一致） |

真机读数（落单前）：

- `MAT-001` 需求 1025 / 库存 264 / 在制 0 / **已计划 20**（库里原有 SCHEDULED 工单）/ 净 741
- `MES-E2E-001` 需求 510 / 库存 112 / 在制 311 / 已计划 182 / 净 0
- `MAT-002` 需求 1535 / 库存 244 / 在途 327 / 净 964

第一次落单（`from=2026-12-19&to=2026-12-31`）→ `MR202612190001` / `SUCCESS` / make 1 + buy 1：

- 自制：工单 `WO202612190001`，`MAT-001` 741 件，状态 `CREATED`，`sourceType=MRP`、`sourceOrderNo=MR202612190001`、**`dueTime=2026-12-22 23:59:59`**（该物料最早需求日）、`planStartTime/planEndTime` 为空
- 采购：ERP 请购单 `PR20261219-001`，状态 `SUBMITTED`，`external_no=MR202612190001`，`remark=MRP 落单 MR202612190001`，行 `MAT-002 964`（`remark=MRP 净需求 964，需求日 2026-12-22`）；`sys_open_idempotency` 里 `idem_key=MES-MR202612190001`、`api=purchase:requisition`、状态 `SUCCESS`

落单后立刻重算：缺口 0 / 已满足 3 / 未知 0 / 可落单 0；`MAT-001 plannedQty 761`（20 手工 + 741 落单）、`MAT-002 inTransitQty 1291`（327 + 新 PR 未转单 964）。**再点落单返回 `10001 没有可落单的净需求`**。

「不回放」验证：把 `WO202612190001` 置 `CANCELED` → `MAT-001` 缺口恢复 741、`releaseableCount=1` → 再落单得**新批次 `MR202612190002` + 新工单 `WO202612190002`**（buy 0，采购已被在途覆盖）。说明 `snapshot_hash` 只在库里留痕，不拦控制流。

测试：`MrpReleaseFlowTest` 10/10 全绿；MES 全量 **329 例 / 50 类**全绿（分批跑，见 `AGENTS.md` 坑 105）；其中 `MrpNetDemandFlowTest.countsOnlyReleasedWorkOrders` 因「已计划量并入供给」按新口径更新断言（`wipQty` 仍只含 RELEASED/IN_PROGRESS/ON_HOLD，`plannedQty` 单列 SCHEDULED）。

浏览器 20 断言全绿，脚本 `/tmp/pw/browser-m24c.cjs`，截图 `/tmp/m24c-mrp.png`。

## 12. 与既有入口的边界

| 入口 | 口径 | 用途 |
|---|---|---|
| MRP 页「落单」（本组件） | **净需求**（已扣库存/在制/在途/已计划） | 按缺口补，SAP MD04 语义 |
| 需求汇总页「生成请购单」（M11-C） | 毛需求（跨工单汇总需求数量） | 老入口，保留不动 |

两套口径不合并：一个回答「还缺多少」，一个回答「这个月一共要买多少」。文档与页面文案都要写明，避免有人拿毛需求入口做净需求的事。

## 13. 自审记录

自审发现并已解决的问题：

1. **草稿工单不抵减 → 重复落单**（§4）：这是本组件最容易做错的地方，若不加 `plannedQty`，功能上线当天就会堆出一堆重复工单。已改为双供给源，并用 10 例测试锁死。
2. **`plannedQty` 会不会和 `wipQty` 重复计**：状态集互斥（`CREATED/SCHEDULED` vs `RELEASED/IN_PROGRESS/ON_HOLD`），且 `CANCELED/CLOSED` 都不算，已用状态表逐态推演（§4.2）。
3. **工单 `planEndTime` 若写死需求日会与排程打架**：改为只写 `dueTime`（交期），计划起止留给排程（§3.2）。
4. **`SKIPPED` 与 `FAILED` 混用会让「半个批次」无法解释**：数据问题走跳过、外部失败走整批回滚，两条路径都在测试里断言（§6、测试 8/9/10）。
5. **未知行落单有重复风险**：硬性禁止未知行落单（§3.1），并在页面禁用。
6. **重试时 ERP 已建单、本地已回滚**：靠 `idempotencyKey = MES-<MR单号>` 回放，重试复用单号（§5）。
7. **一次落单可能触发几十张工单**：`work_order_nos` 用逗号串 + `payload_json` 兜住，不建明细表（§7）。
8. **多级 BOM 顺序**：一次落单不排序，父件子件同时落（父件工单的领料要等子件完工才有货）。这是有意的：净需求已按「现有供给」算过，分批落只会让人多操作；页面按 level 升序展示，提示「下级件先下达」。
9. **第二轮自审：快照幂等回放会锁死功能**（§4.3）。第一版「命中快照就回放」在「工单被删/取消、缺口恢复」后会让落单永远返回历史结果，等于禁止重落。已改为「指纹只追溯」，防重复只留 `plannedQty` 一道闸，并调整了对应测试与验收断言。

## 14. 待用户确认的取舍

1. **`plannedQty` 作为新列**（推荐）vs 把在制状态集扩到 5 态（简单但语义混淆：`wipQty` 会包含还没下达的草稿）。推荐前者，与 SAP 计划订单/生产订单对齐。
2. **落单只到草稿 `CREATED`**（推荐）vs 直接 `RELEASED`（会绕过齐套校验与排程）。
3. **权限复用 `exe:workorder`**（推荐，零迁移）vs 新增 `exe:mrp:release`（更精确，但要加权限种子与角色绑定）。
4. **不做批量取整**（推荐到 M24-D 再议）。
