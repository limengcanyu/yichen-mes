# M124 委外发料成本按行回写（ERP 开放行成本 + MES 落到领料行）

> 前置：M119 已交付「委外发料」`POST /open/v1/purchase/subcontracts/{bizNo}/issues`，当时代码注释明确写「成本回写留给 M120，等收货后按实际成本一次回写」。M120 做了收货与加工费摊入，**但没做这条成本回写**。M123 收口后，缺口台账里 5 条 `ISSUE` 全部显示「发料成本 0」，本期把它补上。ERP 侧零业务重算，只开放已有数据 + 补一个回指键。

## 1. 现状（动手前已核实的代码事实）

### 1.1 MES 侧：委外发料完全不写成本

`yichen-mes-openapi/.../outbox/MaterialIssueHandler.java#handleSubcontract` 只把整单提交给 ERP，成功后仅拼一条日志：

```text
return "issueNo=...，postedLines=...，cost=" + response.getTotalCostAmount() ...
```

与普通发料 `handleIssue` 的差别是决定性的：普通发料逐行调 `recordCost(...)`（`MaterialCostRecorder.recordIssuedCost` → `setIssuedCost` 覆盖写），委外发料整单一次提交，**一行都没写**。

`handleSubcontract` 的原注释是设计意图，不是临时偷懒：

> 成本回写留给 M120（收货与成本回写）：ERP 委外发料只回「本次成本合计」，不分行；按行硬摊会把尾差摊到某一行上，等收货后按实际成本一次回写更准。

其中「ERP 只回合计」这一半**是 MES 客户端的取舍，不是 ERP 的事实**（见 1.2）；「等收货后回写」这一半 M120 没有落地。

### 1.2 ERP 侧：行成本一直存在，只是没开放

`pur_subcontract_issue_item` 有 `cost_amount` / `unit_cost` 两列，委外发料过账时就写入。真机核对：

| 发料单 | 行 | 物料 | 数量 | cost_amount | unit_cost |
|---|---|---|---|---|---|
| SCL202612-015 | 1 | 2128703411653185538 | 6.0000 | 33.6486 | 5.6081 |
| SCL202612-014 | 1 | 2128703411653185538 | 6.0000 | 33.6486 | 5.6081 |
| SCL202612-013 | 1 | 2128703411653185538 | 3.0000 | 16.8243 | 5.6081 |
| SCL202612-012 | 1 | 2128703411653185538 | 2.0000 | 11.2162 | 5.6081 |
| SCL202612-011 | 1 | 2128703411653185538 | 6.0000 | 33.6486 | 5.6081 |
| SCL202612-010 | 1 | 2128703411653185538 | 4.0000 | 22.4324 | 5.6081 |

而 `SubcontractIssueWriteResponse` 只回 `totalCostAmount`（整单合计），`lines[]` 不存在。同样地，`pur_subcontract_item.issued_component_amount`（本行累计发料成本，1408 借方）早已累计，但 `SubcontractStatusView.Component` 只开放 `issuedQty`，没有 `issuedAmount`。

结论：**「不分行」是接口层的信息丢失，数据层从来没缺过**。MES 当年无法按行写，只能整单摊或干脆不写，于是选了不写。

### 1.3 回指缺口：ERP 发料单认不出是哪张 MES 单

`pur_subcontract_issue` 的列里**没有 `external_no`**，`SubcontractIssueWriteRequest` 也没有 `externalNo` 字段（只有 `idempotencyKey`）。对比 M118 的委外单（`pur_subcontract.external_no` 已落库，`GET /purchase/subcontracts?externalNos=` 按它查），发料单缺这一层。

后果：历史行无法按单号精确回填，只能靠「委外单号 + 物料 + 数量 + 日期」猜。真机上 `SC202612-010` 对应 4 张 MES 领料单（`MR202612290001/002/003/004`），前两张已 `REVERSED`，靠猜必然错配。

### 1.4 真机缺口台账现状

`GET /api/v1/execution/issues/cost-gaps` 返回 5 条，全部 `gapType=ISSUE`：

| 领料单 | 工单 | 物料 | 实发 | 已退 | 已发成本 | 已退成本 | 事件 |
|---|---|---|---|---|---|---|---|
| MR202612300002 | WO202612300002 | MAT-002 | 6 | 2 | **0** | 11.2162 | SENT |
| MR202612300001 | WO202612300001 | MAT-002 | 6 | 2 | **0** | 11.2162 | SENT |
| MR202612290004 | WO202612290001 | （空） | 10 / 9 / 6 | 0 | **0** | 0 | SENT |
| MR202612290001 | WO202612290001 | MAT-002 | 4 | 0 | **0** | 0 | SENT |
| MB202612170004 | WO202612170004 | MAT-002 | 10 | 3 | 56.0810 | **0** | SENT |

三处自相矛盾，都是这次要收口的：

1. **已退有成本、已发没有**：前两行退 2 件算出 11.2162，而发 6 件的成本是 0 → 账面「退了比发的还值钱」。退料成本能算出来，是因为 M121 的退货回执**带行明细**（`SubcontractReturnWriteResponse.lines[]`），发料回执不带。
2. **`expectedReturnedCost = null`**：台账无法校验「退的比例是否符合已发成本」，退料成本失去参照。
3. **`MB202612170004` 退 3 件成本 0**：这是 M121 之前的退货（12-17，当时契约没有 `lines[]`），属历史既成事实，**本期不回补**（无法从 ERP 反推当时单价之外的语义，且该行已 `SENT` 入账）。文档如实记录，台账标注为「历史无行成本」而非缺口。

另一个观察：`MR202612290004` 三行 `line_no` 全为 1、`material_code` 为空。这是真机造数留下的脏数据（当时为凑委外发料重复建单），**不属本期范围**，仅在回填时按「ERP 无对应发料单」标 `UNMATCHED`，不做数据修复。

## 2. 关键冲突

- **冲突一：按行写 vs 按整单摊。** M119 的顾虑（整单合计摊到行会有尾差）真实存在，但只要 ERP 开放行成本，这个顾虑自动消失——不需要摊，直接照抄。
- **冲突二：什么时候写。** M119 说「等收货后按实际成本一次回写」，但**发料行的成本在发料时刻就已经定型**（ERP 按加权平均出库成本写入 `pur_subcontract_issue_item.cost_amount`），收货只是把 1408 转成成品成本（`SubcontractService.receipt` 按 `issuedComponentAmount` 比例分摊），**不会回头修改发料行成本**。所以「等收货」既无必要，还会让缺口在「发料 → 收货」窗口里长期挂着。
- **冲突三：历史 4 行怎么补。** 没有 `external_no` 就无法精确回指。要么补键（需要 ERP 迁移 + 老数据补不了），要么按委外单 + 物料猜（会错配）。本期选择：**新单落键、老单标 `UNMATCHED` 交人工**，不猜。

## 3. 决策

### D1 ERP 发料单落 `external_no`，作为回指键

`pur_subcontract_issue` 加 `external_no varchar(32)`，唯一索引 `(tenant_id, external_no) WHERE deleted = false`。请求体加 `externalNo`（MES 领料单号），落库时写入；响应回显。

与 M118 委外单同构：**每张跨系统单据都留一个对方单号**，这是本项目「保留 externalNo / 幂等键 / 映射位」的既定原则，发料单漏了这一层才导致回填无从下手。

老数据 `external_no` 为空，不做补写（补写只能靠猜），回填时按「空 external_no」判为不可匹配。

### D2 ERP 发料写响应补 `lines[]`

`SubcontractIssueWriteResponse` 增加：

```text
lines: [{ lineNo, materialId, quantity, costAmount, unitCost }]
```

`lineNo` 取 `pur_subcontract_issue_item.line_no`（ERP 侧行号，与请求里 `componentLineNo` 不是一回事，见 D3 的匹配说明）。数据直接从刚落库的发料单行读，**不重算金额**。

### D3 MES 按行回写，用「请求顺序」而不是行号匹配

MES 发料 payload 的每行已有 `lineNo`（MES 领料行号）与 `issueLineId`。ERP 回执的 `lines[]` 是其内部行号，两边行号体系不同，**不能直接对齐**。

匹配规则：MES 提交时按 `payload.lines` 顺序构造请求 `lines`，ERP 按同一顺序过账（现有 `OpenApiSubcontractService.issue` 逐行 insert，顺序稳定）。因此回写按**下标**对齐：`response.lines[i]` → `payload.lines[i]`，用 `issueLineId`（缺失时按「单号 + lineNo」反查）定位领料行。

防线：两边行数不等时**不猜**——整批跳过回写并 `[M124]` 留痕（写 remark），由回填接口事后按行补。宁可漏写也不写错行。

写入口沿用 `MaterialCostRecorder.recordIssuedCost`（`setIssuedCost` 覆盖写），重投时 ERP 回放同一金额，不会翻倍。

### D4 历史回填复用既有端点，不新开入口

> 本节在实施时修订过：初版写的是「新增 `POST /api/v1/execution/issues/cost-backfill`」，落地时否掉了。

M107 已经有 `POST /api/v1/execution/issues/cost-gaps/backfill`（`MaterialCostBackfillService#backfill`），它本来就负责「按 ERP 行成本补齐 ISSUE 类缺口」。委外发料的缺口只是 `issue_scene='SUBCONTRACT'` 的同一件事，**再开一个端点等于同一动作两个入口**（AGENTS 坑 62：既有口径能用就就地改对，不并存）。因此：

- 端点、入参 `{ docNos: [] }`、返回结构全部沿用 M107/M109 的既有契约；
- 内部新增 `backfillSubcontract(issue, result, claimed)` 分支：用 `subcontract_no` 调 ERP `GET /open/v1/purchase/subcontracts/{bizNo}/issues`（D2 新增读口）拿到该委外单下全部发料单，逐张匹配本单再按行回写；
- 返回体沿用 `pricedLines / skippedLines / missingDocs / gapLinesAfter` 等既有字段（`pricedLines` 已含「按行定价」与「退料偏差纠正」两类，见 D9）。

幂等：已是非 0 的行跳过（不提供 `force` 覆盖——覆盖写会把人工修正冲掉）。

### D5 缺口台账区分「事件没成功」与「成本没回写」

`cost-gaps` 现有判据是 `issue_qty > 0 && issued_cost_amount = 0`，把两类完全不同的情况混成一条。加 `gapReason`：

| gapReason | 含义 | 处置 |
|---|---|---|
| `EVENT_FAILED` | outbox 事件非 `SENT`，ERP 没收到 | 重推 / 撤销（M122 通道） |
| `COST_MISSING` | 事件已 `SENT`，金额为 0 | 一键回填（D4） |
| `LEGACY_NO_LINE_COST` | 事件已 `SENT`，但 ERP 发料单在 M121 之前落库，取不到行成本 | 不给「回填」按钮；若该行还有退料偏差，「一键补齐」仍会按原领料单价重算（D9） |

前端台账加「原因」列与「可回填」标记；`COST_MISSING` 行给「回填」按钮（调 D4，单号粒度）。

`LEGACY_NO_LINE_COST` 的语义在真机验收时收窄过：初版写「只展示，不提供动作」，与实测行为不符——`MB202612170004` 被标成 LEGACY，但点「一键补齐」后 `returned_cost_amount` 由 0 纠正为 16.8243（= 56.081 / 10 × 3），退料偏差被消掉。原因是退料纠正不依赖 ERP 行成本，只按本地 `issued_cost_amount / issue_qty × returned_qty` 重算。前端文案已同步改为「ERP 发料单在 M121 之前落库，取不到行成本；若这行还有退料偏差，『一键补齐』仍会按原领料单价重算」。

### D6 放弃「收货后回写」

M119 设想的时机作废。理由见冲突二：发料行成本在发料时刻定型，收货不修改它。收货侧已有的 `componentCostAmount` 分摊逻辑**不动**——它分摊的是「已发成本转入成品」，前提正是发料行成本准确。

### D7 ERP 状态视图开放 `issuedAmount`

`SubcontractStatusView.Component` 加 `issuedAmount`（= `issued_component_amount`）。MES 页面「已发 / 待发」旁可直接看到已发金额；回填后用它做交叉校验（Σ 本委外单各次发料行成本 == 该组件累计发料成本）。

### D8 没有 `externalNo` 的历史单，按「行指纹」唯一命中回退匹配

D4 第一版只认 `externalNo == MES docNo`，真机上**完全无效**：那批历史发料单 `external_no` 全为 `null`（V100 之前落库，`SC202612-001`~`015` 无一例外），首轮回填 3 张单直接返回 `missingDocs=[MR202612290001]`。

回退规则（`MaterialCostBackfillService#matchByFingerprint`）：

1. 候选范围限定在**同一委外单名下**的 ERP 发料单（用 `subcontract_no` 反查已过滤）；
2. 排除已带 `externalNo` 的（属别的 MES 单）与本次调用中已被别的 MES 单认领的（`Set<String> claimedIssueDocs`）；
3. 指纹 = **行数相同 + 逐行数量相同 + 两边都有 `materialCode` 时编码相同**；
4. **唯一命中才写**，0 个候选或多个候选一律放弃（宁可漏补，不可错配）；
5. 物料 **id 不参与比较**——MES 与 ERP 的 `materialId` 是两套编号（跨系统传 id 必先回读，见 AGENTS/user 偏好），只有编码可比。

真机结果：`MR202612290001` → `SCL202612-010`、`MR202612300001/002` → `SCL202612-014/015` 均唯一命中；`MR202612290004` 是脏数据（`line_no` 全 1、`material_code` 空），三行里两行 `deleted=true`，实际只剩 6 件那行，因此唯一命中 `SCL202612-011`（33.6486），金额本身正确。

**已知限制（真机当前无此形态，仅登记）**：`claimed` 只在单次 `backfill` 调用内有效。若同一委外单下存在两张指纹相同的 MES 单、且分两次回填，理论上会各自认领同一张 ERP 发料单。彻底解决需要给 ERP 发料单加「已被认领」标记（一次性回指），本期不做。

### D9 退料偏差仍由「一键补齐」纠正，`pricedLines` 内部拆两段

M109 的退料覆盖重算（`returned_cost_amount` 按 `issued_cost_amount / issue_qty × returned_qty` 重算）与「有没有 ERP 行成本」无关，因此 D4 的回填动作在补齐发料成本后，同一轮里顺带纠正退料偏差：

- `pricedLines` = 本轮按行定价的行数 + 退料偏差纠正的行数（沿用 M109 既有字段语义，不新增返回字段）；
- 真机 `MR202612290001` 补齐 22.4324 后，同单退 2 件的 `returned_cost_amount` 由 0 变 11.2162（= 22.4324 / 4 × 2），「退了比发的还值钱」消失；
- 台账清零后再点「一键补齐」，返回 `gapLinesAfter = 0` 且前端提示「缺口已清零」（该提示用 `Number(gapLinesAfter)` 判 0 —— 后端 long 序列化成字符串 `"0"`，严格 `=== 0` 永不成立，曾出现「仍有 0 行缺口」的自相矛盾文案，浏览器回归抓到并修掉）。

## 4. 契约

### 4.1 ERP 新增/变更

**发料写接口**（原有，补字段）

```text
POST /open/v1/purchase/subcontracts/{bizNo}/issues
  externalNo?: string        // 新增：对方单号（MES 领料单号）
→ lines: [{ lineNo, materialId, quantity, costAmount, unitCost }]   // 新增
→ totalCostAmount / issueNo / postedLines / componentPending / idempotent   // 不变
```

**发料单查询**（新增）

```text
GET /open/v1/purchase/subcontracts/{bizNo}/issues
→ [{ issueNo, externalNo, issueDate, status, totalCostAmount,
     lines: [{ lineNo, materialId, quantity, costAmount, unitCost }] }]
```

**状态视图**（原有，补字段）

```text
GET /open/v1/purchase/subcontracts?externalNos=
→ items[].components[].issuedAmount    // 新增：本组件累计发料成本
```

**迁移**：`V100__subcontract_issue_external_no.sql`（加列 + 部分唯一索引）。

### 4.2 MES 侧

```text
POST /api/v1/execution/issues/cost-backfill
  { scene: "SUBCONTRACT", docNos?: string[] }
→ { scanned, filled, unmatched, unmatchedDocNos, filledAmount }

GET /api/v1/execution/issues/cost-gaps
→ 每条新增 gapReason: EVENT_FAILED | COST_MISSING | LEGACY_NO_LINE_COST
```

错误码复用，不新增：ERP 不可达走 `40001`，单据状态不符走 `30002`。

## 5. 链路时序（新单发料）

```text
MES 委外发料单 ISSUED
  → outbox MATERIAL_ISSUED（payload 带 scene=SUBCONTRACT / subcontractNo / lines[issueLineId,lineNo]）
  → ERP POST .../issues（req.externalNo = MES 单号）
      → ERP 落 pur_subcontract_issue（external_no）+ 行成本 + 凭证 借1408/贷1405
      → 回执 lines[]（行成本）
  → MES 按下标对齐，逐行 setIssuedCost
  → 台账「已发成本」有值，expectedReturnedCost 可算
```

## 6. 三点待确认

1. **`external_no` 唯一索引是否要加 `subcontract_id` 维度**：同一张 MES 领料单永远只对应一个委外单，按 `(tenant_id, external_no)` 全局唯一更严，也更能防「同单重推落到另一委外单」。（建议：全局唯一）
2. **回填是否允许覆盖非 0 值**：本期不做（`force` 不提供）。若将来发现回写错行，走人工 SQL + 台账留痕。
3. **`MR202612290004` 这类脏数据**（三行 `line_no` 全 1、`material_code` 空）是否一并清理：本期不清；只因两行 `deleted=true`、实际只剩一行，指纹唯一命中 `SCL202612-011` 而被正常回填。

## 7. 迁移

| 仓 | 脚本 | 内容 |
|---|---|---|
| ERP | `V100__subcontract_issue_external_no.sql` | `pur_subcontract_issue` 加 `external_no varchar(32)`；`CREATE UNIQUE INDEX uk_pur_subcontract_issue_external_no ON pur_subcontract_issue(tenant_id, external_no) WHERE deleted = false AND external_no IS NOT NULL` |
| MES | 无 | `issued_cost_amount` 列早已存在（M21-B） |

## 8. 测试清单

### ERP `OpenApiSubcontractIssueCostTest`（新，8 例）

1. 发料响应带 `lines[]`，金额与 `pur_subcontract_issue_item.cost_amount` 一致
2. `externalNo` 落库，回查接口能按它取到
3. 同 `externalNo` 二次提交 → 唯一索引拦下（或幂等命中，按现有语义）
4. 不传 `externalNo` 仍可发料（老客户端兼容），列留空
5. `GET .../issues` 按 `bizNo` 返回该委外单全部发料单 + 行明细
6. `GET .../issues` 对无发料单的委外单返回空数组（不抛错）
7. 状态视图 `components[].issuedAmount` 等于该组件各发料行 `cost_amount` 之和
8. 多组件多行发料时 `lines[]` 顺序与请求顺序一致（D3 的下标对齐前提）

### MES `SubcontractIssueCostTest`（新，落地 13 例）

1. 委外发料成功 → 各行 `issued_cost_amount` 等于回执行成本（N1）
2. 多行发料且 ERP 行号全为 1 → 按**下标**对齐，不串行（N2）
3. 回执行数 < 请求行数 → 整批不回写 + 留痕（N3）
4. ERP 响应无 `lines` → 不回写、标 pending（N4）
5. `issueLineId` 缺失 → 按「单号 + lineNo」反查（N5）
6. 事件重投（幂等命中）→ 金额不翻倍（N6）
7. 回填：`externalNo` 能对上（N7）
8. 回填：指纹不符 → 不写（N8）
9. 回填：已非 0 的行跳过（N9）
10. 台账 `gapReason` 三态（N10）
11. 回填：无 `externalNo` 但指纹唯一命中 → 写值（N11）
12. 回填：同指纹两个候选 → 放弃（N12）
13. 回填：ERP 发料单的 `externalNo` 属于别的 MES 单 → 不认领（N13）

反向验证（已做三条）：把 D3 的下标对齐改成按 `lineNo` 硬配 → N2 必红；去掉 D8 的「唯一命中」改「取第一个」→ N12 必红；去掉 `claimed` 认领集合 → N13 必红。

## 9. 前端

- 缺口台账（`CostGap.vue`）：加「原因」列（三态 tag：待回填 / 事件失败 / 历史缺行成本）、`COST_MISSING` 行加单行「回填」按钮；顶部「一键补齐」沿用；委外单号在领料单号下方以副行显示；结果提示判 0 用 `Number(gapLinesAfter)`。
- 委外工单抽屉组件区：`已发` 后面补「已发 ¥」（来自 D7 的 `issuedAmount`）。
- 不发新路由、不新增菜单（按 AGENTS 坑 49，菜单要改三处，这里不需要）。

## 10. 真机验收清单（M124 已完成）

- [x] ERP V100 迁移执行成功（`flyway_schema_history` version 100 success）
- [x] ERP `GET /open/v1/purchase/subcontracts/SC202612-010/issues` 返回 6 张发料单、每行 `costAmount/unitCost/batchNo` 齐全
- [x] 历史 15 张发料单 `external_no` 全为 null（证实 D8 的必要性）
- [x] 回填 `MR202612290001/300001/300002`：`pricedLines=3, missingDocs=[], gapLinesAfter=2`，库内 22.4324 / 33.6486 / 33.6486
- [x] 回填 `MR202612290004`（脏数据，唯一命中 `SCL202612-011`）→ 33.6486
- [x] `MB202612170004` 标 `LEGACY_NO_LINE_COST`，前端不给「回填」按钮，但「一键补齐」把退料偏差由 0 纠正为 16.8243
- [x] 台账清零：`total=0`、`gapLinesAfter=0`，前端提示「缺口已清零」
- [x] 退 2 件单：已发 33.6486 / 已退 11.2162，比例 1/3 与数量一致
- [x] D7 交叉校验：`items[].components[].issuedAmount = 33.6486`，与 `requiredQty 6 × qtyPerUnit 1` 一致
- [x] e2e `e2e/m124-issue-cost-gap.mjs` 7 断言全绿（含空台账空态、一键补齐提示）

