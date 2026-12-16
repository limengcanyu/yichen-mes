# M10-A 组件投入工序 + 按工序倒冲

> 对标基线：SAP 生产订单的 BOM 行「工序分配（Operation Assignment）」、Oracle WIP 的 Component Requirement `operation_seq_num`、
> 用友/金蝶的「用料清单-工序」、Odoo MRP 的 `bom_line.operation_id`。
> 主流 ERP/MRP 都不把组件一律挂在末工序：谁消耗、在哪道工序消耗，是 BOM 的组成信息而不是执行时的临时判断。

## 1. 问题

M8-E 的倒冲（`BackflushServiceImpl`）已经打通，但口径是「**末工序一次性扣全部倒冲组件**」，代码里明确写着：
「只认末工序：一期单层 BOM，组件在成品形成时才真正被消耗」。

这在两种真实场景下会算错：

1. **中间工序就要动料**：总装线在 seq 20 装壳体、seq 30 贴标，壳体本该在 seq 20 消耗，现在全压到末工序 seq 30。
   后果是工序级成本、工序级在制、线边库存全部错位，MES 侧看 seq 20 已完工却没有任何领料记录。
2. **末工序之前就报废**：seq 20 报废 5 件，如果组件只挂在末工序，这 5 件对应的组件永远不扣，
   损耗会挂在库存里「凭空消失的物料」。

## 2. 边界

**做**
- `base_bom_line.operation_seq`：组件投入工序（空 = 末工序，存量数据行为不变）；
- BOM 保存时校验工序归属（路线存在则必须在路线工序集合内；路线不存在则禁止指定）；
- 倒冲按「当前报工工序」取匹配组件：`operation_seq = 当前 seq`，末工序额外取 `operation_seq IS NULL`；
- 跨工序累计封顶继续生效（同一物料被两个工序引用也超不过 BOM 总需求）；
- BOM 页面行编辑加「投入工序」下拉（来自 BOM 引用路线的工序序号）。

**不做（记入待办）**
- 多级 BOM 展开与半成品子工单（M10-B）：需要父子层级、逐层需求、半成品入库/领用闭环，单独一个组件；
- 替代料 / 组件优先级（SAP 的 alternative item）；
- 按工序的领料建议（`MaterialSuggestService` 仍按整单口径，一期够用）；
- 反查「某工序历史扣了哪些批次」的工序级台账（现有单据行已带 `operation_task_id`，需要时再聚）。

## 3. 数据模型（V23）

```sql
ALTER TABLE base_bom_line ADD COLUMN IF NOT EXISTS operation_seq INT;
COMMENT ON COLUMN base_bom_line.operation_seq IS
  '组件投入工序序号（base_operation.seq）；空 = 末工序（兼容一期）。仅当 BOM 引用了工艺路线时可填';
```

- 只加一列，不加索引：BOM 行数量级很小（十几到几十行），按 `bom_id` 索引取回后在内存里分组；
- 测试库 `schema.sql` 同步补列（H2 与 PG 都是 `INT`，无需特殊处理）。

## 4. 规则

### 4.1 保存 BOM 行

1. `operationSeq` 为空 → 落 NULL，语义「末工序投入」；
2. `operationSeq` 非空且 BOM 没有 `routingId` → `PARAM_ERROR`：「BOM 未引用工艺路线，不能指定投入工序」；
3. `operationSeq` 非空且 BOM 有 `routingId` → 必须是该路线已存在的 `base_operation.seq`，否则 `PARAM_ERROR`；
4. 校验只做「值合法」，不做「同工序重复」之类的限制：同一组件本来就只能一行（已有唯一约束）。

### 4.2 按工序倒冲

报工提交后（`BackflushService.run(reportId)`）：

1. 取报工的工序任务 `task.seq`；
2. 组件集合 = `backflush = TRUE` 且（`operation_seq = task.seq`，或 `operation_seq IS NULL` 且 `task.seq` 是末工序）；
3. 集合为空 → 直接返回（不建单、不落 `wo_backflush`、不报异常），这是正常路径：中间工序没有挂组件；
4. 有集合 → 按 `BomQty.demand(qtyPer, lossRate, report.qualifiedQty, baseQty)` 算本次需求，
   上限仍用「BOM 总需求 − 该物料已倒冲量」封顶；
5. 领料单仍复用 `MaterialIssueService.issueBackflush`（单号 `MR`，`issue_type=BACKFLUSH`），
   单据行带 `operation_task_id`，所以按工序反查扣料有据可依；
6. 缺料/建单失败的口径不变：落 `wo_backflush`（`PARTIAL`/`FAILED`）+ 异常事件，补领接口按整单缺口补。

### 4.3 与既有口径的关系

| 既有能力 | 本组件后的行为 |
|---|---|
| 齐套校验 `ShortageCheckService` | 不变，仍按整单需求（工序拆分不影响「够不够」的判断） |
| 领料建议 `MaterialSuggestService` | 不变，仍按整单需求减已领 |
| 用料差异 `MaterialVarianceService` | 不变，仍按工单汇总需求与实际净耗对比 |
| 差异补领 `supplement(id)` | 不变，仍按整单缺口补（工序信息不参与补领选料） |
| 存量 BOM（全部 `operation_seq` 为空） | 行为与 M8-E 完全一致，末工序一次扣完 |

### 4.4 一个已知取舍

中间工序倒冲时用的是**这道工序的合格数**，不是整单产出。若某组件挂在 seq 20，
而 seq 20 报工分多次提交，累计扣料 = Σ(每次合格数 × 单位用量)，最终与「总产出 × 单位用量」一致，
不会因为分批报工而多扣或少扣（每批都受总需求封顶）。

## 5. 接口与页面

后端：
- `POST/PUT /api/v1/base/boms` 的行结构新增 `operationSeq`（可空）；
- `GET /api/v1/base/boms/{id}` 的 `lines[]` 增加 `operationSeq` 与 `operationName`（方便页面直接显示工序名，不用二次查）；
- 倒冲没有新增接口，行为变化在 `BackflushServiceImpl.run`。

前端（`/base/bom` 编辑页）：
- 行表格新增「投入工序」列：显示 `seq + 工序名`，空显示「末工序」；
- 行编辑弹窗新增下拉：选项 = 引用路线的工序（`10 下料`、`20 总装`…）+ 默认项「末工序（留空）」；
- BOM 未选路线时该下拉禁用并提示「先选择工艺路线才能指定投入工序」；
- BOM 详情与工单抽屉的倒冲记录不受影响。

## 6. 测试清单

`BomOperationBackflushTest`（新建，6 例）：
1. BOM 行带 `operation_seq=10` 保存成功，详情回显 `operationSeq` 与 `operationName`；
2. BOM 未引用路线却指定 `operation_seq` → `PARAM_ERROR`；
3. BOM 引用路线但 `operation_seq` 不在路线工序里 → `PARAM_ERROR`；
4. 三行 BOM（A 挂 seq 10、B 挂 seq 20=末、C 不挂）：报 seq 10 只扣 A；
5. 报末工序 seq 20 扣 B 与 C（不挂的归末工序），且 A 不会被二次扣；
6. 存量行为：三行全不挂 → 末工序一次扣完，中间工序报工不产生倒冲流水。

`BackflushTest` / `BackflushSupplementTest` 要求保持全绿（回归存量口径）。

## 7. 验收标准

- `mvn -pl yichen-mes-admin -am clean package` 全绿（138 + 6 = 144 tests）；
- `npm run build` 通过；
- 真机：给 MES-E2E-001 的 BOM 把 MAT-001 挂到 seq 10、MAT-002 挂末工序，
  工单首工序报工后 `wo_backflush` 只出现 MAT-001 的扣料，末工序报工后才扣 MAT-002；
- 浏览器：BOM 编辑页能选工序、详情页能显示「10 下料」，无 pageerror。

## 8. 风险

| 风险 | 处理 |
|---|---|
| 存量 BOM 全部为空 → 若改错默认值，末工序不再扣料，库存凭空不扣 | 6 例测试里专门覆盖「全不挂仍在末工序扣」，且 `operation_seq IS NULL` 的匹配条件只在末工序分支生效 |
| 中间工序先报工、末工序后报工，同一物料被两处引用时超扣 | 沿用「BOM 总需求 − 已倒冲量」封顶，跨工序共用同一个 `issuedBackflushQty` |
| 前端下拉选项依赖路线，路线为空时用户困惑 | 下拉禁用 + 明确提示，不静默吞掉用户输入 |
| 工序号被路线改版后失效（老 BOM 指向不存在的 seq） | 倒冲时匹配不到任何行即跳过（不报错），并在文档标注：改路线后应复制 BOM 重新发布 |
