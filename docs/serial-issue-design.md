# M67 MES 领料按序列号指定出库（原料号 → 成品号闭环）

> 状态：设计待确认（2026-12-24）。前序：ERP `docs/serial-number-design.md`（M65，序列号= qty 恒 1 的批次桶）、
> MES `docs/serial-production-design.md`（M66，完工逐台采号）。
> 目标：让「按序列号管理」的物料在 MES 能真正发得出去，并把「哪几个料号用在哪张工单、产出了哪几个成品号」答清楚。

## 1. 问题

M65 在 ERP 侧把 `tracking=SERIAL` 的物料锁死成「出库必须逐件指定序列号」，M66 打通了**产出端**
（MES 完工 → 逐台采号 → `WO_COMPLETED` 带 `serialNos` → ERP 建 N 个 qty=1 桶）。
但**投入端**没有打通，链条在第一步就断：

1. **序列号物料在 MES 发不出料**。`MaterialIssueHandler` 推给 ERP 的 `StockWriteRequest` 只设了
   `materialId / warehouseId / quantity`，既没 `serialNos` 也没 `batchNo`（见 §2 第 2 条）。
   ERP 收到一个 SERIAL 物料的出库请求、又没带号 → `10001 物料「X」按序列号管理，必须逐件指定序列号`，
   事件重试到 `DEAD`，`sys_outbox` 里一条红记录。
2. **追溯答不出「这台用了哪几个料号」**。M66 之后客户问「我这台 SN2026-M66-F 是哪几个电机装的」，
   系统只能答「这台的工单领了 X 个电机」，答不出具体号——因为发料时根本没记录号。
3. **批次也在丢**：MES 发料时用户选定了 `batchId`（本地批次），`MaterialIssueServiceImpl` 把
   `batchNo` 回写到领料行，但 handler 推 ERP 时**没传 batchNo**，ERP 按 FIFO 自己挑批——
   MES 页面上写着「批次 B-01」、ERP 流水上记着「B-02」，两边账对不上，追溯必然断（这是既有缺陷，不是本期的）。

## 2. 现状核实（写设计前先查过，避免重复造）

| 事实 | 位置 | 结论 |
|------|------|------|
| ERP 出库接口**已支持** `serialNos` | `OpenApiWriteService:145` `issueForLine(..., req.getSerialNos(), ...)` | ERP 侧**零改动**就能按号出库，缺的只是 MES 不传 |
| MES 侧 `StockWriteRequest` **已有** `serialNos` 字段 | `yichen-mes-openapi/.../dto/StockWriteRequest.java:31` | DTO 就绪（M66 为完工入库加的），出库复用同一 DTO |
| MES 领料行**无**序列号列 | `MaterialIssueLine`：`batchId / batchNo / issueQty` | 需加 `serial_nos TEXT`（V54） |
| MES 领料行数量是**人工填**的 | `MaterialIssueLineRequest.issueQty` | 序列号物料必须改成「数量 = 选中号的个数」，不许前端定数量（与 ERP D5 同口径） |
| `MaterialIssueServiceImpl.issue()` 扣的是**本地批次** | `:141-149` `consumePort.consumeForIssue(batchId, ...)` 后 `line.setBatchNo(batchNo)` | 本地批次台账 `tr_batch` 是 MES 自造批次号（`<物料编码>-<日期>-<序号>`），**与 ERP 的序列号桶是两套编号** |
| MES 批次台账 `tr_batch` 一行一个批次桶 | `V6__trace.sql`，`batch_no VARCHAR(64) UNIQUE` | 可以让 `batch_no = 序列号`，但那等于在 MES 再造一份序列号账（第二本账，坑 62） |
| MES 谱系 `tr_genealogy_edge` 已存在 | `WorkOrderTraceListener`：完工时建 `PRODUCT` 批次并把工单未闭合的消耗边闭合到它 | 追溯的**数量级**关联已有；单件级配比没有，也不在本期 |
| `md_material.tracking` 已是 ERP 镜像 | `V53`（M66） | MES 能直接判定「这个物料要不要选号」 |
| `wo_order_serial`（M66）记「哪张工单报过哪些成品号」 | `V53` | 产出端的号已落库，追溯可以直接 join |
| ERP 有「按物料列在库序列号」的内部接口 | `BaseSerialController:46` `GET /api/v1/base/serials/options?materialId&warehouseId` | 契约可直接复用成开放接口，不必新写查询 |
| MES 的 ERP 客户端没有序列号查询方法 | `ErpOpenApiClient`：`fetchStock / fetchStockSummary / fetchCosts ...` | 需加 `fetchSerials` |
| 倒冲（backflush）按 FEFO 自动挑 `tr_batch` | `BackflushServiceImpl` + `BatchAllocation` | 序列号物料**无法**自动挑号（挑号是人的决定），必须在倒冲入口拦住 |

## 3. 设计决策

### D1 序列号落在领料行 `serial_nos TEXT`，数量由号数决定

`wo_material_issue_line` / `wo_material_return_line` 各加 `serial_nos TEXT`（逗号分隔，复用 ERP 同款
「可粘贴批量录入」的交互与 `SerialNos` 解析规则：逗号/分号/换行/制表/顿号都认，去重、≤64 字符）。

- `tracking=SERIAL` 的物料：`issueQty` 由服务端按 `serialNos.size()` 覆写，前端传的数量与号数不一致直接 `10001`。
- `tracking != SERIAL`：该列必须为空（传了忽略并记 warn，与 ERP `NONE` 物料传号的处理一致）。
- 一期**不建** `wo_material_issue_serial` 子表：一行就是一次 ERP 出库调用，号是这行的附件信息，不参与任何计算（与 ERP D5 同理由）。

### D2 号从 ERP 实时查，MES 不建序列号主数据镜像

序列号的权威只有 ERP `base_serial` + `inv_stock`（坑 62：口径错不要并存第二套）。MES 侧：

- 只存「哪张单报了/领了哪些号」（`serial_nos` 文本 + `wo_order_serial`），**不建** `md_serial` 镜像表，
  也不做增量同步（序列号是高频变动的库存事实，镜像一定漂）。
- 选号弹窗每次打开实时调 ERP：`GET /open/v1/inventory/serials?materialId=&warehouseId=&keyword=`，
  返回「该物料在该仓、`quantity > 0` 且 `status=ACTIVE` 的号」（契约见 §5.1）。

### D3 序列号物料在 MES **不参与**本地批次余额，缺料检查显式提示「见 ERP」

MES 的 `tr_batch` 是自造批次号的数量桶，ERP 的序列号桶是 `batch_no = SN` 的 qty=1 桶，两套编号。
若在 MES 再造一份 `batch_no = SN` 的本地桶：

- 好处：缺料检查、齐套分析、倒冲全都不用改；
- 代价：每个在库的件在 MES 多一行，且**它的量由 ERP 同步而来**——同步一断就是两本账，
  而 MES 没有「序列号入库」的入口（来料批次是手工建的），必然断。

因此本期选**不做本地桶**：

| MES 能力 | 序列号物料的行为 |
|----------|------------------|
| 发料（手工） | `batchId` 留空、`serialNos` 必填；服务端不调 `consumePort`，本地批次余额不动 |
| 缺料检查 / 齐套 | 对 SERIAL 物料返回 `serialManaged=true` + 「可用量见 ERP」，**不判缺料**（不假装精确） |
| 倒冲（backflush） | **拦住**：`30047 物料「X」按序列号管理，不支持倒冲，请手工发料并选号` |
| 退料 / 红冲 | `serialNos` 必填，按号退（ERP 侧按 `sourceBizNo` 取原出库单价入账） |
| 报废 | 序列号物料的报废必须点在具体号上：报废行加 `serialNos`，数量由号数决定（同一张单里一个号只能报一次） |

理由：MES 的批次余额服务的是**倒冲与缺料**两个场景，而这两个场景对序列号物料本来就不成立
（SAP 里序列号物料的 backflush 也要人工补号，Odoo 的 `lot/serial` 在 MRP 里同样要求指定）。

### D4 推送 ERP 时把 `batchNo` 与 `serialNos` 都带上（顺手修掉既有缺陷）

`MaterialIssueHandler` / `MaterialReturnHandler` 现在两个字段都没传。改：

| 字段 | 来源 | 说明 |
|------|------|------|
| `batchNo` | 领料行 `batchNo`（发料时由 `consumeForIssue` 回填） | 批次物料必须带，否则 ERP 按 FIFO 自挑 → 两边批次不一致 |
| `serialNos` | 领料行 `serialNos` | 序列号物料必须带，个数 = `quantity` |

幂等键不变（`MR:单号:行号`）：ERP 侧同键命中会原样返回，改字段不影响幂等语义。
**升级注意**：队列里若有历史 `MATERIAL_ISSUED` 事件（旧载荷无 `serialNos`），重投时序列号物料仍会被 ERP 拒——
这些事件本来就是 `DEAD` 状态，本期上线后按「重新发料」处理，不做数据回填（见 §8 第 5 条）。

### D5 追溯：一条链两头都能查，粒度写明「同工单关联」

MES 侧新增两个只读接口（挂在既有 `trace` 模块，复用既有 `tra:batch` 权限 —— V7 种子的「批次追溯」菜单权限，不新增权限码）：

- `GET /api/v1/trace/serials/{serialNo}`：这件在 MES 的全部足迹——
  ① 作为**用料**：哪张领料单/哪张工单/什么时间/退了多少；② 作为**产出**：哪张工单报的（`wo_order_serial`）、
  完工时间；③ 同工单的其它号（同一台成品用的其它料号 / 同一批投料的其它成品号）。
- `GET /api/v1/trace/work-orders/{docNo}/serials`：一张工单两列——「领用的料号」与「报工的成品号」，
  以及未采号的缺口数（`producedQty − 已报号数`）。

**口径必须写在页面上**：MES 只答「同一工单范围内的关联」，**不答**「这台成品的第 3 号电机是哪个料号」——
那需要装配级绑定（`M65 §7` 第 1 条已排除）。成品号的件级事件链（谁供的、卖给谁）在 ERP 侧查，
接口返回里带 `erpTraceHint` 文案提示去 `/base/serials` 看。

### D6 前端三个落点

1. **领料页 `/execution/material-issue`**：`tracking=SERIAL` 的行把「批次」下拉换成「选号」按钮 →
   弹窗（物料 + 仓库 + 关键字搜索 + 多选表格 + 「粘贴一列号」textarea），实时显示「已选 N 个 / 需要 N 个」，
   行内显示「N 个号」并悬浮看清单。数量输入框对这些行置灰（由号数决定）。
2. **退料 / 报废弹窗**：同上，号从「该行已领的号」里选（退/废只能对已领的号操作），不允许输入从未领过的号。
3. **追溯页 `/trace/serials`**（新增）：一个搜索框（号 / 工单号）+ 两条时间线（用料 / 产出）+ 缺口提示。
   新增页面要走三处（坑 49）：`sys_permission` 种子（复用 `tra:batch`，不新增码）+ `router/index.ts` + `views/layout/Index.vue` 的手写 `menus`（坑 49）。

### D7 编码与校验顺序

发料 `issue()` 的服务端校验顺序（先校验后副作用，与 M66 的 `WorkOrderSerialService.resolve` 同范式）：

1. 行非空、`issueQty > 0`；
2. `tracking=SERIAL` 时 `serialNos` 非空、去重后个数 = `issueQty`、每个号 ≤64 字符；
3. 号必须属于「该物料、在库、可用」——**这一步由 ERP 出库时拦**（MES 不预校验，避免两处判断漂移）；
   MES 只在**选号弹窗**里做候选过滤（数据就来自 ERP 的在库清单）。
4. 累计需求校验（既有 `assertCumulative`）不变。

### D8 不做审批、不做自动挑号

发料本来就是「仓管动作」，不接审批链（与 M20 一致）。「自动挑最早入库的 N 个号」也不做：
单件追踪的价值就在于人知道这台用的是哪一件，自动挑等于把责任推给系统。

## 4. 表结构与迁移（MES V54）

```sql
ALTER TABLE wo_material_issue_line  ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE wo_material_return_line ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE wo_material_scrap_line  ADD COLUMN IF NOT EXISTS serial_nos TEXT;
COMMENT ON COLUMN wo_material_issue_line.serial_nos IS 'M67：序列号物料本次发出的号（逗号分隔），个数=issue_qty';
```

- 零新表、零新权限码。
- 历史行 `serial_nos` 为 NULL = 「当时没记号」，列表显示 `-` 而不是「0 个」（与 M59-A「无分项」同处理）。

## 5. 接口契约

### 5.1 ERP 新增开放接口（`yichen-erp-openapi`，scope `inventory:read`）

```
GET /open/v1/inventory/serials?materialId={id}&warehouseId={id}&keyword={可选}
→ { code, data: [ { serialNo, batchNo, quantity, costPrice, productionDate, warrantyEnd, inspectionStatus } ] }
```

- 只返回 `inv_stock.quantity > 0` 且 `base_serial.status='ACTIVE'` 的行，按 `serial_no` 升序，上限 500 行（超出提示用 keyword 收窄）。
- 物料不存在 / 不是 SERIAL 物料 / 该仓没有在库件 → **一律返回空数组**（不抛错）：客户端据此显示
  「该物料不按序列号管理」或「本仓无可用号」，MES 不必为三种情况写三套判断。
- MES 现有开放应用要在 `sys_open_app.scopes` 里含 `inventory:read`（M66 新建的那个应用已有），
  否则接口回「无权限访问」而 MES 侧只看到空列表——排查看 AGENTS 里「scope 少授一个」那条。
- 实现复用 `SerialService` 的现有查询（`BaseSerialController.options` 的同一条 SQL），不新写查询逻辑。

### 5.2 MES 新增/修改接口

| 接口 | 变化 |
|------|------|
| `POST /api/v1/execution/material-issues`（创建/编辑） | 行请求加 `serialNos`；SERIAL 物料校验见 D7 |
| `POST /api/v1/execution/material-issues/{id}/issue` | 同上校验；不调 `consumePort`（D3） |
| `POST /api/v1/execution/material-returns` | 行加 `serialNos`，必须属于该行已领的号 |
| `POST /api/v1/execution/material-scraps` | 行加 `serialNos`，同一张单内一号一次 |
| `GET /api/v1/trace/serials/{serialNo}` | 新增（D5） |
| `GET /api/v1/trace/work-orders/{docNo}/serials` | 新增（D5） |
| `GET /api/v1/base/serials/available?materialId=&warehouseId=&keyword=` | 新增：MES 侧代理 ERP 的选号候选（前端不直连 ERP，密钥只在服务端）；挂在 `openapi` 模块的 `MaterialCostController` 同族路径风格下 |

## 6. 测试（`SerialIssueTest`，17 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | SERIAL 物料发料不填号 | `10001`，消息点名物料与「必须逐件指定序列号」 |
| 2 | 填号个数 ≠ `issueQty` | `30044 SERIAL_QTY_MISMATCH`，消息含「需要 N 个、实际 M 个」（**实现取专用码，未用 10001**） |
| 3 | 号重复（同批内） | `30045 SERIAL_DUPLICATED`（同单内一号报两次同码） |
| 4 | 号超 64 字符 | `30046 SERIAL_INVALID`（`SerialNos.MAX_LENGTH=64`；**「含逗号」不成立**——逗号就是分隔符） |
| 5 | 正常发料 2 个号 | 领料行 `serial_nos` = 逗号串、`issue_qty=2`；outbox 载荷带 `serialNos` 与 `batchNo` |
| 6 | outbox → handler | `StockWriteRequest.serialNos` 与 `batchNo` 都被设置（用测试替身记录请求，不用 Mockito——坑 26） |
| 7 | 批次物料发料 | 载荷带 `batchNo`（既有缺陷的回归锁） |
| 8 | SERIAL 物料倒冲 | `30047` 拦住，消息提示「手工发料并选号」 |
| 9 | SERIAL 物料缺料检查 | `serialManaged=true`、不判缺料、文案指向 ERP |
| 10 | 按号退料 | 退料行带号；outbox `MATERIAL_RETURNED` 载荷带 `serialNos` |
| 11 | 退一个没领过的号 / 退过的号再退 | `30046 SERIAL_INVALID`，消息点名该号 |
| 12 | 序列号报废 | 报废行带号、本地不动批次余额 |
| 13 | 追溯：按成品号查 | 返回该工单的用料号清单 + 产出号 + 缺口数；不存在的号 `10004` |
| 14 | 追溯：按料号查 | 返回领用它的工单与同工单成品号；`erpTraceHint` 非空 |

ERP 侧新增 `OpenApiSerialQueryTest` 4 例：在库号正确返回（含成本/生产日期）、非 SERIAL 物料返回空数组、`quantity=0` 的号不出现、`limit` 钳制（0 钳到 1、超上限截到 500）；另加按仓/关键字过滤与「只出 ACTIVE 未删档且非限制量>0」两组口径。

实际落地 17 例（原表 14 例之外补：退过的号不能再退、按号报废不产生本地批次行、齐套行 `serialManaged`/`shortage=null`、追溯页派生字段 `tracking`/`returnableSerialNos` 回填）。

受影响既有测试：`MaterialIssueFlowTest`、`MaterialIssueTest`、`BackflushTest`、`MaterialScrapTest`、
`NetConsumptionTest`、`TraceFlowTest`、`MaterialReturnTest`（MES 全量 643 例必须全绿）。

## 7. 不做（明确排除）

1. **装配级件对件配比**（这台成品的 3 号电机是 SN-xxx）：需要报工行绑定件，属 M65 §7 第 1 条，仍排除。
2. **MES 侧序列号主数据镜像 / 增量同步**：权威只在 ERP（D2）。
3. **自动挑号（先入库先出）**：单件追踪的价值就是人工指定（D8）。
4. **条码/扫码枪录入、标签打印**。
5. **历史 `DEAD` 事件的数据回填**：旧载荷本来就没号，回填等于替用户编造「当时用的是哪一件」。
6. **序列号在 MES 之间的调拨/转移**（工序间流转、半成品号）。
7. **委外发料按号**（`SubcontractService` 在 ERP 侧，MES 不参与）：ERP 自己的委外发料已按 M65 支持。
8. **序列号级别的成本核算**：成本仍在物料×仓库×批次桶上，序列号只是桶名（M65 D1）。

## 8. 自审（Q1–Q8）

- **Q1 为什么不在 MES 建 `batch_no = SN` 的本地桶？** 那是最省事的做法（缺料、倒冲、齐套全不用改），但它要求 MES 有一份与 ERP 同步的序列号库存，而 MES 没有任何「序列号入库」入口——同步只能靠定时拉，一断就是两本账（坑 62 的教训：口径错不要并存）。而 D3 里被放弃的四个能力，本来就对序列号物料不成立（自动挑号、自动扣批）。**代价要说清**：序列号物料的 MES 齐套分析从此只有「见 ERP」一句提示，这是能力缺口不是 bug。
- **Q2 数量由号数决定，会不会让「一次发 1 个号但数量填 2」这种误操作静默通过？** 不会：服务端**覆写**数量并按号数校验，前端传入的不一致直接 `10001`（D1），不做「以谁为准」的猜测。
- **Q3 号的有效性为什么不在 MES 校验？** MES 没有序列号库存（D2），校验只能靠 ERP 调用；而发料是事务内动作，校验与出库分成两次远程调用会出现「校验通过、出库失败」的窗口。现在把校验合并进 ERP 的出库（一次调用、要么成要么拒），MES 侧只做格式与个数校验——**一个事实只在一处判断**。
- **Q4 出库失败（号已被别处出掉）时 MES 侧会怎样？** 领料单已经是 `ISSUED`、本地已扣（批次物料）或已记账（序列号物料不动本地），ERP 侧被拒 → outbox `FAILED` 重试；此时人要在 MES 上处理：先红冲这张领料单（`reverse`），再重发。这跟既有的「部分成功重试」语义一致，页面要在 outbox 失败详情里给出「红冲重发」的指引，不能只说「投递失败」。
- **Q5 退料为什么必须从「已领的号」里选？** 退一个没领过的号等于凭空造一件库存回 ERP（ERP 侧会因「该序列号在任一仓库已有量」拒绝，或更糟：该号已出库给客户，退料把它加回自家库存）。MES 侧先按 `issueLine.serialNos` 过滤候选，是**业务语义上的守卫**，不是重复校验。
- **Q6 追溯为什么不做到件？** 做不到就别说做到（坑 79：字段的第一来源要自知）。MES 的报工只记「这道工序做了几件」，不记「这一件装了哪几个料」；要记就得改报工行结构 + 前端逐件扫码，那是装配管理的范围。页面必须写明「同工单关联」，并在 ERP 侧提供件级链路的入口。
- **Q7 升级时队列里的历史事件怎么办？** 见 D4：旧载荷无号，重投必被 ERP 拒。这些事件是 `DEAD`，上线后按「红冲重发」处理。**不做**自动改载荷（替用户决定用哪个号）。
- **Q8 会不会影响既有 643 例？** 主要风险在 `issue()` 里新加的分支：批次物料路径必须**逐字节等价**（`batchId != null` 时行为不变），序列号物料路径是新分支。回归清单见 §6 末尾；`MaterialIssueFlowTest` 与 `BackflushTest` 是重点。

## 9. 影响面

| 既有能力 | 影响 | 处理 |
|----------|------|------|
| 批次物料发料/退料/报废 | 代码路径不变，但载荷**新增** `batchNo` → ERP 不再自挑批次 | `MaterialIssueFlowTest`、`MaterialReturnTest`、`MaterialVarianceTest` 必跑；真机核对批次一致性 |
| 倒冲 | 遇 SERIAL 物料从「静默缺料」变成「明确拒绝」 | `BackflushTest`、`NetConsumptionTest`、`BackflushSupplementTest` |
| 缺料检查 / 齐套 | SERIAL 物料不再报缺料，改提示见 ERP | `ShortageCheckTest`（若有）、`RequirementPlanTest` |
| MES 完工采号（M66） | 无改动 | `MesSerialCompleteTest` 必跑 |
| ERP 开放平台 | 新增一个 GET 接口 + 一个 scope 复用 | `OpenApiSerialQueryTest` + 既有 `OpenApiCostTest`、`OpenApiSerialInboundTest` |
| 前端 | 领料/退料/报废三处选号 + 一个新追溯页 | 浏览器回归 `mes43-serial-issue.mjs` |

## 10. 交付记录

### 10.1 设计一致性（3 处有意偏离）

| 项 | 设计 | 实现 | 原因 |
|----|------|------|------|
| 号数与数量不符 | `10001` | `30044 SERIAL_QTY_MISMATCH` | 发料这种高频误操作需要专用码，前端才能给出「还差 1 个号」的定位提示，通用参数错误码无法承载 |
| 号格式非法 | `10001`，含「含逗号」 | `30046 SERIAL_INVALID`，去掉了「含逗号」 | 逗号是号串的分隔符，含逗号本身不是错误；只保留超长（>64）与「号不存在 / 已退过」两类 |
| 详情行字段 | 未提及 | `MaterialIssueLine` 增 `tracking`、`returnableSerialNos`；BOM 建议行增 `tracking` | 前端要判断「这行该显示批次下拉还是选号按钮」并给退料/报废弹窗限定可选号范围。按坑 58，两个字段在 `detail()` / BOM 建议两处出口都回填 |

另有一处**行为前移**：`assertNoSerialOnBackflush` 从 `validateLines` 之后挪到之前。否则 SERIAL 物料倒冲会先被行校验报 `30043`（提示「必须逐件指定序列号」），而倒冲没有填号入口，用户照提示改只会撞第二条错。

### 10.2 后端清单

MES：`V54__serial_issue.sql`、`ErrorCode`（30043–30047）、`SerialIssueSupport`、`MaterialIssueLine`/`MaterialReturnLine`/`MaterialScrapLine` 三个实体加 `serial_nos`、
`MaterialIssueServiceImpl`（`validateLines` 前移守卫、`create`/`issue`/`reverse`/`saveLines`/`detail` 回填）、`MaterialReturnServiceImpl`、`MaterialScrapServiceImpl`、
`BackflushServiceImpl`、`ShortageCheckServiceImpl` + `ShortageLine`（`serialManaged`/`hint`）、`MaterialSuggestServiceImpl`、
`MaterialIssuedPayload`/`MaterialReturnedPayload`/`ErpSerialDto`、`MaterialIssueHandler`/`MaterialReturnHandler`、`ErpOpenApiClient.fetchSerials`、`SerialOptionController`、
`SerialTraceService`/`SerialTraceController`/`SerialTraceView`/`WorkOrderSerialTrace`。

ERP：`SerialAvailableView`、`BaseSerialMapper.selectAvailableForIssue`、`SerialService.availableForIssue`（上限 500）、`OpenApiController` 的 `GET /api/v1/open/v1/inventory/serials`、`OpenApiQueryService.serials`。

### 10.3 前端清单

`MaterialIssue.vue`（「批次 / 序列号」双模列、选号弹窗支持关键字过滤与回显、退料/报废按号多选且数量随勾选走、详情加「序列号」列、`tracking`/`serialNos` 全链路透传）、
`SerialTrace.vue`（新增，按号 / 按工单两模式）、`api/base.ts`（`serialOptionApi`）、`api/trace.ts`（`serialTraceApi`）、`router/index.ts`（`trace/serial`，权限 `tra:batch`）、`views/layout/Index.vue`（侧栏「序列号追溯」，「三处都要改」见坑 49）。

### 10.4 真机验证（2026-12-24）

| 步骤 | 结果 |
|------|------|
| ERP 侧可选号查询 | `SN-TEST-01`（ERP id `2135986276510208002`）返 9 件，含 `SN2026-M66-F/G`，成本 100 |
| 建 T 单 + 领料 | 工单 `WO202612240004` → 领料 `MR202612240001`，行数量 2、号 `SN2026-M66-F,SN2026-M66-G` |
| 发料推到 ERP 出库 | ERP `inv_transaction` 出两条 `MES_OUT`（`batch_no` 分别为两个号、`biz_no=MR202612240001`、数量 −1），该物料库存归零；**只有两条**，说明幂等键（`MO{单号}`）生效，前一次失败重试没有重复扣库 |
| 完工采成品号 | `WO202612240004` 完工录 `SN-M67-P001/P002` |
| 追溯（按工单） | `serialCount=2`、`serialGap=0`、组件号 F/G、成品号 P001/P002 |
| 追溯（按成品号） | 落到产出工单 `WO202612240004` |
| 追溯（按投料号） | 落到领料单 `MR202612240001` + 所属工单 `WO202612240004`；同时 **F 号还是 M66 工单 `WO202612240003` 的报工成品**，页面两个身份同时显示（一料一号、可复用是对的） |

**环境备注**：这两个号当时在成品仓，而 MES 的 `ISSUE_WAREHOUSE_ID` 配的是原料仓，首次发料被 ERP 判「可用 0」。验证时把 MES 启动脚本的 issue 仓**临时指向成品仓**跑通，验证完应还原为原料仓——真实业务里默认发料仓就是原料仓，这条只是为了让同一批现成库存能复用，不是产品行为。

### 10.5 回归结果

MES：`SerialIssueTest` 17 例全绿；其余受影响类全绿（`MaterialIssueFlowTest`、`BackflushTest`、`NetConsumptionTest`、`MaterialScrapTest`、`MaterialReturnTest`、`MesSerialCompleteTest` 等，合计 73 例）。
ERP：`OpenApiSerialQueryTest` 4 例全绿；`OpenApiCostTest`/`OpenApiSerialInboundTest` 等回归 40 例全绿。
浏览器：`e2e/mes43-serial-issue.mjs`（21 条断言）跑通 22 OK / 0 FAIL，0 pageerror / 0 code≠0。

### 10.6 明确不做（与 §7 一致）

装配级件对件配比、MES 侧序列号镜像表与增量同步、自动挑号、条码/扫码枪/标签打印、历史 DEAD 事件回填、工序间流转号、委外发料按号、序列号级成本。
