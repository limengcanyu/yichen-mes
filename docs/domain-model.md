# 领域模型

> 易宸 MES 核心领域实体、关系与不变量。状态见 [状态机](state-machine.md)，与 ERP 的字段映射见 [ERP 对接契约](erp-integration.md)。
> 文档与代码不一致时以代码为准，并立即修正文档。

## 总览

五个聚合根，构成 MES 的骨架：

| 聚合 | 职责 | 状态 |
|---|---|---|
| `FactoryModel` 工厂模型 | 厂区/车间/产线/工位与资源台账 | M1 建模 |
| `Routing` 工艺路线 | 版本化工序序列与作业步骤 | M1 建模 |
| `WorkOrder` 工单 | 生产订单拆分后的执行单元 | M2 建模 |
| `Batch` 批次/序列号 | 物料批次与成品谱系载体 | M3 建模 |
| `InspectionOrder` 检验单 | 绑定工序或工单的质量检验 | M4 建模 |

支撑实体（非聚合根）：`OperationTask` 工序任务、`Dispatch` 派工、`WorkReport` 报工、`ExceptionEvent` 异常事件、`NCR` 不合格品、`GenealogyEdge` 谱系边、`InventoryTxn` 库存流水。

所有业务实体继承 `BaseEntity`（`id` 雪花、`tenant_id`、`version`、`created_by/time`、`updated_by/time`、`deleted`），下表只列业务字段。

---

## FactoryModel 工厂模型

树形结构：厂区 → 车间 → 产线 → 工位。资源（设备/工装/人员）挂在节点上。

###Factory 厂区

| 字段 | 说明 |
|---|---|
| `code` | 厂区编码，租户内唯一 |
| `name` | 厂区名称 |
| `address` | 地址 |

### Workshop 车间

| 字段 | 说明 |
|---|---|
| `factoryId` | 所属厂区 |
| `code` / `name` | 编码、名称 |
| `parentId` | 预留多级车间 |

### ProductionLine 产线

| 字段 | 说明 |
|---|---|
| `workshopId` | 所属车间 |
| `code` / `name` | 编码、名称 |
| `capacityPerHour` | 基准产能（件/小时），排程与 OEE 用 |
| `status` | `ENABLED` / `DISABLED` |

### Station 工位

| 字段 | 说明 |
|---|---|
| `lineId` | 所属产线 |
| `code` / `name` | 编码、名称 |
| `stationType` | `PROCESS`（加工）/ `INSPECT`（检验）/ `ASSEMBLE`（装配）/ `WAREHOUSE`（线边仓） |
| `isKeyStation` | 是否关键工位（强制检验、强制扫码） |
| `status` | `IDLE` / `BUSY` / `DOWN` / `MAINTENANCE` |

### Equipment 设备台账

| 字段 | 说明 |
|---|---|
| `code` / `name` | 设备编号、名称 |
| `stationId` | 当前绑定工位（可空，共享设备） |
| `model` / `vendor` | 型号、厂商 |
| `status` | `IDLE` / `RUNNING` / `DOWN` / `MAINTENANCE` |
| `collectorConfigId` | 二期：采集配置引用 |

不变量：

1. 树形节点删除前必须无子节点与在制品引用；
2. 工位状态为 `DOWN` / `MAINTENANCE` 时不可派工（守卫条件）；
3. 设备编码租户内唯一。

---

## Routing 工艺路线

版本化。一旦被工单引用，旧版本不可删除，只能置为 `ARCHIVED`。

###Routing 头

| 字段 | 说明 |
|---|---|
| `code` | 工艺路线编码 |
| `name` | 名称 |
| `version` | 版本号（如 `1.0`），与继承的乐观锁 `version` 区分，改用 `routeVersion` |
| `productMaterialId` | 产出物料 ID（引用 ERP `base_material.id`） |
| `status` | `DRAFT` / `ACTIVE` / `ARCHIVED` |

###Operation 工序

| 字段 | 说明 |
|---|---|
| `routingId` | 所属工艺路线 |
| `seq` | 工序序号（10, 20, 30…，便于插入） |
| `code` / `name` | 工序编码、名称 |
| `stationType` | 要求的工位类型 |
| `stdMinutes` | 标准工时（分钟） |
| `isKeyOperation` | 是否关键工序（强制首检/专检） |
| `inspectionRequired` | 是否必须检验通过后流转 |
| `inspectionPlanId` | 绑定的检验计划（可空） |
| `workInstruction` | 作业指导要点（详细文档走文档控制） |

###OperationStep 作业步骤

| 字段 | 说明 |
|---|---|
| `operationId` | 所属工序 |
| `seq` | 步骤序号 |
| `instruction` | 作业说明 |
| `isScanRequired` | 是否强制扫码（关键件绑定） |
| `paramSpec` | 工艺参数规格（二期采集用，JSON） |

不变量：

1. 同一 `Routing` 下 `seq` 唯一且按升序执行；
2. `ACTIVE` 版本的工序序列不可变更，变更需新建版本；
3. `productMaterialId` 必须在 MES 物料缓存中存在（由 ERP 同步）。

---

## WorkOrder 工单

由生产订单按工艺路线拆分而来，是车间执行的核心单元。

###WorkOrder 头

| 字段 | 说明 |
|---|---|
| `docNo` | 工单号，规则 `WO<yyyyMMdd><4位序号>` |
| `sourceOrderNo` | 来源生产订单号（ERP 或手工录入） |
| `sourceType` | `ERP` / `MANUAL` |
| `productMaterialId` | 产出物料 ID（ERP 物料） |
| `productBatchNo` | 产成品批次/序列号（可空，按追踪策略） |
| `routingId` | 引用的工艺路线版本 |
| `planQty` | 计划数量 `DECIMAL(18,4)` |
| `producedQty` | 已完工合格数 |
| `scrapQty` | 已报废数 |
| `priority` | 优先级（1 最高） |
| `planStartTime` / `planEndTime` | 计划起止 |
| `actualStartTime` / `actualEndTime` | 实际起止 |
| `status` | 见 [状态机](state-machine.md) |
| `parentOrderId` | 预留：父工单（拆分场景） |

###OperationTask 工序任务

工单 × 工序的运行时实例，由工单下达时按工艺路线展开生成。

| 字段 | 说明 |
|---|---|
| `workOrderId` / `operationId` | 所属工单、引用工序定义 |
| `seq` | 工序序号（冗余，便于排序） |
| `status` | `PENDING` / `DISPATCHED` / `IN_PROGRESS` / `PAUSED` / `COMPLETED` / `SKIPPED` |
| `assigneeId` | 派工人员 |
| `stationId` / `equipmentId` | 派工工位、设备 |
| `planQty` / `qualifiedQty` / `scrapQty` | 计划/合格/报废数量 |
| `startedAt` / `finishedAt` | 实际起止 |

###Dispatch 派工

| 字段 | 说明 |
|---|---|
| `operationTaskId` | 工序任务 |
| `assigneeId` / `stationId` / `equipmentId` | 派工对象 |
| `dispatchedAt` / `startAt` | 派工时间、计划开工 |
| `status` | `ACTIVE` / `CANCELED` |

###WorkReport 报工

| 字段 | 说明 |
|---|---|
| `operationTaskId` | 工序任务 |
| `reportNo` | 报工单号 |
| `qualifiedQty` / `scrapQty` | 合格/不合格数量 |
| `workMinutes` | 实际工时 |
| `downtimeMinutes` / `downtimeReason` | 停机时长与原因码 |
| `materialLotIds` | 本次消耗的物料批次（JSON 数组） |
| `reportedBy` / `reportedAt` | 报工人、时间 |
| `status` | `DRAFT` / `CONFIRMED` / `REVERSED` |

###ExceptionEvent 异常事件

| 字段 | 说明 |
|---|---|
| `workOrderId` / `operationTaskId` | 关联对象 |
| `type` | `MATERIAL_SHORTAGE` / `EQUIPMENT_DOWN` / `QUALITY_ISSUE` / `OTHER` |
| `description` | 描述 |
| `status` | `OPEN` / `PROCESSING` / `CLOSED` |
| `impact` | 影响：暂停工单 / 影响数量 |

不变量：

1. 工单 `status` 只能按状态机白名单迁移；
2. 工序任务必须按 `seq` 顺序执行，前置工序未 `COMPLETED` 不可开工（除非 `SKIPPED` 且允许跳过）；
3. `inspectionRequired=true` 的工序，检验单未判定合格前不可 `COMPLETED`；
4. 累计合格数 + 报废数 ≤ 计划数量（超产需走变更流程）；
5. 已 `CONFIRMED` 的报工不可直接修改，只能冲销（`REVERSED`）后重报；
6. 工单数量、工时一律 `DECIMAL(18,4)` / `BigDecimal`，禁止 `double`。

---

## Batch 批次 / 序列号

承载物料批次与成品谱系，是追溯的核心。

| 字段 | 说明 |
|---|---|
| `batchNo` | 批次号（规则 `<物料编码>-<yyyyMMdd>-<序号>`） |
| `materialId` | 物料 ID（ERP `base_material.id`） |
| `batchType` | `INCOMING`（来料）/ `PRODUCTION`（生产）/ `PRODUCT`（成品） |
| `qty` | 批次数量 |
| `remainingQty` | 剩余数量 |
| `supplierId` | 供应商 ID（来料批次，ERP `base_supplier.id`） |
| `sourceOrderNo` | 来源单号（采购单/生产订单） |
| `expireDate` | 有效期（可空） |
| `status` | `AVAILABLE` / `LOCKED` / `CONSUMED` / `EXPIRED` |

###GenealogyEdge 谱系边

记录「投入 → 产出」关系，形成有向无环图（DAG），支撑正反向追溯。

| 字段 | 说明 |
|---|---|
| `inputBatchId` | 投入批次 |
| `outputBatchId` | 产出批次（可空，工序间在制品） |
| `workOrderId` / `operationTaskId` | 关联的工单与工序任务 |
| `qty` | 消耗/产出数量 |
| `occurredAt` | 发生时间 |

不变量：

1. `remainingQty ≤ qty`，且不可为负；
2. 谱系图必须无环（开工序前校验）；
3. 关键件扫码绑定后，批次与工单的关联不可手动删除；
4. 批次状态为 `CONSUMED` / `EXPIRED` 时不可再投入生产。

---

## InspectionOrder 检验单

绑定工序任务或工单，是质量闭环的载体。

###InspectionPlan 检验计划

| 字段 | 说明 |
|---|---|
| `code` / `name` | 计划编码、名称 |
| `inspectionType` | `FIRST`（首检）/ `PATROL`（巡检）/ `FINAL`（终检）/ `INCOMING`（来料检）/ `OUTGOING`（入库检） |
| `materialId` | 适用物料（可空，按工序适用） |
| `operationId` | 适用工序（可空） |
| `sampleRule` | 抽样规则（全检 / 抽样数 / AQL，JSON） |
| `items` | 检验项列表：`name` / `spec` / `upper` / `lower` / `unit` / `method` |

###InspectionOrder 检验单

| 字段 | 说明 |
|---|---|
| `docNo` | 检验单号 `QI<yyyyMMdd><4位序号>` |
| `planId` | 引用检验计划 |
| `operationTaskId` / `workOrderId` | 关联对象 |
| `batchNo` | 受检批次 |
| `inspectionType` | 检验类型 |
| `sampleQty` | 抽样数量 |
| `result` | `PASS` / `FAIL` / `CONCESSION`（让步接收） |
| `inspectorId` / `inspectedAt` | 检验员、时间 |
| `status` | 见 [状态机](state-machine.md) |

###InspectionItem 检验记录

| 字段 | 说明 |
|---|---|
| `inspectionOrderId` | 所属检验单 |
| `itemName` / `spec` | 检验项、规格 |
| `measuredValue` | 实测值（数值或文本） |
| `upper` / `lower` | 规格上下限（冗余，便于 SPC） |
| `judgement` | `OK` / `NG` / `SKIP` |

###NCR 不合格品

| 字段 | 说明 |
|---|---|
| `docNo` | NCR 单号 `NCR<yyyyMMdd><4位序号>` |
| `inspectionOrderId` | 来源检验单（可空） |
| `sourceType` | `INSPECTION` / `PRODUCTION` / `CUSTOMER_RETURN` |
| `defectCode` / `description` | 缺陷代码、描述 |
| `qty` | 不合格数量 |
| `disposition` | `REWORK` / `REPAIR` / `SCRAP` / `CONCESSION` / `RETURN_SUPPLIER` |
| `status` | `OPEN` / `REVIEWING` / `PROCESSING` / `CLOSED` |
| `reviewerId` / `reviewedAt` | 评审人、时间 |

不变量：

1. `result=FAIL` 必须生成 NCR（或明确豁免记录）；
2. 关键工序 `inspectionRequired=true` 时，检验未通过工单不可流转；
3. `CONCESSION` 需记录审批人；
4. NCR 处置为 `REWORK` 时，返工后必须重新检验；
5. 检验数据一旦 `CONFIRMED` 不可修改，只能追加复检单。

---

## MaterialIssue 领料发料单（M7-B）

挂在工单上的物料消耗单据，头 `wo_material_issue` + 行 `wo_material_issue_line`。

| 字段 | 说明 |
|---|---|
| `doc_no` | `MR` + yyyyMMdd + 4 位序号 |
| `work_order_id` / `work_order_doc_no` | 必填，领料必须归属工单（工单已取消不可领料） |
| `issue_time` / `issued_by` | 发料确认时写入 |
| 行 `material_id` / `material_code` | 引用 ERP 物料；无本地物料缓存，编码为冗余展示 |
| 行 `required_qty` / `issue_qty` | 需求量可空；实发必须 > 0 |
| 行 `batch_id` / `batch_no` | 可空；空表示不做批次管理，只扣数量不碰台账 |

不变量：

1. 单内同物料合计实发 ≤ 合计需求（登记了需求时）；
2. 同工单同物料累计发放 ≤ 累计登记需求（不含已取消单据）——BOM 落地前的兜底；
3. 绑定批次必须属于该物料（30027），扣减走 `BatchService.consume`（数量不足 30014）；
4. 发料确认后不可改，退料/冲销未启用（`REVERSED` 留位）；
5. 每行生成一次 ERP 出库调用，幂等键 `MR:<单号>:<行号>`。

---

## Material 物料缓存（M7-C）

ERP `base_material` 的只读快照，**不是聚合根**：MES 侧没有创建/修改入口，只能由同步任务写入。

| 字段 | 说明 |
|---|---|
| `erp_material_id` | 唯一业务键，所有 MES 单据引用这个值（不是本地 id） |
| `code / name / category / unit / spec` | 主数据快照 |
| `purchase_price / sale_price` | 价格快照 |
| `erp_updated_time` | 增量水位 |
| `sync_time` | 上次落库时间 |

不变量：

1. 同一租户下 `erp_material_id` 唯一（部分唯一索引，`deleted = FALSE`）；
2. ERP 逻辑删除后本地缓存同步删除，历史单据只保留 `material_code` 文本快照，不回填；
3. 同步失败不阻塞业务：领料页在缓存缺失时提示"先点同步物料"，而不是允许空 ID 提交。

## 跨聚合不变量

| 规则 | 说明 |
|---|---|
| 租户隔离 | 所有业务表带 `tenant_id`，由拦截器自动拼接，业务代码不手写 |
| 两阶段一致性 | 工单完工触发谱系、库存、检验更新时，同一事务内完成；跨系统（ERP）走 Outbox 最终一致 |
| 幂等 | 所有外部入口（ERP 回调、报工提交、检验提交）必须带幂等键，见各接口契约 |
| 审计 | 关键状态变更写 `OperationLog`（谁、何时、从什么状态到什么状态、原因） |
| 时间口径 | 所有时间戳用 UTC 存储，展示按厂区时区转换 |

---

## 与 ERP 的实体映射（摘要）

| MES 实体 | ERP 对应 | 方向 |
|---|---|---|
| `productMaterialId` / `materialId` | `base_material.id` / `.code` | ERP → MES（同步） |
| `supplierId` | `base_supplier.id` | ERP → MES（同步） |
| `sourceOrderNo`（生产订单） | 待 ERP `生产订单` 模块落地 | ERP → MES |
| 完工入库 / 领料出库 | ERP `inventory/inbound` / `inventory/outbound`（V16 开放接口） | MES → ERP（Outbox） |

详见 [ERP 对接契约](erp-integration.md)。
