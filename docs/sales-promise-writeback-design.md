# M28 销售承诺日回写（ATP/CTP 结果落到销售订单行）

> 状态：**待确认**（自审见 §10，确认后才动代码）
> 前置：M27 交期承诺（`docs/atp-ctp-design.md`）
> 仓库：ERP 加列 + 开放平台写接口；MES 加「销售待交 → 算交期 → 回写」的工作流

## 1. 为什么要有这一段

M27 算出了「这 243 件最早 12-30 能交」，但结论只活在页面上：销售要手工记下来、手工回客户，**系统里没有任何痕迹**。
客户第二天问「你前天说 12-30，现在还是吗」，没人能答；月底统计「承诺达成率」也没有数据基础。

本段把 ATP/CTP 的结果落成销售订单行上的一个字段：**承诺日**（promised date）。它回答的是
「我方答应哪天交」，与客户要求日（`delivery_date`）是两个概念，**必须并存**。

## 2. 范围界定（最重要的取舍）

**做**
1. ERP：`sales_order_item.promised_date`（V39，行级真值）。
2. ERP：开放平台写接口 `POST /api/v1/open/v1/sales/promises`（批量、幂等、全成功或全失败）。
3. ERP：`open-items` 增 `promisedDate`（读回来才能显示「已有承诺」）。
4. ERP：销售订单页——列表显示该单的承诺日、详情抽屉逐行显示并标「晚于客户要求」。
5. MES：交期承诺页新增「销售待交」页签：列出待交行 + 已有承诺 → 点「算交期」复用 M27 的接口 → 点「写回 ERP」。

**不做（§9 有完整清单）**
- 承诺历史（多值）、承诺达成率报表、逾期按承诺日预警、人工在 ERP 页面直接改承诺日、多级 CTP。

## 3. 口径

### 3.1 承诺日 vs 客户要求日

| 字段 | 含义 | 谁写 | 用途 |
|------|------|------|------|
| `delivery_date` | 客户要求哪天要（合同/订单） | 销售录单时 | MRP 需求日、逾期判断、ATP 的 `requestDate` |
| `promised_date` | 我方答应哪天交 | MES 算完回写（本段），首批不做人工改 | 对客户的答复依据、未来的达成率统计 |

**两条硬口径**：
1. **`promised_date` 不参与 MRP**。MRP 的需求日必须是客户要求日，否则「承诺一次就把需求往后推一次」，
   越算越松。MES 侧 `SalesDemandLine.deliveryDate` 继续取 `delivery_date`，`promisedDate` 只用于展示与比对。
2. **`promised_date` 可以晚于 `delivery_date`，也可以早于**。晚于 = 说实话交不了（销售据此去谈），
   早于 = 能提前交（好事）。两者都不改 `delivery_date`。

### 3.2 什么时候允许写

一行能被承诺，必须同时满足：
- 明细存在、属于当前租户、未逻辑删除；
- 所属订单 `status = APPROVED`（草稿/驳回/关闭/已完成都不写——草稿还没成立，关闭的不再承诺）；
- `COALESCE(delivered_qty,0) < quantity`（已交完的行承诺没有意义）；
- `promisedDate` 不早于今天（承诺一个过去的日期等于伪造记录；历史承诺保留，不会被本规则清掉）。

**任一行不合法 → 整批 40001，报错点名第几行哪个 `itemId`**。批量写不做部分成功：一半成功会让调用方
无法判断「哪些还需要重试」，而这批数据本身只是一次页面操作。

### 3.3 幂等与并发

- 幂等键放 body（`idempotencyKey`），走既有 `OpenApiIdempotencySupport`，指纹 = 请求体 `SHA256`
  （与四个既有写接口同一套，签名过滤器已把 `bodyHash` 透传）。
- 业务幂等 key 用 `PROMISE:{idempotencyKey}`：同一键同内容重试返回首次结果，不同内容同键 → 40001。
- 并发：两次并发写同一行，后写的覆盖先写的（`promised_date` 是单值字段，不是累加量，无需条件更新）。
  这是有意的——承诺日本来就是「最新一次答复为准」。

### 3.4 写不回去的情况

ATP/CTP 给出 `feasible=false`（窗口内算不出）时**没有日期可写**，页面不给「写回」按钮。
**不用 `null` 表达「交不了」**：清空承诺日是另一个业务动作（撤回承诺），本段不做，
`promised_date IS NULL` 的含义固定为「还没承诺过」。

## 4. 接口契约

### 4.1 写：`POST /api/v1/open/v1/sales/promises`

权限：`SCOPE_sales:write`（**新 scope**，要加进 `OpenAppService.ALLOWED_SCOPES`）。

```json
{
  "idempotencyKey": "MES-ATP-20261220-001",
  "items": [
    { "itemId": "2134272442145714178", "promisedDate": "2026-12-30" }
  ]
}
```

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "accepted": 1,
    "items": [
      { "itemId": "2134272442145714178", "orderNo": "SO20261220-003",
        "promisedDate": "2026-12-30", "deliveryDate": "2026-12-25",
        "lateVsRequest": true }
    ]
  }
}
```

- 最多 **50 行**，超过 10001；
- `promisedDate` 必填、格式 `yyyy-MM-dd`；
- `lateVsRequest` 由 ERP 回算（`promisedDate > deliveryDate`，`deliveryDate` 为空时按订单日期），
  方便调用方直接展示，不用两边各比一次。

### 4.2 读：`GET /api/v1/open/v1/sales/open-items` 增字段

`OpenSalesItemView` 加 `promisedDate`（`LocalDate`，可空）。手写映射，必须显式 `v.setPromisedDate(...)`
——**这个类不是实体直出**，加字段不会自动透出（M24-D 的物料接口是实体直出，两类接口行为不同）。

## 5. ERP 落点

| 文件 | 改动 |
|------|------|
| `db/migration/V39__sales_order_item_promised_date.sql` | `ALTER TABLE sales_order_item ADD COLUMN promised_date DATE`；`CREATE INDEX idx_so_item_promised ON sales_order_item(promised_date)` |
| `sales/entity/SalesOrderItem.java` | 加 `LocalDate promisedDate` |
| `openapi/dto/SalesPromiseWriteRequest.java` | `idempotencyKey` + `List<Item>`（`itemId`、`promisedDate`） |
| `openapi/dto/SalesPromiseWriteResponse.java` | `accepted` + `List<Item>`（含 `orderNo/deliveryDate/lateVsRequest`） |
| `openapi/service/SalesPromiseWriteService.java` | 校验 → 逐行查明细与订单 → 批量 `updateById` 只更 `promised_date` → 回填视图 |
| `openapi/service/OpenAppService.java` | `ALLOWED_SCOPES` 加 `sales:write` |
| `openapi/controller/OpenApiWriteController.java` | `@PostMapping("/sales/promises")` + `@PreAuthorize("hasAuthority('SCOPE_sales:write')")` |
| `openapi/dto/OpenSalesItemView.java` + `OpenApiQueryService.openSalesItems` | 加 `promisedDate` 并显式赋值 |
| `sales/service/SalesOrderService` + `dto` | 明细查询带出 `promisedDate`（实体字段自动带），列表加展示字段 `latestPromiseDate` |
| `yichen-erp-ui/src/views/sales/OrderList.vue`（或对应页） | 列表加「承诺日」列；详情抽屉明细加「承诺日」+「晚于要求」标记 |

**只更 `promised_date` 一列**：整行 `updateById` 会把页面上的其它字段一起回写，并发下可能覆盖别人刚改的数量。
用 `lambdaUpdate().set(SalesOrderItem::getPromisedDate, d).eq(id)` 精确更新。

## 6. MES 落点

| 文件 | 改动 |
|------|------|
| `openapi/ErpOpenApiClient.java` 或同类 | 加 `salesPromises(SalesPromiseWriteRequest)`，复用既有 HMAC 签名 + 幂等键 |
| `execution/stock/SalesDemandLine` | 加 `promisedDate`（ERP 传什么就带什么，不参与计算） |
| `execution/controller/AtpController` | 新增 `GET /api/v1/execution/atp/open-items`（透传 ERP 待交行，含承诺日） |
| `execution/controller/AtpController` | 新增 `POST /api/v1/execution/atp/promises`（把选中行写回 ERP，body 带 `itemId + promisedDate`，幂等键由 MES 生成） |
| `views/execution/AtpCheck.vue` | 加「销售待交」页签：表格（订单号/物料/待交量/要求日/已有承诺/操作）+「算交期」&「写回」 |
| `api/execution.ts` | `atpApi.openItems`、`atpApi.promises` |

MES 侧**不落库承诺记录**：ERP 是唯一真值源，写完即刷 `open-items` 回显。这样不会出现「两边承诺不一致」。

## 7. 测试

**ERP（真实 PG18 + Testcontainers）**
1. `SalesPromiseWriteTest` 8 例：正常写 1 行 / 批量 3 行 / 行不存在 10004 / 订单非 APPROVED 30002 /
   已交完 30002 / 承诺日早于今天 10001 / 超过 50 行 10001 / 幂等重放返回首次结果。
2. `OpenSalesItemsTest` 补 2 例：`promisedDate` 为空时有字段但为 null；写入后能读回。
3. `lateVsRequest` 计算：晚于客户要求 / 早于 / 要求日为空退回订单日期。

**MES（真实 PG16 + Testcontainers）**
4. `SalesPromiseFlowTest` 5 例：待交行透传承诺日 / 写回成功 / ERP 不可用时明确报错（不静默成功）/
   幂等键重复 / 部分行非法整批失败。

## 8. 真机验收

1. 真机 `SO20261220-003`（MAT-002 120 件 @12-23）在 MES「销售待交」页签出现，`promisedDate` 为空；
2. 点「算交期」→ 承诺 12-24（或实际结果）；点「写回」→ ERP 返回 `accepted=1`；
3. ERP 销售订单详情该行显示承诺日 12-24、`lateVsRequest` 与要求日比对正确；
4. MES 重新拉 `open-items` 能看到 `2026-12-24`（读回闭环）；
5. 同一幂等键重放不产生第二次写（`sys_oper_log` 只有一条）；
6. 已交完的行调用写接口 → 30002。

## 9. 明确不做

- 承诺历史/多次承诺记录（单值覆盖，审计靠 `sys_oper_log`）；
- 承诺达成率、按承诺日的逾期预警（`delivery-alerts` 继续只按客户要求日）；
- 人工在 ERP 页面编辑承诺日（只读展示 + MES 写回；后续若销售要手工覆盖再开一个入口）；
- 撤回承诺（清空 `promised_date`）；
- 多级 CTP、按仓库/批次可用量（沿用 M27 的边界）；
- 承诺后自动建工单/采购申请（M27 §9 已否决）。

## 10. 自审

**Q1 为什么承诺日放 ERP 而不是 MES？**
销售订单的真值在 ERP，客户看到的也是 ERP 的单。放 MES 会立刻出现「两个系统各有一个承诺日、谁对？」。
MES 只是算，算完写回。

**Q2 为什么不让 `promised_date` 参与 MRP？**
MRP 的需求日必须稳定。若用承诺日，第一次算 12-30、回写后需求日变 12-30，第二次算就基于 12-30 起算，
缺口被人为抹平，第三次更松——需求会被自己的承诺吃掉。这条要写进两个 AGENTS.md。

**Q3 为什么不支持部分成功？**
这批量是「一次页面操作」产生的，不是跨系统对账批次。部分成功会让调用方需要自己维护「哪几行没写成功」，
而重试又会撞幂等；整批回滚的成本只是重算一次（算交期是只读的）。

**Q4 幂等键为什么由 MES 生成而不是 ERP 生成？**
写是 MES 发起的，重试也在 MES。ERP 侧只做校验与执行。MES 用「用户点击时刻 + 物料/行 id」拼键，
同一次点击的自动重试复用同键。

**Q5 `lateVsRequest` 为什么由 ERP 算？**
两个理由：① 展示口径只该有一处（MES 若自己比，一处改了口径两边就不一致）；② `delivery_date` 为空时
要退回订单日期，这个兜底规则已经在 ERP 的 `openSalesItems` 里，MES 不该复制第二份。

**Q6 承诺日早于今天是拒绝还是接受？**
拒绝（10001）。接受的话页面会出现「承诺昨天交货」这种明显矛盾的记录；要补历史只能用别的手段（本段不做）。

**Q7 写接口需要新增 scope 吗？**
需要 `sales:write`。ERP 的 `ALLOWED_SCOPES` 是白名单，不加会 10001「不支持的访问范围」；
已存在的应用不会自动获得，**真机验收前必须手工给 `sys_open_app.scopes` 追加并重启**——
这正是「scope 少授一个表现是一整片未知」那条坑的写接口版本（这次是 403 而不是空数据）。

**Q8 MES 页签是复用交期承诺页还是新开一页？**
复用，加页签。两件事绑在一起用：「这行要交」「算出来哪天」「写回去」——分成两页会让用户在两页之间搬数据。

**Q9 为什么不做「撤回承诺」？**
撤回的语义是「我之前承诺的作废」，需要一个「谁在什么时候撤回、为什么」的记录才说得清。
单值字段清空后无法回答。留到做承诺历史时一起做。

**Q10 与 M27 的 `excludeSalesItemId` 什么关系？**
销售待交页签里「算交期」必须带上该行的 `itemId` 作为 `excludeSalesItemId`，否则这行自己会把自己
算成已占用（M27 已支持这个参数）。这一点在 MES 侧必须接线，否则承诺日会系统性偏晚。

## 11. 交付节奏

1. 本设计文档 + 自审 → 用户确认（本文档）；
2. ERP：V39 + 实体 + 写服务 + 接口 + scope + `open-items` 字段（含测试 8+2 例）；
3. ERP：销售订单页列与详情（浏览器回归）；
4. MES：客户端 + 两个接口 + 页签（含测试 5 例）；
5. 真机造数 6 条 + 浏览器回归 + 两仓文档同步 + 推送。

## 12. 验收记录

### 12.1 交付内容

| 侧 | 文件 | 说明 |
|----|------|------|
| ERP | `V39__sales_order_item_promised_date.sql` | `promised_date DATE` + 注释 + `idx_so_item_promised` |
| ERP | `SalesPromiseWriteService` | 批量写回（≤50、全成功或全失败、乐观锁兜并发、幂等） |
| ERP | `OpenApiWriteController` | `POST /api/v1/open/v1/sales/promises`（`SCOPE_sales:write`） |
| ERP | `OpenAppService` / `api/openapi.ts` | `ALLOWED_SCOPES` 补 `sales:write`（顺带补漏登记的 `purchase:write`） |
| ERP | `OpenSalesItemView` / `OpenApiQueryService` | `open-items` 增 `promisedDate`（手写映射，必须显式 set） |
| ERP | `SalesOrder` / `SalesOrderService.save` | `latestPromiseDate` / `promiseLateCount` 展示字段，一次 `in` 回填 |
| ERP | `SalesOrder.vue` / `sales.ts` | 列表「承诺日」列（晚 N）、详情明细列、CSV 列 |
| MES | `SalesPromiseService(Impl)` | `openItems()` + `promise()`（幂等键、校验、异常不吞） |
| MES | `AtpController` | `GET /atp/open-items`、`POST /atp/promises`（`exe:workorder`） |
| MES | `ErpSalesPromiseAdapter` / `ErpOpenApiClient.promiseSales` | 写回端口与 HTTP 客户端 |
| MES | `AtpCheck.vue` / `api/execution.ts` | 双页签「手工试算 / 销售待交」、算交期、写回、统计卡 |

### 12.2 测试

| 侧 | 用例 | 结果 |
|----|------|------|
| ERP | `SalesPromiseWriteTest` 13 例 | 全绿 |
| ERP 回归 | `OpenApiSalesItemsTest` / `SalesOrderDeliveryDateTest` / `SalesTraceabilityTest` 8 例 | 全绿 |
| MES | `SalesPromiseFlowTest` 8 例 | 全绿 |

### 12.3 真机验收（2026-12-20）

- ERP 打包重启 18080（新 pid，`/doc.html` 200），真机应用追加 `sales:write` 后立即生效（`sys_open_app` 每次请求读库）。
- 写回：`SO20261220-003` 明细 `2134486554779934721` 承诺 `2026-12-27` → `accepted=1`、`lateVsRequest=true`，`delivery_date` 仍是 `2026-12-23`（要求日未被改写）。
- 幂等：同键同内容重放返回同一结果，库中仍是一行。
- 拒绝：过去日期 → `10001`；不存在明细 → `10004`。
- 读回：`open-items` 返回 `promised=2026-12-27`；管理端 `/sales/orders?status=APPROVED` 返回 `latestPromiseDate=2026-12-27`、`promiseLateCount=1`。
- MES 侧 `open-items` 12 行、`mapped` 全 true、按需求日升序；`promises` 写入/幂等/过去日期/重复明细/超 50 行全部符合预期；写后 ERP 库 `promised_date` 落库、要求日不变。

### 12.4 浏览器回归

- MES `AtpCheck.vue` 销售待交页签：23/23（页签、统计卡、表头、逐行算、批量算、写回提示、刷新回读、无错误提示条、无 console/page 错误）。
- ERP `SalesOrder.vue`：10/10（列表承诺日列、晚标记、详情明细承诺日、CSV 表头含承诺日、无错误提示条）。
- 截图：`docs/images/m28-sales-promise.png`。

### 12.5 实现期修正（设计文档之外的发现）

**Q11 `SalesOpenItemView.materialId` 到底该填哪个 id？**
首版填的是 `md_material.id`（MES 本地雪花 id），页面照此喂回 `/atp/check`，真机表现是**明明有 264 件现货，12 行全部「窗口内给不出」**。原因：MES 全域的 `materialId` 就是 ERP 物料 id（`md_material.erp_material_id`，`AtpCheckServiceImpl.loadMaterials` 按 `erp_material_id` 查、库存/在途/BOM/工单全按这个口径），换成本地 id 后 ERP 侧 `stock-summary` 查不到任何台账行 → 可用量 0。
修正：`materialId` 直接透 ERP 物料 id，`mapped` 只表示「md_material 有没有这条记录」；`SalesPromiseFlowTest` 加断言锁住「不许换成本地 id」。**任何新增 DTO 只要带 `materialId`，先问一句「这个 id 是和 ATP/MRP 同一域吗」，不要顺手取 `Material.getId()`**。
