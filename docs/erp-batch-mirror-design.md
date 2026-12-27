# M112：ERP 批次按需镜像（领料选批对齐 ERP 真实批次）

- 状态：设计待确认
- 前置：M111（领料出库批次降级与回写）已上线，是本期的基础设施兜底
- 对标：SAP 批次管理（MCHB 批次库存 / MCHA 批次主数据）、Odoo `stock.lot` —— 批次库存与批次档案分离，库存是「批次 + 库位 + 物料」四维，档案只放属性

## 1. 问题

M111 把「批次对不上 → 整单卡死」变成了「降级 FIFO + 回写实际批次」，但它兜的是症状，根因一行没动。

根因是**两套批次体系各自独立生成批号，从未对齐**：

| 侧 | 批次台账 | 批号怎么来 | 建档入口 |
|----|---------|-----------|---------|
| ERP | `inv_stock`（库存桶，四维 `tenant+物料+仓+批次`） | 采购/生产入库时按 `C-<materialId>-<yyyyMMdd>-<seq>` 生成；未传批次则落 `DEFAULT` | 入库自动 |
| ERP | `base_batch`（批次档案，属性） | 入库时 `BatchService.ensureBatch` 自动建档 | 入库自动 + 手工 |
| MES | `tr_batch`（批次台账 + 属性合一） | `BatchServiceImpl.nextBatchNo`：`<物料编码>-<yyyyMMdd>-<序号>` | 只有手工 HTTP + DemoDataSeeder，**没有任何从 ERP 同步的通道** |

真机数据可直接印证（2026-12-27 M111 验收后 `wo_material_issue_line.batch_no` 分布）：
`MAT-002-20261216-9001` 11 条、`MAT-001-20261216-*` 若干、`ACC-M12-20261215-0001` 4 条、`MES-E2E-001-20261215-0001` 1 条 —— 全是 MES 自造；ERP `inv_stock` 里这些桶一个都不存在，真实桶是 `DEFAULT` 与 `C-2128703411397332993-20261226-0001`。

M111 之后的状态是：领料照样塞假批号 → ERP 30001 → 每次都要多打一次请求降级 → 批次回写成「ERP 实际动到的串」。**能用，但每条领料都在走异常路径**，且 MES 页面上的批次与 ERP 追溯对不上（用户点追溯看到的是 MES 假批次号）。

第二个结构性障碍：`tr_batch.batch_no` 是**全局唯一**（V6 `batch_no VARCHAR(64) UNIQUE`）。而 ERP 的 `DEFAULT` 是「该物料不按批次管理」的公共桶，**每个物料都有**——一旦要镜像 ERP 批次进 `tr_batch`，两个物料的 `DEFAULT` 必撞唯一键。

## 2. 目标与非目标

### 目标
1. **MES 领料选批弹窗里列的，就是 ERP 真有货的批次**（含可用量、效期、来源单号）
2. 选中 ERP 批次后，MES 谱系（`GenealogyEdge`）仍完整——`batch_id` 必须能落到 `tr_batch` 记录上，不能只留一个字符串
3. ERP 不可用时 MES 领料不瘫痪：返回本地已有候选并标记「数据可能过期」，不抛异常
4. 顺手消掉 `DEFAULT` 桶撞唯一键的结构性隐患，让「无批次管理」的物料有一条正常路径（不选批次，由 ERP 自动 FIFO）

### 非目标（本期明确不做）
- **不做定时全量同步**。只做「领料选批时按物料按需拉一次」，不建调度、不建同步状态机
- **不做 MES → ERP 的批次档案推送**。成品批次已由完工入库（`WorkOrderCompletedHandler` 传 `productBatchNo`）在 ERP 侧 `ensureBatch` 自动建档，链路是通的
- **不改 M111 的降级逻辑**。它从「每条领料都走」退回「真正的兜底」
- 不做批次效期告警、不做跨仓批次调拨联动、不做批次成本分项追溯
- 不新增批次相关权限码（复用 `tra:batch`）

## 3. 关键设计

### 3.1 ERP 侧：批量批次可用量开放接口（本期 ERP 唯一改动）

```
GET /api/v1/open/v1/inventory/batches
  ?materialIds=2128703411397332993,2128703411653185538   # 逗号分隔，≤50 个，超出 10001
  &warehouseId=2132785395342073858                        # 必填
  &onlyAvailable=true                                     # 默认 true：只回 quantity>0
```

授权：`SCOPE_inventory:read`（与既有 `/inventory/stocks` 同 scope，无需新迁移、无需给 app 授权）。

返回 `List<OpenBatchStockView>`：

| 字段 | 来源 | 说明 |
|------|------|------|
| materialId / materialCode | `inv_stock` + `base_material` | 物料编码供 MES 展示与建镜像 |
| warehouseId / batchNo | `inv_stock` | |
| quantity | `inv_stock.quantity` | **可用量口径，与库存台账完全一致**：ERP 的出库校验用的就是这个字段，MES 不做二次扣减 |
| lockedQty / qcQty / blockedQty | `inv_stock` | 单列返回供页面解释「有量但都在质检/冻结」，不参与可用量计算 |
| costPrice | `inv_stock.cost_price` | 移动加权平均 |
| expiryDate / supplierBatchNo / inspectionStatus / batchStatus / sourceType / sourceDocNo | `base_batch`（可空） | 批次档案属性，ERP 未建档时全空，不报错 |

**硬规则：不返回 `DEFAULT` 桶。**

`DEFAULT` 的语义是「该物料在 ERP 不按批次管理」，把它当批次返回等于教 MES 去造一个假批次——正是 M111 的病根。接口返回里没有该物料的任何行 = 该物料走「不选批次，ERP 自动 FIFO」。

排序：`expiry_date NULLS LAST, batch_no`（FEFO，无到期日排最后），MES 侧不再重排。

### 3.2 MES 侧：`tr_batch` 结构对齐（迁移 V57）

```sql
ALTER TABLE tr_batch ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'MANUAL';  -- MANUAL / ERP
ALTER TABLE tr_batch ADD COLUMN warehouse_id BIGINT;                            -- 仅 ERP 镜像批次有值
ALTER TABLE tr_batch ADD COLUMN erp_synced_time TIMESTAMP;                      -- 上次从 ERP 同步的时刻
DROP INDEX tr_batch_batch_no_key;                                               -- V6 的全局唯一
CREATE UNIQUE INDEX uk_tr_batch_material_no ON tr_batch (tenant_id, material_id, batch_no) WHERE deleted = FALSE;
CREATE INDEX idx_tr_batch_material_source ON tr_batch (material_id, source);
```

> 唯一键从「批号全局唯一」改成「物料内批号唯一」，与 ERP `uk_inv_stock(tenant, material, warehouse, batch)` 的语义对齐（MES 侧少一个仓库维度，因为 MES 只对接单仓；`warehouse_id` 只作留痕，不进唯一键——否则同一批号换仓拉一次就要建两行，MES 没有跨仓业务）。

历史数据不迁移：既有行 `source` 默认 `MANUAL`，语义正确（它们本来就是 MES 自造的）。

### 3.3 落地位置：端口在 execution，实现在 openapi

已核实模块依赖：`trace` 依赖 `common/framework/execution`，**不依赖 `openapi`**；`openapi` 依赖 `common/framework/base/execution`，**不依赖 `trace`**。而 `ErpOpenApiClient` 在 `openapi`、`tr_batch` 的实体与 Mapper 在 `trace`，两边都到不了对方。

采用与 `MaterialConsumePort` 完全同构的写法（那一个是「execution 声明、trace 实现」）：

- **`execution` 声明端口** `com.yichen.mes.execution.trace.ErpBatchSource`：`List<ErpBatchSnapshot> fetch(Long materialId, Long warehouseId)`，不可达时抛异常由上层转 stale
- **`openapi` 实现端口** `com.yichen.mes.openapi.adapter.ErpBatchSourceAdapter`：内部只做 `ErpOpenApiClient.fetchBatches(...)` → `ErpBatchSnapshot` 的搬运，不含业务判断；`warehouseId` 为空时用 `defaultIssueWarehouseId` 补齐（ERP 的批次桶是「仓 + 物料 + 批号」四维，不带仓问不出任何桶）
- **`trace` 实现镜像** `ErpBatchMirrorServiceImpl`：注入 `ObjectProvider<ErpBatchSource>`，用 `orderedStream().findFirst()` 择一实现（多实现时 `getIfAvailable()` 会抛 `NoUniqueBeanDefinitionException`，AGENTS 坑 53）——ERP 集成未启用（无实现 Bean）时直接从「ERP 不可达」分支返回本地存量，不报错

> 修订记录（实施后回填）：初版把端口写在 `trace/port` 下，编译期即失败（`openapi` 里不存在该包），已改到 `execution/trace` 与 `MaterialConsumePort` 同处。

### 3.4 镜像服务 `ErpBatchMirrorService`

```java
BatchCandidateView listForIssue(Long materialId, Long warehouseId);
BatchCandidate     adopt(Long batchId);   // 同名冲突的人工解法，见本小节末
```

**流程**

1. 调 ERP `batches?materialIds=<id>&warehouseId=`
2. 逐条 upsert 到 `tr_batch`，按 `(material_id, batch_no)` 查：
   - **不存在** → 新建：`batchType=INCOMING`、`source=ERP`、`qty = remainingQty = ERP 本次 quantity`、`status` 按映射（ERP 档案 `FROZEN`→`LOCKED`，`EXPIRED`→`EXPIRED`，其余 `AVAILABLE`）、`expireDate`、`warehouseId`、`erpSyncedTime=now`
   - **存在且 `source=ERP`** → 只更新 `remaining_qty`（以 ERP 为准）、`status`（同上映射）、`erp_synced_time`；**绝不覆盖 `qty`**——`qty` 是「累计入库量」这个事实，每轮同步都覆写就等于把历史抹掉（同 AGENTS 坑 51 的「累计量 + 冲减量」原则）
   - **存在且 `source=MANUAL`**（手工批次与 ERP 批号撞名）→ **一行不改**，只在该条返回值上标 `conflict=true`。让运维人工决定「这条手工批次是不是其实对应 ERP 那批」——自动认领会悄悄改变已有谱系的语义。
     **这一条命中时不要再把该行加进候选**：它会被「本地手工批次」那一步以 `conflict=true` 收一次，两处都收会出现同一个 `batchId` 两行、且一行 conflict 一行不 conflict（真机踩到，见 §10）
3. ERP 调不通（`ErpCallException`）→ 查本地存量：`source=ERP` 的行标 `stale=true`，**手工批次照常返回且 stale=false**（手工批次本来就不依赖 ERP，ERP 抖动不该让车间连手工料都领不了）；返回 `syncError` 文案；**不抛异常**（风控/查询类默认「查不到就放行 + 留痕」，AGENTS 坑 65）
4. ERP 返回空 → 返回空列表 + `noBatchManaged=true` 提示位

**认领（`adopt`）：同名冲突的唯一人工出口**

真机现实：M111 的出库降级回写会用 **ERP 批号**建本地手工行，于是「本地已有同名手工批次」是常态而不是例外——保守策略意味着 `source=ERP` 的行几乎永远建不出来。所以必须有一个人工确认的动作：

- 只对 `source=MANUAL` 的行生效；已认领（`source=ERP`）直接返回现状
- **必须先向 ERP 核实该批号确实存在于该物料该仓**，否则人可以把任意手工批次标成 ERP，`source` 字段就等于没有；ERP 不可达时**报错不改数据**（写操作不能套用查询的「查不到就放行」）
- 认领只改：`source=ERP`、`remaining_qty`（按 ERP 刷新）、`status`、`expire_date`、`warehouse_id`、`erp_synced_time`；**`qty` 与谱系边一律不动**
- 端点 `POST /api/v1/trace/batches/{id}/adopt-erp`

**返回结构 `BatchCandidate`**

```
batchId          tr_batch.id（前端选批回传用；MANUAL 冲突项也带，便于用户复用）
batchNo
materialId / materialCode
source           ERP / MANUAL
remainingQty     ERP 镜像批次 = 上次同步的可用量；手工批次 = 本地余量
expireDate
warehouseId
stale            true 表示本次没连上 ERP，数值可能过期
conflict         true 表示「手工批次与 ERP 批号同名，需人工认领」
```

**返回结构 `BatchCandidateView`**：`candidates` / `noBatchManaged` / `stale` / `syncError` / `syncedTime`

### 3.5 不变量（本期最重要的一条）

**ERP 是库存真值，MES 镜像批次的 `remaining_qty` 不参与充足性拦截。**

`BatchServiceImpl.consume` 现在有 `remainingQty < qty → BATCH_QTY_ERROR 批次剩余数量不足` 的硬校验。对 `source=ERP` 的批次，这条校验必须跳过：

- 镜像量是「上次同步那一刻」的快照，MES 消耗只做展示性递减；真实可用量在 ERP，拦截由 ERP 完成（不够则 30001 → M111 降级兜底）
- 若 MES 也拦，会出现「ERP 明明有货、MES 说不够」的双头校验冲突：MES 单仓配置可能与 ERP 实际出库仓不一致、幂等缓存回放的结果不会更新镜像、别人在 ERP 直接出库也不会通知 MES

其余行为不变：照常写谱系边、照常把 `remaining_qty` 递减（可为负，仅作展示，同步时被 ERP 值覆写回正）。

本地批次（`source=MANUAL`）的行为**完全不变**，包括余量硬校验。

### 3.6 领料侧接线

- `GET /api/v1/trace/batches/available?materialId=&warehouseId=` → 直接委托 `ErpBatchMirrorService.listForIssue`；`POST /api/v1/trace/batches/{id}/adopt-erp` → `adopt`
- **权限：与同控制器其他批次接口一致，不加 `@PreAuthorize` 注解**。这是车间领料的前置步骤，收紧成 `tra:batch` 会让没有该权限的发料人员打不开选批下拉
- 领料建行：`batchId` 指向 `MANUAL` 或 `ERP` 都接受（向后兼容）。**原设计的 `erpMissing=true` 标记取消**——前端在选批时已经知道该物料在 ERP 是否有批次（`noBatchManaged`），建行时再回传一个同样的信号只会变成页面上一片黄色提示；真要标黄也该标在选批处，而不是保存之后
- `issue()`：既有逻辑不变——`consumePort.consumeForIssue` 从 `tr_batch` 取批号回写行，`batchNo` 就是 ERP 真实批号，载荷带过去后 ERP 不再 30001（实测见 §10）
- **`batchId` 为空**（无批次管理物料）：`issue()` 里已有 `if (line.getBatchId() != null ...)` 分支自然跳过本地扣减，载荷 `batchNo=null` → ERP 自动 FIFO
- 退料：M111 把降级行的 `batch_id` 显式置 NULL，退料侧 `restoreForIssue(issueLine.getBatchId(), ...)` 对 NULL 已有跳过分支（沿用）。新行有 `batch_id`，退料走正常路径

### 3.7 前端（MES 管理端）

**实施口径（与原设计不同，以本节为准）**：领料页的选批控件是**行内 `el-select`**，不是独立弹窗/表格。为它再套一层三列表格弹窗会多两次点击、且弹窗与行数据要双向同步，收益不抵成本。因此信息落在下拉与下拉下方一行提示里：

| 位置 | 内容 |
|------|------|
| 下拉选项文字 | `ERP · <批号>（剩 N）` / `<批号>（剩 N）` + `（上次同步值）`（stale）+ `⚠与本地手工批次同名`（conflict） |
| 选项右侧小标签 | `ERP` 绿 / `手工` 黄 |
| 下拉下方提示行 | 三种空态各一句：「ERP 暂不可达（原因），以下为上次同步结果，实际可用量以 ERP 为准」/「该物料在 ERP 没有真实批次（不按批次管理），可直接发料，ERP 按先进先出自动分配」/「该物料在此仓没有可用批次」 |
| 提示行右侧按钮 | `从 ERP 刷新`（清该物料缓存后重拉）；选中 conflict 行时额外出现 `认领为 ERP 批次` |
| 物料未选 | 下拉禁用，提示「先选物料」 |

候选按物料缓存（`availMap[materialId]`）：同一物料多行只打一次 ERP；编辑草稿时逐行补拉，保证已存 `batchId` 能显示成批号而不是裸 id。

> 修订记录：原设计写的是「来源 / 可用量 / 效期 三列 + 弹窗顶部刷新按钮」。实施改为下拉标签化，理由是选批是行内高频动作，弹窗会增加操作层级；三列信息在 `<label>` 里已能表达。`效期`列取消，改为已在数据库侧按 FEFO 排序（先到期先出），选第一条即最优先。

## 4. 改动清单

**ERP 仓（1 新 2 改 1 测试）**

| 文件 | 改动 |
|------|------|
| `yichen-erp-openapi/.../dto/OpenBatchStockView.java` | 新增：批次桶 + 档案属性合并视图 |
| `yichen-erp-openapi/.../service/OpenApiBatchQueryService.java` | 新增：批量查 `inv_stock`（排除 `DEFAULT`）+ 左连 `base_batch` 补属性 + FEFO 排序 |
| `yichen-erp-openapi/.../controller/OpenApiController.java` | 改：+1 个 `GET /inventory/batches` |
| `yichen-erp-admin/src/test/java/com/yichen/OpenApiBatchQueryTest.java` | 新增：8 例 |

**MES 仓（1 迁移 + 7 改 + 4 新 + 1 测试）**

| 文件 | 改动 |
|------|------|
| `db/migration/V57__batch_erp_source.sql` | 新增：三列 + 唯一键改造 |
| `yichen-mes-trace/.../entity/Batch.java` | 改：+`source` / `warehouseId` / `erpSyncedTime` |
| `yichen-mes-trace/.../service/impl/BatchServiceImpl.java` | 改：`consume` 对 `source=ERP` 跳过余量硬校验 |
| `yichen-mes-trace/.../trace/ErpBatchSource.java` | 新增：端口（trace 声明） |
| `yichen-mes-trace/.../dto/ErpBatchSnapshot.java` | 新增：ERP 批次快照（端口的入参出参类型） |
| `yichen-mes-trace/.../service/ErpBatchMirrorService.java` | 新增：接口 |
| `yichen-mes-trace/.../service/impl/ErpBatchMirrorServiceImpl.java` | 新增：镜像 upsert / 降级 / 冲突标记 |
| `yichen-mes-trace/.../dto/BatchCandidate.java` | 新增：候选视图 |
| `yichen-mes-trace/.../controller/BatchController.java` | 改：+`GET /available` |
| `yichen-mes-openapi/.../client/ErpOpenApiClient.java` | 改：+`listBatches(materialIds, warehouseId)` |
| `yichen-mes-openapi/.../adapter/ErpBatchSourceImpl.java` | 新增：端口实现（只搬运，不含业务判断） |
| `yichen-mes-execution/.../MaterialIssueServiceImpl.java` | 改：建行时标 `erpMissing`（响应体提示，不拦） |
| `yichen-mes-ui/src/views/execution/MaterialIssue.vue` | 改：选批弹窗三列 + 刷新按钮 + 三种空态 |
| `yichen-mes-admin/src/test/java/com/yichen/mes/ErpBatchMirrorTest.java` | 新增：12 例 |

> 依赖方向已核实（见 §3.3）：`trace` 不能依赖 `openapi`，`openapi` 不依赖 `trace`，所以端口 `ErpBatchSource` 放 `trace`、实现在 `openapi`，与 `MaterialConsumePort` 同款。

## 5. 测试（Testcontainers + 真实 PostgreSQL，禁 H2）

### ERP `OpenApiBatchQueryTest`（8 例）
1. `returnsBatchBucketsForMaterials`：两物料三种批次的桶全部返回，含 `quantity` / `lockedQty` / `costPrice`
2. `excludesDefaultBucket`：只落 `DEFAULT` 桶的物料返回空（**本期核心断言**）
3. `onlyAvailableFiltersZeroQty`：`quantity=0` 的桶默认不返回，`onlyAvailable=false` 时返回
4. `joinsBatchArchiveAttributes`：`base_batch` 有档案时带出效期/供应商批次号/检验状态
5. `missingArchiveReturnsNulls`：无档案时属性为 null 而不是报错
6. `sortsByExpiryThenBatchNo`：有到期日在前、无到期日 `NULLS LAST`
7. `rejectsMoreThanFiftyMaterials`：51 个物料抛 10001
8. `otherTenantBatchesInvisible`：跨租户不可见

### MES `ErpBatchMirrorTest`（17 例，实施后新增 5 例）
1. `mirrorsErpBatchIntoTrBatch`：首次同步建 `source=ERP` 行，`remainingQty` = ERP `quantity`，`warehouseId`/`erpSyncedTime` 落值
2. `resyncUpdatesRemainingQtyNotQty`：ERP 量变化后二次同步只改 `remaining_qty`，`qty` 保持首次值（**坑 51 断言**）
3. `frozenBatchMapsToLocked`：ERP `batchStatus=FROZEN` → `tr_batch.status=LOCKED`
4. `expiredBatchMapsToExpired`：`EXPIRED` → `EXPIRED`
5. `manualBatchWithSameNoNotOverwritten`：手工批次与 ERP 批号相同时不改行，返回 `conflict=true`
6. `erpUnavailableReturnsStaleCandidates`：客户端抛异常 → 返回本地存量 + `stale=true`，**不抛异常**，且行级 `stale` 也置位
7. `erpEmptyReturnsNoBatchManaged`：ERP 返回空 → `noBatchManaged=true`
8. `consumeErpBatchSkipsQtyGuard`：镜像余量 5 领 8 不报 `BATCH_QTY_ERROR`，谱系边照写、`remaining_qty` 变 −3
9. `consumeManualBatchStillGuards`：手工批次余量不足仍报错（**反向验证：不变量没有放宽到手工批次**）
10. `defaultBucketNeverMirrored`：ERP 不返回 `DEFAULT`，本地也不会凭空建 `DEFAULT` 行
11. `sameBatchNoDifferentMaterialsCoexist`：两物料同批号 `B0001` 可同时存在（唯一键改造断言）
12. `mirrorIsIdempotent`：连续两次同步不产生重复行
13. `erpUnavailableStillReturnsManualBatches`：ERP 不可达时手工批次仍在候选里、不标 stale（真机修订，原实现漏了）
14. `sameNoManualAppearsOnceInCandidates`：同名冲突在候选里只出现一行（真机踩到重复，见 §10）
15. `adoptPromotesManualBatch`：认领后 `source=ERP`、余量按 ERP 刷新、`qty` 不变、不多建行
16. `adoptRejectsUnknownBatchNo`：ERP 查不到该批号 → 30016 且不改数据
17. `adoptFailsWhenErpUnavailable`：认领时 ERP 不可达 → 报错不改数据（写操作不放行）

**反向验证（每条只让目标用例红）**
- A：把 `consume` 的跳过条件去掉 → 只有 `consumeErpBatchSkipsQtyGuard` 红（实测 12 例 1 失败）
- B：把 `resync` 改成同时覆写 `qty` → 只有 `resyncUpdatesRemainingQtyNotQty` 红（实测 12 例 1 失败）
- C：`stale` 分支改成直接抛异常 → 只有 `erpUnavailableReturnsStaleCandidates` 红（实测 12 例 1 error）
- D：`stale` 分支去掉手工批次 → 只有 `erpUnavailableStillReturnsManualBatches` 红（实测 13 例 1 失败）

## 6. 真机验收步骤（已全部执行，结果见 §10）

1. 重打 ERP jar → 重启 18080；重打 MES jar → 重启 18081（7 个环境变量 + `--spring.data.redis.port=16379`）
2. `curl` 直调 `GET /api/v1/open/v1/inventory/batches?materialIds=<MAT-002>&warehouseId=2132785395342073858`（带签名），核对返回的批号与 `psql: select batch_no, quantity from inv_stock where material_id=...` 逐行一致，且**不含 `DEFAULT`**
3. 打开 MES 领料单编辑页，物料选 MAT-002 → 打开选批下拉 → 应看到 ERP 真实批次 `C-2128703411653185538-...`（若该仓只剩 `DEFAULT` 则显示「可直接发料」空态）
4. 选 ERP 批次建行 → 提交发料 → 查 `wo_material_issue_line.batch_no` 应等于 ERP 批号、`batch_id` 非空；查 `sys_outbox` 与 ERP 日志应**没有 30001 与降级提示**（本期目标：异常路径归零）
5. 造一个「手工批次」领料单 → 确认仍走 M111 降级且回写成功（回归不破）
6. 停掉 ERP（`kill -9 $(lsof -ti tcp:18080)`）→ 打开选批下拉 → 应显示 `stale` 候选而**不是报错**；恢复 ERP
7. `psql` 核对 `tr_batch` 中 `source='ERP'` 行数与 ERP 该物料实际批次数一致

## 7. 浏览器回归（e2e `m112-erp-batch-mirror.mjs`，实测 11 项全绿）

1. 选批下拉出现 ERP 真实批次（`ERP · <批号>（剩 N）`）
2. 候选带 `ERP` 来源标签
3. `从 ERP 刷新` 每行都有入口，点击后无 error toast
4. 绑 ERP 批次保存成功；点「发料」→ 确认框 → 成功（判据：success toast 或首行状态变「已发料」双保险）
5. 领料详情抽屉里批次号 = ERP 批号
6. 领料列表零 `el-message--error`
7. 同名冲突（MAT-001）在候选里被标出来；选中后出现「认领为 ERP 批次」入口
8. 全程零 pageerror / 零 `code≠0`

> 已知坑（AGENTS 169）：抽屉/弹窗取值必须用 `.el-drawer:visible` / `.el-dialog:visible`，不能 `.first()`——关闭后残留在 DOM 的不可见实例会让 `innerText` 拿到无关文本，反向断言还会静默为真。本期新增两条 e2e 经验：① 抽屉还要按标题过滤（`.filter({ hasText: /新建领料单|编辑领料单/ })`），否则会选中残留的详情抽屉；② `act()` 的发料会弹 `ElMessageBox`，不点确认后续点击全被 `el-overlay` 拦截，表现为「元素可见但点不动」。

## 8. 风险

| 风险 | 应对 |
|------|------|
| **模块依赖方向** | 已核实并定案：端口 `ErpBatchSource` 在 `execution`、实现在 `openapi`（§3.3）。若后续 `ErpOpenApiClient` 下沉到 `common`，只删一个 adapter 即可 |
| 镜像余量与 ERP 漂移 | 已定：镜像量不参与拦截，只做展示；每次打开下拉刷新 |
| 手工批次与 ERP 批号撞名 | `conflict=true` + 人工「认领」入口（§3.4）；自动认领会篡改既有谱系语义 |
| **M111 回写行使冲突成为常态** | M111 的出库降级会用 ERP 批号建手工行，真机 MAT-001/MAT-002 各有一条 → 认领动作不是「罕见兜底」而是常规操作，前端入口必须显眼（已放在提示行） |
| 历史 30+ 条假批次行仍指向不存在的 ERP 桶 | 本期不回溯改历史（M111 已把发过的行回写成真实批次）；未发料的草稿行用户重新选批即可 |
| 选批下拉每次打开都打 ERP | 单物料单仓一次请求，量级 = 批次数（个位数），可接受；同一物料多行共用一次结果，不做跨会话缓存避免「缓存掩盖 ERP 无货」 |
| 退料对 ERP 批次回补 | 退料载荷批次来自 `batch_no`，ERP 侧按批次加回；M111 置 NULL 的降级历史行沿用旧路径，本期不改 |

## 9. 实施顺序

1. 核对模块依赖方向（`yichen-mes-trace/pom.xml`、`yichen-mes-openapi/pom.xml`），确定镜像服务落地模块
2. ERP：DTO + Service + Controller + `OpenApiBatchQueryTest` 8 例 + 反向验证 → 真机 curl 核对
3. MES：迁移 V57 → 实体 → `consume` 放宽（含反向验证）→ 镜像服务 → 端点 → `ErpBatchMirrorTest` + 四条反向验证
4. MES 前端：选批下拉标签化、三种空态、`从 ERP 刷新`、`认领为 ERP 批次`
5. 真机验收 §6 七步 + e2e §7
6. 文档同步（AGENTS 章节 + 坑、DEPLOYMENT、.env.example 若新增开关）→ 提交推送 → 查 CI

## 10. 实测结果（2026-12-27 真机）

### 10.1 ERP 侧（curl + 签名，凭据同 MES 集成配置）

| 物料 | 开放端点返回 | `inv_stock` 台账 | 结论 |
|------|--------------|------------------|------|
| MAT-001 `2128703411397332993` | `C-…-20261226-0001` 14 | `C-…` 14 + `DEFAULT` 0 | 一致，`DEFAULT` 被排除 |
| MAT-002 `2128703411653185538` | `C-…-20261226-0001` 19 | `C-…` 19 + `DEFAULT` 93 | 一致，`DEFAULT` 93 **没有**被带出 |

无 `warehouseId` → `{"code":10001,"message":"缺少必填参数：warehouseId"}`。

### 10.2 MES → ERP 发料闭环

| 项 | 实测值 |
|----|--------|
| 领料单 | `MR202612270001`（MAT-002 / 2 件 / 绑已认领 ERP 批次） |
| `wo_material_issue_line` | `batch_id=2136803561265221634`、`batch_no=C-2128703411653185538-20261226-0001` |
| `sys_outbox` | `MATERIAL_ISSUED` / `send_status=SENT` / `retry_count=0` / `last_error=bizNos=[MO20261227-006]`（ERP 回执单号，非错误） |
| ERP `inv_transaction` | `trans_type=MES_OUT`、`biz_no=MR202612270001`、`batch_no=C-…-0001`、`quantity=-2`、`cost_amount=16.0000`（2 × 8.0000） |
| ERP `inv_stock` 该批次 | 19 → 17，`DEFAULT` 93 未动 |

**没有 30001、没有降级**——本期目标（正常路径不落到异常分支）达成。

### 10.3 ERP 停机降级（§6 第 6 步）

`kill -9` 掉 18080 后调 `/trace/batches/available`：

```
code=0 stale=true syncError=无法连接 ERP（http://127.0.0.1:18080/api/v1/open/v1/inventory/batches?mater...
  C-2128703411653185538-20261226-0001 | ERP    | 剩15 | stale=true
  MAT-002-20261216-9001               | MANUAL | 剩2  | stale=false
```

不报错、ERP 行标 stale、**手工行照常可选**。ERP 重启后 `stale=false`、`remainingQty` 回到 ERP 真值。

### 10.4 实施中修掉的三个问题（都是真机暴露、单测原本没锁）

1. **同名冲突在候选里出现两次**：`upsert` 命中手工行时原样返回该行，调用方无条件 `candidates.add(...)`，随后 `manualCandidates` 又把它以 `conflict=true` 收一次 → 同一个 `batchId` 两行、一行 conflict 一行不 conflict，页面看起来像两个不同批次。修法：只在 `source=ERP` 时收录，手工冲突行统一由 `manualCandidates` 收（用例 `sameNoManualAppearsOnceInCandidates` 锁死）。
2. **ERP 不可达时手工批次也被吞掉**：`stale` 分支只查 `source=ERP` 的行，ERP 一抖动车间连手工料都领不了。修法：`stale` 里补 `manualCandidates`，且手工行 `stale=false`（用例 `erpUnavailableStillReturnsManualBatches` 锁死）。
3. **`source=ERP` 的行在真机几乎建不出来**：M111 回写造的手工行批号就是 ERP 批号，撞唯一键 → 永远走冲突分支。补「认领」动作（§3.4），真机对 MAT-002 认领后余量由 99（假值）纠正为 19（ERP 真值），`qty=100` 未动。
