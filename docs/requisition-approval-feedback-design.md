# M31 采购申请审批回执（ERP 审批结果被 MES 消费）

> 对标：SAP `ME53N`（PR 审批状态 + 驳回原因可见）/ Odoo `purchase.order` 的 `state=rejected` 在需求侧可见。
> 本文只覆盖中小制造必需的一步：**MES 推出去的请购单被 ERP 驳回后，MES 要看得见、能重推**，不做推送通道、不做反向调用。

## 1. 问题（先讲事实）

M12-A 已做过「MES 现查 ERP 采购申请执行进度」：MES 页面点开「最近的推送」时调
`GET /api/v1/open/v1/purchase/requisitions/status?docNos=`，拿到 `status / orderNo / convertedQty / receivedQty`。
所以「被驳回」本身是**看得见**的（`status=REJECTED`）。真正缺的是三件：

### 1.1 缺陷：同明细快照的「复用」会把已驳回的单当成还能用（必修）

`PurchaseRequisitionPushService.push` 在新建批次前先查「今天已推过完全相同明细快照的 SUCCESS 批次」，命中就直接复用、不再往 ERP 推：

```java
PurchaseRequisitionPush sameDay = findSameSnapshotToday(payloadJson);   // status=SUCCESS AND payload_json=? AND 今天
if (sameDay != null) return new PushOutcome(toOutcome(sameDay, true), sameDay.getPayloadJson());
```

但 ERP 侧这张 PR 可能已经被**驳回**（`REJECTED`）。而 ERP 的在途统计只认 `SUBMITTED / APPROVED`
（`OpenApiQueryService.loadInTransit`），驳回后它不在途 → MES 重算净需求回升到原值 → 快照与驳回前**完全一致** → 必然命中复用。

**用户看到的现象**：点「生成请购单」，提示「复用批次 RP-…（已推送）」，ERP 里那张单是驳回状态，**什么都没重新买**。
这是「提示成功但业务没发生」，比报错更糟。

### 1.2 缺口：驳回原因看不到

MES 只拿到 `status`，看不到「为什么驳回」。用户只能进 ERP 翻审批记录。

### 1.3 缺口：审批进行中不可见

ERP 里走两级审批时，MES 侧只显示「已提交」，看不出「第 1/2 步」「按哪条规则在审」。

## 2. 方案取舍

| 方案 | 做法 | 结论 |
|------|------|------|
| 推（ERP → MES 回调） | ERP 审批落地/驳回时发 Outbox，调 MES 的写接口 | **否**。等于让 ERP 依赖 MES 的地址与密钥，把「MES 是 ERP 客户端」的单向关系做成双向；MES 侧还要再做一套 HMAC 校验与幂等 |
| **拉（扩展既有只读接口）** | 既有 `requisitions/status` 增加审批字段，MES 沿用现查 | **采用**。零新通道、零新密钥、零新 scope；ERP 侧只加只读投影 |
| 落库同步 | MES 定时任务拉 ERP 全量 PR 状态落表 | 否。为一个页面引入定时任务与状态表，得处理漏拉/重放，收益不成比例 |

**口径**：审批状态的权威始终在 ERP（`sys_approval_link` + Flowable 历史），MES 只在打开页面时现查、不落库（沿用 M12-A 的「现查不落库」）。

## 3. 口径（C1..C12）

- **C1 只加字段，不加接口**：扩展 `GET /open/v1/purchase/requisitions/status` 的响应，新增 5 个字段；路径、scope（`purchase:read`）、上限（20 个单号）都不变。
- **C2 审批状态与单据状态分两个字段**：`status` 仍是 PR 单据状态（`DRAFT/SUBMITTED/APPROVED/REJECTED/CONVERTED/CLOSED/MISSING`），新增 `approvalStatus` 表示审批链状态（`NONE / RUNNING / APPROVED / REJECTED / CANCELLED`）。**不要合并成一个字段**——「无匹配规则、单据停 SUBMITTED 等人点通过」（M30 C3 v2）在单据状态上和「审批中」是完全一样的 `SUBMITTED`，只有审批字段能区分。
- **C3 `NONE` 有三种来源，都归 NONE**：从未起过流程、流程已被作废连带取消、以及**引擎模块未安装**（openapi 拿不到端口）。调用方不要把 NONE 读成「审批通过」。
- **C4 驳回原因原文透出**：`rejectReason` 取 Flowable `ACT_HI_PROCINST.DELETE_REASON_` 去掉 `REJECT:` 前缀后的原文（与 ERP 内部 `ApprovalStateView.rejectReason` 同源、同一段代码口径），不做截断与措辞加工。
- **C5 审批进度只给「第几步 / 共几步」与规则名**：`currentStep / totalSteps / ruleName` 来自 `sys_approval_link` 的提交时快照（与待办箱完全同一份数据），**不查 Flowable 任务表**（多一次查、且待办箱与这里会给出不同答案）。
- **C6 一个单只取一条 link**：按 `(biz_type, biz_id)` 取**最新一条**（`deleted=false`，按 `id desc`）。重提会新建 link（M30 C10），旧的那条是历史。
- **C7 跨模块走 `common.spi` + `ObjectProvider`**：openapi **不能** import workflow（模块依赖方向：admin → 业务模块，业务模块之间不互相依赖）。新增只读端口 `ApprovalTracePort` 由 workflow 实现；openapi 侧缺失时字段全部留 null（`approvalStatus` 给 `NONE`），**不能让「workflow 未安装」变成开放接口 500**。
- **C8 批量取，不做 N+1**：端口一次收 `bizType + List<bizId>`，返回 `Map<bizId, 快照>`；最多 20 个单号（接口既有上限），一次 link 查询 + 一次历史流程实例查询。
- **C9 MES 侧复用判定改为「ERP 侧仍存活才复用」**：`SUCCESS` 批次只有回查得到 `status ∈ {SUBMITTED, APPROVED, CONVERTED}` 才复用；`REJECTED / CLOSED / MISSING` 一律不复用，照常新建批次（新 docNo = 新幂等键 = ERP 新单）。
- **C10 回查失败时保守不复用**：ERP 不可用时无法确认存活，宁可新建批次（推送本身若失败会落 `FAILED` 可重试），也不要把已驳回的单再复用一次。跳过复用打一条 WARN（含批次号与原因），便于运维追溯。
- **C11 重推 = 重新点「生成请购单」，不新增「按原快照重推」**：修完 C9 后，同明细快照不再被脏复用，点一次就按**当前**净需求生成新单（明细可能与原批次不同，这是正确的——驳回期间在途/结存都可能变了）。旧批次记录保持 `SUCCESS` 且 ERP 侧 `REJECTED`，页面显示「已驳回」，是新单的上一条。**刻意不做 `repost` 接口**：那会多一个「按旧快照重推」的语义，而旧快照正是需要被重新计算的东西。
- **C12 页面把动作指回主按钮**：驳回行的提示文案必须写清「点上方『生成请购单』按当前净需求重新推送」，不给行内再造一个按钮（同一动作两个入口，迟早两个入口逻辑漂移）。

## 4. ERP 侧改动

| 文件 | 改动 |
|------|------|
| `yichen-erp-common/.../spi/ApprovalTracePort.java` | **新增**。`Map<Long, ApprovalTraceInfo> trace(String bizType, List<Long> bizIds)` + record `ApprovalTraceInfo(String approvalStatus, String ruleName, Integer currentStep, Integer totalSteps, String rejectReason)` |
| `yichen-erp-workflow/.../spi/ApprovalTracePortImpl.java` | **新增**。查 `sys_approval_link`（最新一条）+ `historyService` 批量取 `DELETE_REASON_` |
| `yichen-erp-openapi/.../dto/RequisitionProgressView.java` | 加 `approvalStatus / ruleName / currentStep / totalSteps / rejectReason` |
| `yichen-erp-openapi/.../service/OpenApiQueryService.java` | 组装完 20 行后一次批量取审批快照并回填；端口缺失时 `approvalStatus=NONE`，其余 null |
| `yichen-erp-openapi/pom.xml` | 无（只依赖 common 的 spi） |

**不改**：`RequisitionProgressView` 的既有字段语义、接口路径、scope、20 单号上限、MISSING 行为。

## 5. MES 侧改动

| 文件 | 改动 |
|------|------|
| `yichen-mes-openapi/.../dto/ErpRequisitionProgress.java` | 加 5 个同名字段（与 ERP DTO 逐字段对应） |
| `yichen-mes-openapi/.../client/ErpOpenApiClient.java` | 映射新字段（无新请求） |
| `yichen-mes-execution/.../procurement/RequisitionProgress.java` | record 加 5 个字段 |
| `yichen-mes-execution/.../service/PurchaseRequisitionPushService.java` | `findSameSnapshotToday` 命中后加存活校验（C9/C10）；跳过时 WARN |
| `yichen-mes-ui/src/views/execution/Requirement.vue` | 「最近的推送」状态列：`REJECTED` 红标「已驳回」+ tooltip 原因；`RUNNING` 显示「审批中 x/y」；驳回提示指向「生成请购单」 |

**不加表、不加迁移**：MES 侧无需持久化审批状态（现查）。

## 6. 自审

- **Q1 为什么 MES 不在推送记录里存 `rejectReason`？** 存在本地就得同步、就得处理「ERP 驳回后又改回」这类不存在但需要回答的问题；现查只有一个真相源，代价是一次 20 单内的批量查询（页面本来就在查）。
- **Q2 复用判定要在事务内还是事务外调 ERP？** 现状 `push` 本身不是事务方法（先 insert PENDING 再调 ERP 再 update），复用校验也放在同一层，不新增事务边界。ERP 慢会拖慢这次点击——可接受，比错复用便宜。
- **Q3 回查失败也「不复用」会不会造成重复单？** 会产出新批次，但 ERP 侧幂等键是 `MES-<docNo>`（新 docNo → 新单）。重复单的风险来自「用户以为没推成功又推一次」，而重复单是可作废的（M11-D 已放开未转单作废），错复用是**静默丢采购需求**。选可作废的那种。
- **Q4 `approvalStatus` 用 link.status 还是动作值？** 用 link 的状态字面量（`RUNNING/APPROVED/REJECTED/CANCELLED`），与待办箱、`state` 接口一致；MES 侧再翻译成中文。别在 ERP 侧做中英混排。
- **Q5 20 个单号一次 link 查询会不会超？** 20 个 `biz_id` 的 `IN`，天然安全。
- **Q6 端口失效（workflow 未装）时 MES 会看到什么？** `approvalStatus=NONE` + 其余 null，MES 显示「未进入审批」。这与真实的「无匹配规则」在展示上一致——两者对 MES 的处理方式也一样（都按单据状态走），可接受。
- **Q7 会不会碰 M30 的 C2（审批进度不进业务表）？** 不会。审批数据只从 link 读，不写回 `pur_requisition`。
- **Q8 测试要造真审批链吗？** ERP 侧要（`ApprovalIntegrationTest` 已有的造规则+审单范式，新增 3 例断言 `requisitions/status` 的审批字段）；MES 侧用可注入的 `RequisitionProgressPort` 假实现（不需要真 ERP），3 例覆盖 C9/C10。

## 7. 测试计划

**ERP（3 例，加入 `ApprovalIntegrationTest` 或新建 `RequisitionApprovalTraceTest`）**
1. 无规则：提交 PR → `status=SUBMITTED` + `approvalStatus=NONE`。
2. 驳回：配置规则 → 提交 → 驳回（带原因）→ `status=REJECTED` + `approvalStatus=REJECTED` + `rejectReason` 原文一致。
3. 进行中：两级规则 → 提交 → 审一级 → `status=SUBMITTED` + `approvalStatus=RUNNING` + `currentStep=2/totalSteps=2` + `ruleName`。

**MES（3 例，`PurchaseRequisitionPushTest`）**
1. 同快照 + ERP 侧 `REJECTED` → 不复用，新建批次（docNo 不同）、推两次。
2. 同快照 + ERP 侧 `SUBMITTED` → 复用（原行为不退化）。
3. 回查抛异常 → 不复用且照常推送。

**真机验收**：ERP 配一条 PR 规则 → MES 推单 → ERP 驳回（写原因）→ MES 页面显示「已驳回 + 原因 + 审批规则名」→ 再点「生成请购单」→ 产生**新**单号、ERP 里出现新 PR。

## 8. 本次不做

- ERP → MES 的任何推送通道（C2 已定：拉模式）。
- 按原快照重推（C11）。
- MES 侧落库同步 / 定时任务。
- 审批超时、催办、驳回后自动改净需求（净需求本来就会重算；审批不参与需求口径）。

## 9. 交付记录

### 9.1 测试结果

**ERP（3 例，加在 `ApprovalIntegrationTest`）**
- `requisitionProgressWithoutFlowReportsNone`：无规则 → `status=SUBMITTED` + `approvalStatus=NONE`，规则名/步数全 null。
- `requisitionProgressCarriesRejectReason`：有规则 → 提交 → 驳回 → `approvalStatus=REJECTED` + `rejectReason` 原文一致（`驳回：` 前缀已剥）。
- `requisitionProgressShowsRunningStep`：三步规则 → 提交 → 审一级 → `approvalStatus=RUNNING` + `currentStep=2 / totalSteps=3` + `ruleName`。

单类 `ApprovalIntegrationTest` 20 例（原 17 + 3）全绿；ERP 全量 **234/234 通过**（`/tmp/m31-erp-full2.log`，BUILD SUCCESS）。

**MES（3 例，加在 `RequirementPushTest`）**
- `rejectedBatchIsNotReused`：同快照 + ERP `REJECTED` → 不复用，新建批次（docNo 不同），ERP 收到第二次推送。
- `progressFailureFallsBackToNewPush`：回查抛异常 → 不复用且照常推送（C10）。
- `runningApprovalStillReusable`：同快照 + ERP `SUBMITTED` → 复用原批次（C9 另一面，原行为不退化）。

`RequirementPushTest` 13 例（原 10 + 3）全绿（`/tmp/m31-mes3.log`）。

### 9.2 真机验收（2026-12-21，ERP 18080 + MES 18081 打真实 jar）

| # | 步骤 | 结果 |
|---|------|------|
| 1 | ERP 建 PR 审批规则（`PURCHASE_REQUISITION` / source=ALL / 金额 [0,∞) / 单级「采购主管审批」roleId=1） | `id=2134837848480710658` |
| 2 | MES 点「生成请购单」 | 批次 `RP20261221-001` → ERP `PR20261221-001`，`idempotent=false` |
| 3 | ERP 单据状态 | `SUBMITTED`；流程 `RUNNING`，当前 1/1，`ruleName=「M31 验收：请购单单级审批」` |
| 4 | MES 回读 `pushes?withErp=true` | `approvalStatus=RUNNING` + `ruleName` + `currentStep=1 / totalSteps=1` |
| 5 | ERP 驳回（原因「数量需复核，纸箱按 10 个再报」） | PR 转 `REJECTED`；`state.rejectReason` 原文一致 |
| 6 | MES 回读 | `status=REJECTED` + `approvalStatus=REJECTED` + `rejectReason` 原文一致 |
| 7 | 驳回后再点「生成请购单」 | **不复用**：新批次 `RP20261221-002` → 新单 `PR20261221-002`，`idempotent=false` |
| 8 | 历史已审单（`PR20261216-016`，APPROVED 但从未起流程） | `approvalStatus=NONE`（C3：NONE ≠ 通过） |
| 9 | 第三次点「生成请购单」 | 在途已覆盖需求 → 报「当前筛选下没有净需求」（正常，不是复用逻辑问题） |

**浏览器回归**（MES 5174，Edge headless + CDP）：`/execution/requirements`「最近的推送」表 ——
`RP20261221-002` 显示「待审批」+「审批中 1/1」，`RP20261221-001` 显示「已驳回」+ 红字「驳回原因」，
历史 3 行只有「已审批/已转单/已关闭」、无审批提示。截图 `docs/images/m31-requisition-feedback.png`。

### 9.3 验收中发现的两件事（记录，不改代码）

- **驳回后重推是真缺陷修复，不是体验优化**：修复前快照复用会把 `REJECTED` 的单当成「今天已经推过了」，页面还回「复用批次 RP-…」，运维看到成功、ERP 里却没有一张能用的请购单。
- **「存活复用」在真机上不易复现**：推完第一张单后，在途立刻覆盖净需求，页面就算不出净需求行，自然不会走到复用分支。该分支由 MES 单测 `runningApprovalStillReusable` 覆盖，真机不复现属于数据态正常表现。
