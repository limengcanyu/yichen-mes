# 需求汇总一键生成采购申请（M11-C）

> 对标 SAP：MD04（库存/需求清单）→ MRP 生成 PR（采购申请 EBAN）的「转单」动作。
> 上游 M11-A 已在 MES 算出跨工单净需求，M11-B 已在 ERP 落 `pur_requisition` + 开放平台写接口；
> 本文只补最后一段：**在 MES 页面点一下，把净需求推成 ERP 请购单**，不再手抄 curl。

## 1. 为什么要有这一步

M11-A 的报表能回答「要买什么、买多少」，M11-B 的接口能接单，但两者之间靠人肉：抄物料编码、抄数量、拼幂等键、发签名请求。这条链路有三个具体代价：

1. **抄错就是错单**：物料 ID 是 19 位雪花，手抄必错，错了还要在 ERP 侧作废重来；
2. **口径会漂**：报表是「当前时点」的净需求，手工抄的时候工单可能又下了几张，抄出来的数已经过期；
3. **没有来源链**：ERP 的请购单 `source_type=MES` 但 `external_no` 空着，事后追「这张请购单是哪次报表生成的」追不回来。

所以推送必须由系统发起、带批次号、留本地记录，而不是人转发一个 JSON。

## 2. 分层与端口

MES 是独立可运行的系统，ERP 关掉也要能跑。所以推送走端口，不放业务代码里直连 HTTP：

```
execution（领域）
  procurement/PurchaseRequisitionPort      端口：push(RequisitionPushCommand) -> RequisitionPushResult
  service/PurchaseRequisitionPushService   编排：取净需求 → 建批次记录 → 调端口 → 回写结果
openapi（基础设施）
  adapter/ErpPurchaseRequisitionAdapter    实现端口：调 ERP 开放平台 /open/v1/purchase/requisitions
  client/ErpOpenApiClient#pushRequisition   传输 + 签名 + 错误分类（复用现有 HMAC 逻辑）
```

- 未配置 ERP 凭据时注入 `NoopPurchaseRequisitionPort`，点了直接报 `40001 ERP 不可用`，不发半截请求；
- 端口只传 DTO，不传 `WorkOrder` 之类领域对象，避免 openapi 模块反向依赖 execution 的实体。

## 3. V25 数据模型 `req_purchase_push`

MES 侧必须有推送批次记录，否则：重复点击会重复建单、失败无法重试、查不到「当时推了什么」。

| 列 | 类型 | 说明 |
|---|---|---|
| `id` / `tenant_id` / `version` / 审计 / `deleted` | — | BaseEntity 标准列 |
| `doc_no` | VARCHAR(32) | MES 侧推送批次号 `RP<yyyyMMdd>-<3位>`，同时也是 ERP 幂等键 |
| `status` | VARCHAR(16) | `PENDING` / `SUCCESS` / `FAILED` |
| `external_no` | VARCHAR(64) | 传给 ERP 的外部单号，值 = `doc_no` |
| `erp_biz_no` | VARCHAR(32) | ERP 请购单号 `PR...` |
| `erp_status` | VARCHAR(16) | ERP 侧单据状态（`SUBMITTED` 等） |
| `line_count` | INT | 推送行数 |
| `total_amount` | DECIMAL(18,4) | 推送金额合计（建议采购金额） |
| `error_msg` | VARCHAR(500) | 失败原因（ERP 错误码 + 消息） |
| `payload_json` | TEXT | 推送内容快照（物料/数量/单价），事后可复现 |
| `requested_by` | BIGINT | 发起人 |

索引：`uk_req_purchase_push_doc_no (tenant_id, doc_no) WHERE deleted = FALSE`、`idx_req_purchase_push_created (tenant_id, created_time)`。

权限：`exe:requirement:push`（id 65，BUTTON，挂在 `exe:workorder` 下），只给 ADMIN。菜单仍复用 `exe:workorder`，不动 M11-A 的既有权限。

## 4. 推送规则

1. **数据来源**：直接复用 `RequirementPlanService.plan(statuses, from, to, onlyShortage=true)`，与页面看到的数字同源，避免第二套算法；
2. **只推有净需求的行**：`netQty != null && netQty > 0`；`unknown=true`（ERP 结存查不到）的行**不推**——库存未知不等于缺料，宁可不买也不能过量采购；
3. **数量取 `netQty`**，不是 `demandQty`：扣掉已发料与结存才是不用重复买的量；
4. **单价取 `purchasePrice`**（可空）：空就让 ERP 转单时回退物料主数据价，MES 不猜价；
5. **一行一物料**：净需求清单本身按物料聚合，不重复；
6. **无缺料时拒绝**：`PARAM_ERROR`「当前筛选下没有净需求，无需生成请购单」；
7. **批次号**：`RP<yyyyMMdd>-<3位流水>`，用 `likeRight` 取当日最大序号 +1（与 MES 其它单据一致）；
8. **幂等键 = 批次号**：同一批次重试（网络超时后重点）不会在 ERP 建第二张单；ERP 命中幂等缓存会回 `idempotent=true`，MES 记录保持 `SUCCESS` 不新增； 
9. **失败可重试**：记录 `FAILED` 后允许带同一 `pushNo` 重推（记录被重置为 `PENDING` 再走一遍），不做无限重试队列——这是人点的动作，失败要人看见原因。

## 5. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| `POST` | `/api/v1/execution/requirements/push` | `exe:requirement:push` | 生成请购单 |
| `GET` | `/api/v1/execution/requirements/pushes` | `exe:workorder` | 最近推送记录（默认 10 条） |

请求体：

```json
{ "statuses": ["CREATED","SCHEDULED"], "from": null, "to": null, "onlyShortage": true,
  "pushNo": null, "remark": "本周补料" }
```

响应（`RequisitionPushResult`）：`docNo`（MES 批次号）、`erpBizNo`（ERP 请购单号）、`status`、`lineCount`、`totalAmount`、`idempotent`（是否命中 ERP 幂等缓存）、`lines`（推送明细，页面展示用）。

## 6. 前端（`views/execution/Requirement.vue`）

- 工具栏加「生成请购单」按钮（`exe:requirement:push` 才显示），badge 显示缺料行数；
- 点击弹二次确认：缺料行数 + 建议金额 + 当前筛选条件（工单状态、日期区间），明确写「将推送到 ERP 生成一张请购单，重复点击会再生成一张」；
- 成功后 toast 显示 ERP 单号，并在页面底部「最近的推送」表格里新增一行（批次号 / ERP 单号 / 行数 / 金额 / 状态 / 时间 / 失败原因）；
- 失败时 toast 显示 ERP 返回的错误消息，记录落 `FAILED`，可重试。

## 7. 测试（`RequirementPushTest`，号段 `9_930_*`，6 例）

| 用例 | 断言 |
|---|---|
| 只推净需求 > 0 的行 | 充足物料不出现；行数为 1、金额 = 净需求 × 采购价 |
| 结存未知不推 | `unknown=true` 行被跳过，其余照推 |
| 无缺料拒绝 | `PARAM_ERROR`，不产生 `req_purchase_push` 记录 |
| 端口失败留痕 | 记录 `FAILED` + `error_msg` 含原因，异常向上抛 |
| 同批次重试 | 同 `pushNo` 第二次推送复用原记录、只调端口 1 次（成功后直接回 SUCCESS） |
| 推送历史 | `pushes` 按创建时间倒序，含 ERP 单号与状态 |

端口用 `@TestConfiguration @Primary` 的假实现（与 `MaterialStockPort` 的测试写法一致），不真的打 HTTP。

## 8. 不做

- 不让 MES 直接写 ERP 库、不做双写事务（跨系统只能靠幂等 + 批次记录对齐）；
- 不做自动定时推送（净需求要人判断是不是真缺，自动下单会放大错误）；
- 不做部分推送 / 按供应商拆单（ERP 侧转单时再定，见 M11-B §9）；
- 不做推送失败自动重试队列（区别于领料/完工走 Outbox：那是生产动作，这是决策动作）。

## 9. 验收标准

1. MES `mvn -q clean package` 全绿（161 → 167 个 `@Test`）；
2. 真机：ERP 18080 + MES 18081 均启动，MES 页面点「生成请购单」→ ERP 侧出现 `PR...`（`source_type=MES`、`external_no=RP...`、数量 = 净需求、金额一致）；MES 页面「最近的推送」显示 SUCCESS 与 ERP 单号；再点一次同批次（或重放）不产生第二张单；
3. 浏览器：按钮权限、二次确认文案、成功提示、推送记录表格共 10+ 断言全 PASS；
4. `AGENTS.md` / `README.md` / 本文件 / `docs/requirement-plan-design.md` 同步。

## 10. 真机验收记录（2026-12-16，M11-C）

前置：ERP 后端 18080 + 开放平台应用 `ak_0145c8…`（scopes 含 `purchase:write`）、MES 18081（V25 已迁移，`exe:requirement:push` id=65 绑 ADMIN）。

1. 净需求复核：`GET /execution/requirements` → 20 张未完工工单、`MAT-002` 需求 514 / 已发 10 / 结存 90 / 净需求 414 / 建议金额 1324.80（采购价 3.2）。
2. 页面点「生成请购单」二次确认（显示 1 行、1,324.80）→ 成功提示「已生成 ERP 请购单 PR20261216-003（批次 RP20261216-001，1 行）」。
3. ERP 侧：`pur_requisition` `PR20261216-003`，`status=SUBMITTED`、`source_type=MES`、`external_no=RP20261216-001`、`total_amount=1324.8000`、remark「MES 净需求自动推送（1 行）：…」；明细 `quantity=414 / price=3.2 / amount=1324.8`。
4. MES 侧：`req_purchase_push` 1 条 `SUCCESS`、`erp_biz_no=PR20261216-003`、`line_count=1`、`total_amount=1324.8`，`payload_json` 留存快照。
5. 幂等重推：`POST /requirements/push {"pushNo":"RP20261216-001"}` → 返回同一 `PR20261216-003`、`idempotent=true`、端口未被再调（ERP 未产生新单）。
6. 浏览器 17 条断言全绿（按钮、二次确认行数与金额、取消不落批次、成功提示带单号、推送历史新增 1 条、成功批次无「重试」、0 pageerror），脚本 `/tmp/pw/browser-m29.cjs`，截图 `/tmp/m29-requirement-push.png`。

## 11. 验收暴露的待办（M11-D 已修，2026-12-16）

- **重复点击会产生无法回收的单据**：每次点「生成请购单」都是新批次号 → ERP 新 `PR`；而 ERP 的请购单删除/关闭只允许 DRAFT/APPROVED，`SUBMITTED` 既不能删也不能关，重复点几次就会留下几张悬挂的 `PR`（本轮实测留下 004/005/006）。**已修**：MES 侧当天同明细快照直接复用批次，ERP 侧 `close` 放开到 `SUBMITTED`（见 ERP `docs/requisition-void-and-dup-guard-design.md`）。
- 暂定方向（M11-D 一并做）：① MES 在「同筛选 + 同明细快照且今日已 SUCCESS」时直接复用批次并提示已在 ERP；② ERP 允许 `SUBMITTED` 且未转单的请购单「作废/关闭」，把这类误点单据清掉。
