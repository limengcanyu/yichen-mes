# M123 领料批次分配只认 ERP 有桶的批次（事前校验）

> 状态：设计待确认（2026-12-30）
> 依赖：M111（批次降级与回写）、M112（ERP 批次按需镜像）、M121（同步前置校验范式）、M122（本地红冲）
> 迁移：MES 新增 **V64**（`tr_batch.erp_bucket`）；ERP 不动（V99）

## 1. 要解决的问题

MES 的批次台账 `tr_batch` 有两类来源：

| `source` | 怎么来的 | 与 ERP 的关系 |
|---|---|---|
| `ERP`（M112） | 领料选批弹窗按需从 ERP `/inventory/batches` 拉下来 upsert | 批号一一对应，`remaining_qty` 与 ERP 同步 |
| `MANUAL` | 期初导入、手工建批、完工入库、M119 之前的委外发料 | **ERP 可能根本没有这个批号桶** |

而批次分配 `MaterialConsumePortImpl.allocate(materialId, qty)` 只看本地三个条件——`status=AVAILABLE`、`remaining_qty > 0`、未过期；**完全不看 `source`**。于是：

1. 倒冲（`BackflushServiceImpl`）与手工领料都可能选中一个 ERP 没有的 `MANUAL` 批号；
2. 事件推到 ERP，ERP 按 `batchNo` 精确扣桶 → 「库存不足：可用 0」；
3. M111 降级为「不带批次、跨批 FIFO」再试一次：
   - ERP 该物料**总量够** → 降级成功（`MATERIAL_ISSUED` 变 `SENT`，但 MES 本地记的批次是假的，ERP 记的是真批次）；
   - ERP 该物料**总量不够** → 降级也失败 → 死信 `DEAD`。
4. 死信只能走 M122 撤销，而撤销会把料**回补到那个自造批次**上——账实差不但没消，反而在 MES 侧又长出一堆「ERP 没有的库存」。

真机实例 `MB202612170002`（`NORMAL/BACKFLUSH`，`WO202612170002`）：`MAT-001` 80 件、`MAT-002` 50 件，批次 `MAT-001-20261216-9001` / `MAT-002-20261216-9001` 都是 `source=MANUAL`。ERP 侧 `MAT-001` 只有 14 件可用（另一个批次 `C-2128703411397332993-20261226-0001`），`MAT-002` 只有 1 个批次数十件。**本地台账有 80 件，ERP 只有 14 件**——这条单无论怎么重推都不可能成功。

**结论：这不是投递层的 bug，是「分配时把本地台账当成了真库存」。** 修的地方在分配，不在重试。

## 2. 核心口径

> **「本地有」不算有，「ERP 有」才算有。**

这条与 M47/M121 的判断同源：一个数字若用来回答「这笔料现在能不能发出去」，它的真相源只能是 ERP 的可用量；MES 的 `remaining_qty` 只回答「本系统台账记得多少」。两者不一致时，以 ERP 为准，并把差额暴露给人看，而不是靠重试或撤销把它糊过去。

## 3. 决策

### D1 分配前批量问一次 ERP，并把结果落成本地批次

在**建单之前**（倒冲在 `BackflushServiceImpl` 组行阶段、手工领料在 `MaterialIssueServiceImpl.post` 校验阶段），用一次请求拉全单组件的 ERP 批次：

```
GET /open/v1/inventory/batches?materialIds=<组件物料逗号串，≤50>&warehouseId=<默认领料仓>&onlyAvailable=true
```

- 复用 M112 的 `ErpBatchMirrorService` 落地逻辑（upsert `source=ERP` 行、只覆写 `remainingQty`、同名 `MANUAL` 批标 conflict），**新增批量入口** `refreshFor(materialIds, warehouseId)`；
- 同时刷新 `tr_batch.erp_bucket`（见 D5）：本次出现在 ERP 返回里的批号 → `YES`；本地有、本次没出现 → `NO`；本次未查（ERP 不可达/物料未查）→ 保持 `UNKNOWN`。
- **一次请求覆盖全单**，不做「每行一次」——一张倒冲单常有 5~20 个组件，逐行请求会把一次报工拖成 20 次往返；ERP 侧本来就支持 50 个物料一批。

### D2 分配规则改成「三档可选」，自造批次退出

`MaterialConsumePort` 增加带白名单的重载（原无参重载保留给「不接 ERP」的测试/降级场景）：

```
List<BatchAllocation> allocate(Long materialId, BigDecimal qty, ErpBatchScope scope);
```

`ErpBatchScope` 三种形态：

| 形态 | 来源 | 分配行为 |
|---|---|---|
| `BATCHED(batchNos)` | ERP 返回该物料有 N 个真桶 | **只从** ① `source=ERP` 且批号在集合内 ② `source=MANUAL` 且批号在集合内（同名同桶）中分配；集合外的本地行一律不参与 |
| `NO_BUCKET` | ERP 返回该物料 0 行（说明 ERP 不按批次管理，走 `DEFAULT` 桶） | 按本地 FEFO 正常分配（本地必须记账），但**事件 payload 的 `batchNo` 必须置空**，让 ERP 自己 FIFO |
| `UNKNOWN` | ERP 不可达 / 未启用集成 | 按本地 FEFO 分配，`batchNo` **也置空**（见 D4），并留痕 |

排序仍沿用现有 FEFO（到期日升序、无到期日最后、同组按 id）——排序逻辑不动，只加「可选集合」这一层过滤。

### D3 数量拦截前移到提交段

- 判据用 **ERP 可用总量**（`BATCHED` 形态下集合内批号 `remaining_qty` 之和），**不用**本地 `remaining_qty` 之和。
- `NO_BUCKET` / `UNKNOWN` 两档**不做数量前置拦截**：ERP 返回 0 行时拿不到「总可用量」，硬按本地量拦会误杀（本地有账的常规场景）。这两档由本地台账逻辑与 ERP 出库校验兜底。
- 倒冲：`need > erpAvailable` → **整行不扣**，落 `BACKFLUSH_SHORTAGE` 事件（安灯可见），文案点名三个数：
  `ERP 可用 14，本次需 80（本地台账 80，其中批次 MAT-001-20261216-9001 在 ERP 无桶）`。
  注意「整行不扣」是实施中修出来的：先扣再抛会让整单回滚成 `BACKFLUSH_FAILED`（技术错误），安灯看到的是「失败」而不是「缺料」。
- 手工领料：同口径抛 `30002 物料不足`（MES 的 `INSUFFICIENT_MATERIAL`；注意 MES 的 `30001` 是工单状态，别混），文案同样点名三个数。
- 这样「本地扣了、ERP 扣不掉」的差额**根本不会产生**，车间在报工那一刻就看到缺料，而不是第二天在死信台账里发现。

### D4 降级口径：ERP 不可达时「放行但走最不可能失败的路」

| 场景 | 行为 |
|---|---|
| 集成未启用（`yichen.mes.erp.enabled=false`） | 走本地 FEFO，`batchNo` 置空，`remark` 不额外标（无 ERP 时批次本来就无意义） |
| 集成启用但**调用失败**（超时/5xx/401） | 走本地 FEFO，`batchNo` **置空**，`remark` 加 `[M123] ERP 批次校验不可用，已按本地 FEFO 分配并由 ERP 自动选批`，日志 warn |
| 集成启用、调用成功但该物料无桶 | `NO_BUCKET`，见 D2 |

关键：**不可达时不要「拿本地批号硬推」**——那正是现在产生死信的路径。置空 `batchNo` 等于把「选哪批」的决定权交回 ERP，最坏情况是 ERP 总量不足（那本来也不该发），不会产生「批号不存在」这一类必死错误。

`remark` 列宽 500 已由 M111 的幂等追加逻辑控制，这里沿用 `[M123]` 前缀 + 幂等（已含则不追加）。

### D5 自造批次打标与停用（`tr_batch.erp_bucket` + `VOID` 状态）

- V64 加列 `erp_bucket varchar(8) NOT NULL DEFAULT 'UNKNOWN'`（`YES` / `NO` / `UNKNOWN`），随 D1 的镜像结果刷新。
- 新批次状态 `VOID`（「ERP 无桶，停用」）：`status` 是 `varchar(16)` 且无 CHECK，**不需要改列，只需要代码里认这个值**。`VOID` 批次：不参与 `allocate`、不出现在选批弹窗、批次台账按状态筛掉。
- 运维端点 `POST /api/v1/trace/batches/{id}/void`，body `{reason}`（必填）：
  - 守卫：`source=MANUAL`、`erp_bucket=NO`、`remaining_qty=0`（有货先撤销/退料）、状态不是已 `VOID`；
  - 成功后置 `VOID` + `remark` 追加 `[M123] 停用：reason`。
- 批次台账页加「ERP 桶」列（有 / 无 / 未校验）与「停用」按钮（`canVoid` 判定与后端一致）。

### D6 历史单 `MB202612170002` 的收口顺序

1. 先走 M122 的 `POST /execution/outbox/{id}/revoke-local` 撤销（回补 `MAT-001` 80 件、`MAT-002` 50 件到本地自造批次）；
2. 再对这两个批次调 `void`（此时 `remaining_qty` 已回补 → **必须先撤销、再清零/停用**，否则守卫「有货不能停用」会拦）；
   实际操作：撤销后 `remaining_qty = 80 / 52`，先把这两个批次的 `remaining_qty` 通过既有「批次调整」能力清零（`POST /api/v1/trace/batches/{id}/adjust`，若已有）或直接把守卫放宽为「允许 `VOID` 时一并清零并留痕」。**设计选后者**：`void` 一次性完成「停用 + 余量清零 + 生成 `VOID` 流水」，理由是不给人留一个「停用了但还挂着库存」的中间态。
3. 事件已被 M122 置 `IGNORED`，不再重推；对账看板按 M122 的 `IGNORED` 早退判 `OK`。

> 注：撤销 + 停用两个动作合起来等于「承认这 80/50 件在 ERP 从来没存在过」，MES 侧把这笔账关掉并留痕。这就是账实差的正确收口方式——**不是把差额抹平，而是把它标成已知差异并退出流转**。

## 4. 契约

### 4.1 新增/变更端点（MES）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/trace/batches/{id}/void` | body `{reason}` 必填；回 `{id, batchNo, materialCode, clearedQty, status:"VOID", reason}` |
| POST | `/api/v1/trace/batches/verify-erp?materialId=` | **实施中补**：对单个物料强制拉一次 ERP 批次并刷新 `erp_bucket`，回 `{materialId, queried, describe, erpBatchNos, noBucketBatchNos}`。存在的理由：`erp_bucket` 原先只在发起领料/倒冲时被动刷新，「清理自造批次」这个场景没有单据可发，`NO` 永远打不上→停用按钮永不出现 |
| GET | `/api/v1/trace/batches` | 新增查询参数 `erpBucket`（YES/NO/UNKNOWN）、状态新增 `VOID`、新增 `keyword`（批次号/物料编码），排序改 `id desc` |
| GET | `/api/v1/trace/batches/available` | 候选 DTO 新增 `erpBucket` 字段（前端据此置灰 `NO`） |
| — | `MaterialConsumePort.allocate(materialId, qty, scope)` | 内部 SPI，新增三参重载（两参保留，老路径不动） |

### 4.2 错误码

| 码 | 常量 | 场景 |
|---|---|---|
| `30049` | `BATCH_VOID_REJECTED` | 非 MANUAL / `erp_bucket≠NO` / 已 VOID → 「该批次不允许停用」 |
| `30002` | 复用 `INSUFFICIENT_MATERIAL` | 手工领料 ERP 可用量不足，文案点名三数（MES 的 30001 是工单状态码） |

`30049` 已确认未被占用（当前最大为 M122 的 `30048`）。

### 4.3 事件载荷

`MaterialIssuedPayload.Line.batchNo` 语义收紧为：

- 有值 ⇒ **该批号在 ERP 一定有桶**（`BATCHED` 且命中集合）；
- 空值 ⇒ ERP 自行 FIFO（`NO_BUCKET` / `UNKNOWN` / 集成关闭）。

M111 的降级逻辑**保留**（并发抢库存仍可能导致 30001），但从此它只会处理「真的抢不到」而不是「批号根本不存在」。

## 5. 时序（倒冲，正常路径）

```
报工 qualifiedQty
  → 解析 BOM 倒冲行
  → materialIds = 全部组件
  → GET /inventory/batches?materialIds=... (一次)
      ├─ 成功 → refreshFor()：upsert source=ERP 行 + 刷新 erp_bucket
      │        → 每行 scope = BATCHED | NO_BUCKET
      └─ 失败 → scope = UNKNOWN（remark 留痕）
  → 逐行 allocate(materialId, need, scope)
      ├─ 可用 < need → fail(BACKFLUSH_SHORTAGE，"ERP 可用 X，本次需 Y")
      └─ 足够 → 组行（batchNo 按 scope 决定有值/空）
  → issueBackflush() 落单 + 写 outbox
```

## 6. 三点待确认

1. **判据改用 ERP 可用量**（D3），这意味着 `MB202612170002` 这类单今后在**报工时就失败**（安灯缺料），而不是「先扣本地、再在死信台账里躺着」。我倾向这个方向：车间的痛点是「报工成功但料其实没发」，早失败比晚失败好。
2. **ERP 不可达时 `batchNo` 置空**（D4），代价是 MES 页面记的批次与 ERP 实际批次会不一致（此时 MES 记的是「本地 FEFO 分配结果」，ERP 记的是它自己的 FIFO 结果）。可接受：既有 `recordBatch` 回写机制会在 ERP 返回后把实际批次写回领料行备注（M111 已实现），不一致只存在于「ERP 不可达」这个短暂窗口。
3. **`void` 允许一并清零余量**（D6 第 2 步），而不是要求先手工调整。代价是 Stop 一个批次会同时抹掉账面余量——所以守卫限定「`source=MANUAL` + `erp_bucket=NO`」，这类批次本来就不该有账。

## 7. 迁移

MES **V64**：

```sql
ALTER TABLE tr_batch ADD COLUMN IF NOT EXISTS erp_bucket varchar(8) NOT NULL DEFAULT 'UNKNOWN';
COMMENT ON COLUMN tr_batch.erp_bucket IS 'ERP 是否有该批号桶：YES/NO/UNKNOWN（M123）';
```

不做数据回填（历史批次保持 `UNKNOWN`，下次镜像时刷新）。`status` 不加 CHECK（要容纳 `VOID`）。

ERP 无改动，仍 **V99**。

## 8. 测试（`IssueBatchErpFirstTest`，MES）

| 例 | 场景 | 断言 |
|---|---|---|
| N1 | 本地有自造批次 80，ERP 另有真桶 100 | 分配到 ERP 桶；payload `batchNo` = ERP 批号；自造批次 `remaining_qty` 不变 |
| N2 | 本地自造批次够量，ERP 该物料 0 行（`NO_BUCKET`） | 分配本地批次，但 payload `batchNo` 为 **null** |
| N3 | ERP 可用总量 14 < 需求 80 | 不建领料单、落 `BACKFLUSH_SHORTAGE`，文案含「ERP 可用 14」「本次需 80」 |
| N4 | 手工领料同场景 | 抛 `30002`，无领料单落库、无 outbox |
| N5 | ERP 不可达 | 正常建单，`remark` 含 `[M123]`，`batchNo` 为 null，日志 warn |
| N6 | 镜像刷新 | 出现的批号 `erp_bucket=YES`；未出现的 `MANUAL` 批 `NO` |
| N7 | `void` happy path | 状态 `VOID`、`remaining_qty=0`、`remark` 含原因、生成清零流水 |
| N8 | `void` 守卫 | `erp_bucket=YES` 拒 `30049`；`source=ERP` 拒 `30049`；已 `VOID` 拒 |
| N9 | VOID 批次 | 不出现在 `allocate` 候选、不出现在选批弹窗 |
| N10 | `allocate` 兼容 | 原两参重载仍按本地 FEFO（不动老测试） |

反向验证（实红后恢复）：`allocate` 忽略 `scope` 白名单 → N1 红；数量判据改回本地 `remaining_qty` 之和 → N3 红；`VOID` 不参与过滤 → N9 红；`NO_BUCKET` 仍带 `batchNo` → N2 红。

回归批：`BackflushTest`、`MaterialIssueFlowTest`、`IssueBatchFallbackTest`、`ErpBatchMirrorTest`、`MaterialIssueReverseLocalTest`（M122 的撤销仍要能把 `VOID` 前状态处理对）。实测回归批 6 类 **65 例全绿**。

实施中被测试抓出来的四个缺陷（都已修在代码里，记下来免得后人重踩）：

1. `assertErpBatchScope` 判「ERP 不按批管理」时先看 `line.getBatchNo()` 是否为空就 `continue`——而倒冲建单的 `batchNo` 是在 `issue()` 的扣批次循环里才回填的，此处读到 null，零桶物料的 payload 照样带着 ERP 不认的批号。**判据必须落在 `materialId` 上**（`scope.noBucketOf`）。
2. `ErpBatchSourceAdapter.fetchAll` 在集成未启用时返回空 map，被 `resolve` 当成「已查询且每物料零桶」，会把所有领料事件的批号置空。改成**未启用返回 `null`**（约定 `null=没查`），`resolve` 见到 `null` 走 `unknown`。
3. `erpInsufficient` 必须先判再扣：先扣 14 再抛 30002 会让整单回滚成 `BACKFLUSH_FAILED`。改为**ERP 可用不足整行不扣**、直接记 shortage。
4. 测试桩必须 `implements Ordered` + `HIGHEST_PRECEDENCE`：`ErpBatchMirrorServiceImpl` 用 `orderedStream().findFirst()` 择一实现，`@Primary` 不参与这个排序（AGENTS 坑 53 的延伸）。

## 9. 前端

1. 批次台账（`views/trace/BatchTrace.vue`）：加「ERP 桶」列（`YES` 绿 / `NO` 红「ERP 无桶」 / `UNKNOWN` 灰「未校验」+ tooltip 解释三档）；状态字典加 `VOID/已停用`；筛选加「ERP 桶」「批次号/物料编码」；操作列加「停用」（`canVoid`：`source≠ERP` + `erpBucket=NO` + `status≠VOID`，与后端守卫一致）。
2. 停用弹窗：说明「① 批次置为已停用 ② 账面余量清零并生成流水 ③ 不再参与领料分配」。
3. 领料选批弹窗：`erpBucket=NO` 的批次置灰 + 「⛔ ERP 无桶，不可发料」。
4. 工具栏加「与 ERP 核对」：对当前页涉及物料逐个调 `verify-erp`，回来后刷新列表并用一条 `ElMessage.warning` 汇总「N 个批号在 ERP 无桶（批号…），可停用」。
5. e2e：`e2e/m123-batch-erp-bucket.mjs`（批次台账列/筛选/停用按钮消失 + 核对提示 + 选批弹窗只出 ERP 桶）。

## 10. 真机验收清单

1. ✅ 重打 MES jar（ERP 不动），重启，Flyway 到 **V64**（`batch erp bucket` success）。
2. ✅ 撤销 `MB202612170002`（M122 端点）→ 回补 `MAT-001` **80.0000**、`MAT-002` **52.0000**（写回自造批次，`status=AVAILABLE`）。
3. ✅ `void` 两个自造批次 → `MAT-001-20261216-9001` 清 **80**、`MAT-002-20261216-9001` 清 **52**；两条都 `status=VOID` + `erp_bucket=NO` + `remark` 带 `[M123] 停用：…（账面余量 X 清零）`，谱系表各一条 `VOID` 边（80 / 52）。
4. ✅ 新增 `POST /trace/batches/verify-erp` 并在真机调用：`MAT-001` 4 个无桶批号（含 `…-9001`）、`MAT-002` 1 个；两个物料各 1 个 ERP 真桶。
5. ✅ 造新倒冲（`WO202612300004`，planQty 2，两序）：seq10 报 1 台 → `MB202612300001`（`NORMAL/BACKFLUSH`，MAT-001 **2** @ `C-2128703411397332993-20261226-0001`）、seq20 报 2 台 → `MB202612300003`（MAT-002 **2** @ `C-2128703411653185538-20261226-0001`）；另一张 `MB202612300002` 为 seq10 第二台。三张 outbox 全 `SENT`，ERP 侧 `inv_transaction` **+3**（`MES_ISSUE/MES_OUT`，批号即 ERP 桶）、`fin_voucher` **+3**。
6. ✅ ERP 不足拦截：手工领料 `MAT-002` 需求 20（ERP 可用 13）→ `30002 物料 MAT-002 ERP 可用 13，本次需 20（本地台账另有未在 ERP 建桶的批次，不能用于出库）`，单据停在 `DRAFT`、未扣任何量、无 outbox；随后 `cancel`。
7. ✅ 浏览器回归 `e2e/m123-batch-erp-bucket.mjs` **16 OK / 0 FAIL**（截图 `e2e/ui-shots/m123-01..04`）；反向验证：`canVoid` 去掉 `status≠VOID` → 第 5 条实红（`停用=1`）后恢复。
8. ⚠️ 「ERP 总量不足的**倒冲**」只由单测 N3 覆盖，真机未追加（要造一张 planQty≫ERP 库存的工单，会真扣数十件 ERP 库存）。真机用同一判据的手工领料路径（第 6 条）验证了错误码与文案。
9. ✅ 对账看板：`MB202612300001/002/003` 三张都 `SENT`，未新增 `DEAD`；两个 `VOID` 批次在台账可见、已退出流转。

