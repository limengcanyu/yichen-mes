# 采购执行状态回查（M12-A）设计

> 承接 M11-B/C/D：MES 把净需求推成 ERP 请购单（PR）之后，链路就断了——MES 页面只知道自己推成功了，看不到「PR 审了没、转成 PO 没、货到了多少」。
> 本组件在两侧各加一段只读能力，把 PR → PO → 入库进度拉回「最近的推送」表格。

## 1. 为什么按需查，而不是把状态同步落库

| 方案 | 问题 |
|---|---|
| ERP 变更时往 MES 推事件（Outbox） | PR/PO/入库三张单据各自变更，事件量不小；MES 要建订阅与状态机，还得处理乱序、漏投 |
| MES 定时拉增量接口落库 | 要新增同步表 + 水位 + 对账，状态以 ERP 为准却存了两份，漂移后更难解释 |
| **按需查（采用）** | 页面只看最近 10 批，一次批量查询即可；状态永远以 ERP 为权威，没有第二份真相 |

代价是每次打开页面多一次 ERP 调用（几十毫秒），可以接受；查询失败也不阻断页面，标「状态未知」。

## 2. ERP 侧：新增批量状态查询

`GET /api/v1/open/v1/purchase/requisitions/status?docNos=PR20261216-003,PR20261216-006`

- 权限：`SCOPE_purchase:read`（MES 应用需补这个 scope）；
- 入参 `docNos` 逗号分隔，最多 20 个，超出截断并忽略；
- 返回数组，每项：

| 字段 | 说明 |
|---|---|
| `docNo` | PR 单号（回显） |
| `status` | PR 状态；查不到时给 `MISSING`（被删除或不属于本租户） |
| `orderNo` / `orderStatus` | 转出的 PO 单号与状态；未转单为 null |
| `requestedQty` | PR 全部行数量合计 |
| `receivedQty` | 对应 PO 中**同物料**行的 `received_qty` 合计；未转单为 0 |
| `closed` | 是否已关闭（等价 `status == CLOSED`，给前端省一次判断） |

口径说明：`receivedQty` 按物料对齐行，不用 PO 总量 —— 一张 PR 可能转出多张 PO（未来部分转单），按物料聚合才不会错配。

## 3. MES 侧：把进度贴到推送记录上

- execution 定义 `RequisitionProgressPort`（按 docNo 批量查），openapi 用 `ErpOpenApiClient.fetchRequisitionProgress` 实现，未配置凭据注入 Noop（返回空，页面显示「状态未知」）。
- `GET /execution/requirements/pushes?limit=10&withErp=true`：先取最近批次，再把有 `erp_biz_no` 的批次号一次批量查进度，填进返回对象的 `progress` 字段；**端口异常只写 `progressError`，不影响列表返回**。
- 不落库：`req_purchase_push` 只存推送当时的快照，执行进度每次现查。

## 4. 前端（MES 需求汇总页）

「最近的推送」表格加三列：

- **ERP 状态**：待审批 / 已审批 / 已转单 / 已关闭（`MISSING` 显示「ERP 查无此单」）；
- **采购订单**：PO 单号，未转单显示 `—`；
- **入库进度**：`已入库 / 请购数量`，转单后才有意义，带百分比文本；未转单显示 `—`。

加载时随列表一起查（`withErp=true`）；`progressError` 存在时该行显示「状态未知」并保留 tooltip 原因。

## 5. 测试

| 仓库 | 用例 | 断言 |
|---|---|---|
| ERP | 批量状态：未转单 / 已转单 / 查无此单 | PR 状态正确；转单后带 PO 号与 DRAFT；`MISSING` 落缺失项 |
| ERP | 入库进度按物料对齐 | 手工回填 PO 行 `received_qty` 后 `receivedQty` 只算同物料；`requestedQty` 为 PR 行合计 |
| MES | 进度合并 | 假端口返回进度 → 列表项带 `progress`，字段透传 |
| MES | 端口失败降级 | 端口抛异常 → 列表照常返回、`progressError` 非空、`progress` 为空 |

计数：ERP 51 → 53；MES 169 → 171。

## 6. 验收

1. 真机：MES 页面「最近的推送」显示 `PR20261216-006 / 待审批 / — / —`；把该单审核并转单后刷新，显示 `已转单 / PO… / 0/414`；再手工回填入库数量后显示 `x/414`；
2. 浏览器：列渲染、状态标签、进度文本、0 pageerror；
3. 文档：本文件、两仓 `AGENTS.md` / `README.md`、`docs/erp-integration.md`（新增接口登记）。

## 7. 不做

- 不做定时同步、不做事件订阅（按需查已够，见 §1）；
- 不做 PO 明细/入库批次钻取（ERP 有采购入库页，MES 不重复造）；
- 不做跨租户批量查询与历史归档；
- 不做「已作废 PR 自动作废 MES 批次」——作废是人的决定，页面只如实显示 `已关闭`。

## 8. M12-G 追加：下单进度（已下单 / 未下单）

M12-F 让 ERP 支持请购单**部分转单**，「已审批但还有余量没下采购」成了常态，MES 原来只能看到「入库进度」——
入库只反映已转出的部分，剩下的 20 件到底有没有下采购，页面看不出来。

- ERP 回查字段新增 `convertedQty` / `remainingQty`（`requestedQty - convertedQty`），口径在 ERP 侧算，MES 只展示；
- MES「最近的推送」表加一列「下单进度」：`已下单 / 请购`；`remainingQty > 0` 时附橙色「还剩 N」标签（tooltip 说明可继续在 ERP 转单），`= 0` 显示绿色「已下完」；
- `RequisitionProgress` record 与 `ErpRequisitionProgress` DTO 同步加两个字段（两仓同名 DTO 必须一一对应，否则 Jackson 静默丢字段）；
- 未转单（`orderNo` 为空）仍显示 `—`：没有采购单时「已下单 0 / 请购 N」只是噪音，页面用状态列区分「已审批未转单」。

验收：MES 推一张请购 → ERP 部分转单 → MES 需求页该批次显示 `已下单 30 / 请购 84`、橙色「还剩 54」；ERP 转完后显示「已下完」。MES 173 个 `@Test` 全绿（`RequirementPushTest` 补 `convertedQty/remainingQty` 透传断言）。
