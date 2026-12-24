# M66 自制成品序列号采集（完工入库带号）

> 状态：设计待确认 · 目标仓库：`yichen-mes`（主）+ `yichen-erp`（仅补测试）· 迁移：MES `V53`
> 上下游：承接 ERP M65（`docs/serial-number-design.md`），补齐「自制整机的号从哪来」

## 1. 问题

M65 让 ERP 能管序列号了，但**只有采购件有出生地**：采购入库时人工填号（`pur_receive_item.serial_nos`），退货、销售出库、追溯全部打通。自制整机走的是另一条路——MES 报工 → 工单完工 → outbox `WO_COMPLETED` → ERP `/open/v1/inventory/inbound`（`MES_IN`），这条链路今天只传 `productBatchNo`（批次），**没有序列号字段可填**。

后果有三个，都是真问题：

1. **成品只能按批次管**：一台 20 万的设备卖出去，ERP 里那一桶是「10 台」，说不清是哪 10 台、铭牌号是多少；
2. **售后追溯断在车间**：客户报「SN-2026-0087 这台异响」，ERP 查不到这个号（根本没建过档），更查不到它是哪张工单、哪批料做的；
3. **批次与序列号两套语言**：采购件按号、自制件按批，同一个客户手里两套口径，售后要人工对。

M65 的「不做清单」第 1 条「MES 侧录入」正是这件事，本期补上。

## 2. 设计决策

### D1 MES 是采集点，ERP 是唯一权威（不建第二套库存台账）

MES 只做三件事：**收集号 → 校验号 → 随完工事件送到 ERP**。不存「在库/已售」状态、不算库存、不管位置。

MES 侧只落一张**申报留痕**表 `wo_order_serial`（工单 + 物料 + 序列号 + 申报时间），用途只有两个：① 防重复申报（同物料同号不能报第二次，报错时能点名「已在工单 WO… 报过」）；② 工单详情能列出「本单申报了哪些号」。

> 这条与 `md_material` 同款原则：ERP 是唯一权威，MES 是只读快照 + 业务校验。M61 委外台账的教训已经证明，能靠 ERP 派生的事情在 MES 复制一份，迟早两个数打架。

### D2 号数必须等于本次入库数量，且校验放在完工之前

ERP 侧 `StockWriteRequest.serialNos` 的要求是「个数必须等于 quantity」（`InventoryService#increaseForLine`）。MES 完工是**一次性入库累计合格数** `producedQty`，所以：

```
序列号个数 == producedQty（合格数，不是 planQty）
```

校验必须在 `WorkOrderServiceImpl.complete()` **改状态之前**做：完工一旦落了 `COMPLETED`，倒冲缺口、谱系生成、outbox 都跟着走了，此时再因为号数不符被 ERP 拒，就变成「工单已完工、库存没入」的半截状态（虽然能靠 outbox 重投补救，但不该让它发生）。

### D3 只在物料 `tracking = SERIAL` 时要求

`md_material` 新增 `tracking` 镜像（ERP `base_material.tracking` 的同步副本）。判定规则与 MES 现有「主数据查不到就放行」一致：

| MES 镜像 | 传号 | 行为 |
|----------|------|------|
| `SERIAL` | 未传/个数不符 | **拒绝**，文案点名「该物料按序列号管理，需 N 个号，实际 M 个」 |
| `SERIAL` | 个数相符 | 通过，落留痕 + 送 ERP |
| `NONE` / `LOT` | 已传 | **忽略并 WARN**（与 ERP 侧一致：非序列号物料传了号也不落库），不留痕 |
| 查不到物料行（镜像缺失/滞后） | 任意 | 放行（不阻断生产），ERP 侧最终裁决 |

### D4 号由人给，系统不生成

支持一条一条敲、扫码枪当键盘输入、从 Excel 复制一列整段粘贴。**不做号规则配置、不做自动生成**：自动生成的号与实物铭牌/客户台账必然脱节，而序列号的全部价值就在于「这个字符串是实物身上的那个」（M65 不做清单第 3 条同源）。

### D5 传输：`WO_COMPLETED` payload 加 `serialNos`

```
payload: { orderId, docNo, productMaterialId, productBatchNo, producedQty, scrapQty,
           qualityStatus, inspectionNo, completedDate, materialCostAmount, costPending,
           laborCostAmount, laborMinutes, overheadCostAmount,
           serialNos }   ← 本期新增，逗号分隔（与 ERP 同格式，复用同一套解析口径）
```

`WorkOrderCompletedHandler` 透传给 `StockWriteRequest.serialNos`。幂等键仍是 `WO:<docNo>:FIN`，重投不会重复建桶（ERP 幂等命中）。

### D6 失败语义：不做新补偿机制，复用 outbox 重投

ERP 拒收（号数不符、号已被别处占用）→ outbox 置 `DEAD` + 留痕（既有机制，见 `outbox-ops-design.md`），**工单保持 `COMPLETED`**。

这是既有行为——今天成本异常、ERP 不可用也一样是「工单完工、入库待补」。M66 唯一新增的是**工单详情给出可读提示**：`finished_inbound_no` 为空且 `produced_qty > 0` 时，详情抽屉显示「完工入库未完成（可能因序列号/成本被拒），请到 Outbox 运维页重投」。

### D7 重复号：MES 先拦一道，ERP 兜底

- 同一批次里出现重复 → 报「序列号 X 重复出现」
- 同物料、同号已在别的工单申报过 → 报「序列号 X 已在工单 WO20261224-0007 申报过」
- 唯一索引 `(tenant_id, material_id, serial_no) WHERE deleted = false` 兜并发

ERP 侧 `uk_base_serial` 是第二道闸。两道闸不是冗余：MES 这道能给出「在哪个工单报过」的可读信息，ERP 那道只报「已存在」。

### D8 追溯分工：MES 管「哪张工单产的」，ERP 管「卖给谁、退过没」

- MES：工单详情列本单申报的号（本地表直接查）；谱系仍按**批次**（`tr_batch` + `tr_genealogy_edge`），不为序列号再造一套 DAG——序列号与批次的父子关系由「同一工单 + 同一成品批次」隐含，不需要显式边。
- ERP：M65 的 `/api/v1/reports/serial/trace` 已能给出「入库（工单 MI 单号）→ 出库（卖给谁）→ 退货」，`sourceDocNo` 就是工单完工入库单号，回查 MES 用工单号即可。

**不做** MES 侧序列号追溯页（会变成第三个查询入口，口径还得跟 ERP 对）。

### D9 投料侧不动

原材料批次的序列号仍是 ERP 采购入库时采集（M65），MES 领料按批次发料、不逐件选号（M65 不做清单第 9 条）。也就是说：**成品的号与组成件的号之间本期没有绑定关系**，只有「同批次」这一层。真要做「这台整机用了哪几个电机（带号）」是序列号 BOM，明确不做。

## 3. 表结构（MES `V53__work_order_serial.sql`）

```sql
-- 成品序列号申报留痕（M66）。ERP 是序列号权威，本表只记「哪张工单报过哪些号」
CREATE TABLE wo_order_serial (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT       NOT NULL DEFAULT 0,
    doc_no         VARCHAR(32),           -- 同 base_check_item：只为 BaseEntity 映射（AGENTS 坑 15）
    status         VARCHAR(16),           -- 同上，本表不用它表达任何状态
    version        INTEGER      DEFAULT 0,
    created_by     BIGINT,
    created_time   TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT,
    updated_time   TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN      DEFAULT FALSE,
    remark         VARCHAR(500),
    work_order_id  BIGINT       NOT NULL,
    work_order_no  VARCHAR(64)  NOT NULL,
    material_id    BIGINT       NOT NULL,
    material_code  VARCHAR(64),
    serial_no      VARCHAR(64)  NOT NULL,
    reported_at    TIMESTAMP    NOT NULL
);

-- 同物料同号只能申报一次（跨工单也拦）；取消申报走逻辑删除
CREATE UNIQUE INDEX uk_wo_order_serial ON wo_order_serial (tenant_id, material_id, serial_no)
    WHERE deleted = FALSE;
CREATE INDEX idx_wo_order_serial_wo ON wo_order_serial (tenant_id, work_order_id);

-- 物料镜像补 tracking（ERP base_material.tracking 的同步副本）
ALTER TABLE md_material ADD COLUMN IF NOT EXISTS tracking VARCHAR(16) NOT NULL DEFAULT 'NONE';
```

约束说明：
- **`doc_no` / `status` 是空列也必须建**：实体继承 `common.BaseEntity`，MyBatis-Plus 默认查询会 SELECT 全部映射列，缺列直接 `column doc_no does not exist`（ERP 坑 15，MES 侧 `base_check_result` 同款处理）。本表不用 `status` 表达任何状态（D1），留着只为映射；
- `material_id` 存 **ERP 物料 id**（`md_material.erp_material_id`），全库单据一律引用 ERP id，跨系统才对得上；
- `serial_no` 上限 64 与 ERP `BATCH_MAX_LENGTH` 一致，超了在进库前就拒；
- 不建 `status` 列：件现在在哪、卖没卖，ERP 才知道（D1）。

## 4. 接口与校验

### 4.1 完工（改造既有）

```
POST /api/v1/execution/work-orders/{id}/complete?force=false
Body（可选）: { "serialNos": "SN-2026-0081\nSN-2026-0082" }
```

- 无 body / body 为空 → 与今天完全一致（非序列号物料的历史调用不受影响）；
- `serialNos` 解析复用 ERP 同款口径：逗号、分号、顿号、换行、制表都当分隔符，trim 后去空；
- 校验顺序（全部在状态变更前）：物料镜像 → 空号/超长/非法字符 → 批内重复 → 与 `producedQty` 个数比对 → 与历史申报比对。

**校验顺序是有意的**：先比个数（用户最容易错、提示最直接），再查历史（要打库，最慢）。

### 4.2 查本单申报的号（新增只读）

```
GET /api/v1/execution/work-orders/{id}/serials
→ [{ serialNo, reportedAt }]
```

权限复用现有登录态（MES 工单接口目前不挂细粒度权限码，与现状一致，不新增权限种子）。

### 4.3 错误文案（三条，都要能直接照着改）

| 场景 | 文案 |
|------|------|
| 未填 | `物料「XX整机」按序列号管理，本次完工 3 台，请填写 3 个序列号` |
| 个数不符 | `序列号个数 2 与本次完工数量 3 不一致（按序列号管理的物料必须逐台给号）` |
| 重复 | `序列号 SN-2026-0087 已在工单 WO20261224-0007 申报过，同一台设备不能报两次` |

## 5. 前端

### 5.1 工单页完工改为「先采号再确认」

`views/execution/WorkOrder.vue` 的「完工」按钮：物料 `tracking = SERIAL` 时先弹「序列号采集」对话框，再弹原来那个确认框；其它物料维持原样（一次点击，不改老习惯）。

对话框（新建 `components/SerialNosInput.vue`，MES 侧独立实现，不从 ERP 复制组件——两仓 UI 没有共享包）：

- 顶部提示：「本次完工 N 台，需要 N 个号；每行一个，也可从 Excel 复制一列整段粘贴」
- textarea 10 行
- 实时计数：「当前 M 个」+ 与 N 不一致时标红提示（**算弹窗里的草稿，不是已提交值** —— ERP M65 坑 113）
- 底部「取消 / 确定」，确定后把逗号拼接串回传给完工请求

### 5.2 工单详情加「序列号」小节

详情抽屉底部：`序列号（N 个）` + 一行一个的 chip 列表；未申报时显示「未申报」。数据来自 4.2 的接口（详情打开时懒加载）。

### 5.3 入库未完成的提示

`status = COMPLETED && producedQty > 0 && !finishedInboundNo` 时，详情抽屉顶部一条黄色提示：「完工入库未完成（序列号或成本可能被 ERP 拒绝），请到 Outbox 运维页查看并重投」。

## 6. 测试（`MesSerialCompleteTest`，12 例，Testcontainers 真库）

| # | 用例 | 断言 |
|---|------|------|
| 1 | SERIAL 物料完工不填号 | 抛业务异常，文案含「请填写 3 个序列号」，工单仍 `IN_PROGRESS` |
| 2 | 号数 2 / 应 3 | 拒绝，文案含「个数 2 与本次完工数量 3 不一致」 |
| 3 | 号数一致 | 完工成功；`wo_order_serial` 落 3 行；outbox payload 的 `serialNos` 有 3 个号 |
| 4 | 批内重复 | 拒绝，文案含「重复出现」 |
| 5 | 同物料同号在另一工单申报 | 拒绝，文案点名原工单号 |
| 6 | 非 SERIAL 物料传号 | 完工成功，留痕表 0 行，outbox payload 不含 `serialNos` |
| 7 | 号超 64 字符 | 拒绝，文案含「序列号过长」 |
| 8 | 号含逗号/分号/换行混排 | 正确解析成 3 个（解析口径与 ERP 一致） |
| 9 | 物料镜像缺失 | 不要求号，完工成功（放行原则） |
| 10 | `serials` 查询接口 | 返回 N 行，按 `reportedAt` 升序 |
| 11 | 部分报废：plan 10 / 合格 8 / 报废 2 | 8 个号通过（口径是合格数不是计划数） |
| 12 | 校验失败后再次以正确号完工 | 成功，说明失败不留脏数据 |

ERP 侧补 2 例（`SerialNumberTest` 内）：
- 开放入库（`MES_IN` + `MES_WORK_ORDER`）带 3 个号 → 建 3 个桶，追溯 `sourceDocNo` = 传入的工单号；
- 开放入库带号但物料 `tracking != SERIAL` → 号被忽略，落 DEFAULT 桶（与 M65 行为一致，防回归）。

## 7. 明确不做

1. **MES 侧序列号状态机 / 在库量 / 位置**（D1）
2. **自动生成号 / 号段规则 / 前缀配置**（D4）
3. **条码、二维码打印与扫码枪 SDK**（只接受键盘/粘贴输入）
4. **工序级（在制）序列号流转**：只采成品完工那一刻，不做「这台正在第三道工序」
5. **序列号级投料绑定**（序列号 BOM、组件逐件绑定）（D9）
6. **拆机、换号、返修换号、报废件建号**
7. **MES 独立序列号追溯页**（统一去 ERP 查，D8）
8. **保修/售后工单与序列号关联**（售后是另一个系统的事）
9. **序列号与客户发货单的 MES 侧镜像**（ERP 已有出库事件）

## 8. 自审

**Q1：为什么不在 MES 建序列号台账，像 `tr_batch` 那样？**
`tr_batch` 是为了谱系（投料 → 产出）才必须存在，它的 `remainingQty`/`status` 是 MES 自己算的。序列号一旦在两边都算状态，就会出现「ERP 说在库、MES 说已售」这类无解对账（M61 委外台账当初也想用存货估值代替，最后发现纬度不够；反向例子则是两边都建）。ERP 已经能把「在库/已售/退回」从 `inv_transaction` 派生出来，MES 没必要复制。

**Q2：为什么不在报工（工序级）时采集？**
报工是分段的（一道工序一次、数量可能累计多次），而序列号是「一台成品」的属性，只在完工那一刻才有确定答案。要在报工阶段采号，就得回答「这台的第三道工序完成了吗」——那是工序级序列号流转，属于本节「不做」第 4 条。

**Q3：完工已落库、ERP 入库被拒怎么办？**
与今天完全一样：outbox `DEAD` + 人工重投（`outbox-ops-design.md`）。**不新增「自动回滚完工」**——报告谱系、倒冲、成本归集都已经在本地事务里落定，回滚会把一批真实生产数据抹掉，比「入库待补」更糟。5.3 的黄色提示是这件事唯一的用户可见入口。

**Q4：为什么 `material_id` 用 ERP id？**
`md_material` 的注释写着「业务单据一律引用 `erpMaterialId`（不是本地 id），跨系统对账才对得上」。序列号要跟 ERP 的 `base_serial.material_id` 对齐，用 MES 本地 id 就等于每次都比对一层映射。

**Q5：唯一索引会不会挡住「重工重入」？**
会，而且是有意的。重工的物理事实是「同一台设备再入一次库」，正确路径是 ERP 侧「同号再入库」（M65 的正向入库守卫允许「该件在所有仓都无可用量」时重新入库，退货回库同理），不是让 MES 再申报一次号。用户撞到这条限制时的提示文案会说明「同一台设备不能报两次」。

**Q6：`tracking` 镜像滞后怎么办？**
物料刚在 ERP 改成 `SERIAL`、MES 还没同步时，MES 按 `NONE` 放行、ERP 会拒（`10001 必须逐件指定序列号`）。这是两端主数据时间差导致的**必然**结果，代价是「被拒在 ERP」，用户看到 ERP 的原文案。不给 MES 加「实时查 ERP 物料」的旁路——一次完工只为一个字段去穿透调用，得不偿失。

**Q7：`producedQty` 是累计还是本次？将来支持分批入库怎么办？**
是累计合格数（报工汇总），完工一次性入库。真要做分批入库，序列号就必须与「哪一批」绑定（`wo_order_serial.batch_id`），本期不做——MES 的完工本来就不分批发。

**Q8：为什么这张表也继承 `BaseEntity`，而不是手写 6 个字段？**
租户隔离、审计字段、逻辑删除三样都要，项目里没有任何实体逃开 `BaseEntity`；代价只是多两列没人看的 `doc_no`/`status`，比「破例一个实体」便宜。

**Q9：不合格品（让步接收/不合格）要不要建号？**
要。ERP 侧 `qualityStatus` 只决定落哪个库存状态，序列号照样建档——账实一致优先于质量结论（M65 D3 同款）。质量上「不合格」的件依然是「库里那台 SN-xxx」。

## 8.5 实现注意（写代码前先看这三条）

1. **`producedQty` 是 `DECIMAL(18,4)`**：个数比较用 `stripTrailingZeros().intValueExact()`，不要 `intValue()`（后者会把 `3.5` 静默截成 3，序列号物料出现 3.5 台本身就该报错：「按序列号管理的物料报工数量必须是整数」）。
2. **先落留痕、再写 outbox**，同一事务内：`wo_order_serial` 插入后由 `writeOutbox` 查本工单的号拼成 `serialNos`。反过来（先写 outbox 再落表）会在落表失败时留下「payload 有号、库里没记录」的错位。
3. **`complete` 的三个重载要收敛**：`complete(id)` / `complete(id, force)` 保留（内部转发），新增 `complete(id, force, serialNos)`；控制器 `@RequestBody(required = false)`，老前端不带 body 时行为完全不变。

## 9. 影响面

| 仓 / 模块 | 改动 |
|-----------|------|
| MES `admin` | `V53__work_order_serial.sql`（新表 + `md_material.tracking`） |
| MES `execution` | `WorkOrderService.complete(id, force, serialNos)` 重载；`SerialGuard`（解析/校验）；`WorkOrderSerial` 实体 + Mapper + Service；`WorkOrderController` 两个接口；`writeOutbox` 加 `serialNos` |
| MES `base` | `Material` 加 `tracking` 字段 |
| MES `openapi` | `ErpMaterialDto` 加 `tracking`；`MaterialSyncService.upsert` 映射；`WorkOrderCompletedPayload` 加 `serialNos`；`WorkOrderCompletedHandler` 透传 |
| MES `ui` | `components/SerialNosInput.vue`（新）；`views/execution/WorkOrder.vue`（完工前置采号 + 详情序列号小节 + 入库未完成提示）；`api/execution.ts` 两个方法 |
| ERP | 无生产代码改动（`StockWriteRequest.serialNos` 与 `increaseForLine` 已就绪）；`SerialNumberTest` 补 2 例 |
| 文档 | 本文件；`AGENTS.md`（两仓）加 M66 段与踩坑；ERP `docs/serial-number-design.md` §7 那一条「不做」标注为「M66 已补」 |

**不新增权限码、不新增菜单**（复用「工单」页面与完工动作），坑 49 的三处同批因此只剩路由/侧栏两处不需要动。

## 10. 交付记录（M66 落地）

### 10.1 实际改动

与 §9 影响面基本一致，三处偏差：

1. **`GET /execution/orders/{id}/serials` 返回的是 `WorkOrderSerialSummary`**（`tracking` / `required` / `expectedQty` / `serialNos`）而不是裸号码列表。前端点「完工」时一个请求就能判断「要不要弹采号框、应填几个」，否则要先拿物料主数据再判断追踪方式，多一次往返。
2. **`SerialGuard` 最终没有单独成类**：解析走 `support/SerialNos`（纯静态工具），校验与留痕走 `service/WorkOrderSerialService`。拆成两个类只是因为「不含 Spring 依赖的字符串规则」和「要查库的校验」混在一个类里职责不干净，不是设计时才想到的。
3. **`WorkOrderServiceImpl.complete` 收成三个重载**：`complete(id)` / `complete(id, force)` / `complete(id, force, serialNos)`，前两个内部转发到第三个并传 `null`；`WorkOrderController` 用 `@RequestBody(required = false)`，老前端不带 body 行为完全不变。

### 10.2 测试

`MesSerialCompleteTest` 12 例全绿（Testcontainers + 真实 PostgreSQL 18），覆盖：`SERIAL` 物料缺号 30043、号数与合格数不符 30044、重号 30045、单号超长 30046、`NONE` 物料传号被忽略、只按合格数（不含报废）算应填数、镜像缺失时放行由 ERP 裁决、留痕落库与 `GET /serials` 汇总、outbox payload 带号、强制完工也带号。

ERP 侧新增 `OpenApiSerialInboundTest` 3 例全绿：带号建 N 个 `qty=1` 桶 + `base_serial`（`PRODUCTION` / `source_doc_no`）、`SERIAL` 物料不带号 10001 拒绝、`NONE` 物料传号忽略。

测试期踩到的三个坑（已写进 `AGENTS.md`）：造数缺 `tr_batch` 本地批次导致倒冲缺口、报工接口是 `/tasks/{id}/reports` 不是 `/report`、`md_material.tracking` 是 NOT NULL 必须给默认值。

### 10.3 真机验收

MES 后端带 ERP 集成配置（`YICHEN_MES_ERP_ENABLED=true`）在 18081 跑，ERP 在 18080，开放应用 `MES M66 序列号验收`（scopes 含 `inventory:write`）。

| 步骤 | 结果 |
|------|------|
| 物料 `SN-TEST-01` 同步（tracking=SERIAL） | MES id `2135998624432218114` / ERP id `2135986276510208002` |
| 工单 `WO202612240001`（plan 3）报满 3 台 → 完工不带号 | `30043 物料「序列号测试整机」按序列号管理，本次完工 3 台，请填写 3 个序列号` |
| 填 2 个号 | `30044 序列号个数 2 与本次完工数量 3 不一致（按序列号管理的物料必须逐台给号）` |
| 填 3 个号 | success，`GET /serials` 返回 3 条留痕 |
| ERP 侧 | `base_serial` 三行 `SN2026-M66-A/B/C`（`PRODUCTION`，`source_doc_no=WO202612240001`）；`inv_stock` 三桶各 `1.0000`；工单回写 `finished_inbound_no=MI20261224-005` |

第二张单 `WO202612240002`（plan 2）走浏览器点完「完工」，因报工时 `MAT-001` 没有本地批次而存在未清倒冲缺口（30039），前端给的逃生口是「强制完工」——**强制完工同样带号**，落库 `SN2026-M66-D/E`，ERP 建 2 桶、回写 `MI20261224-006`。这条路径顺带验证了「号只填一遍，强制完工不用重填」。

### 10.4 浏览器回归

`yichen-drama/e2e/m66-check.mjs` 18 项全过：完工先弹采号框（不是原确认框）、弹窗写明应填个数、计数随输入实时变化、个数不符被前端拦下且框不关、重复号在框内直接标红、两个号时提示「数量一致」、采号后有二次确认、有缺口时弹「强制完工」逃生口且成功留痕、列表状态变「已完工」、详情抽屉「序列号（2 个）」列出每个号。

过程中修了脚本自身两处：MES 登录页选择器是「用户名/密码」（不是 ERP 的「请输入用户名」）、工单页路由是 `/execution/wo`（不是 `/execution/orders`）。
