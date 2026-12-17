# M18 用量口径净额化与倒冲收尾

> 对标基线：SAP 生产订单组件的 **withdrawn quantity**（261 增加、262 减少，TECO 时校验未清组件）、
> Oracle EBS WIP 的 `Quantity Issued`（Return 事务反向冲减）、Odoo MRP 的 stock move 反向、
> 用友/金蝶用料清单的「已领量 / 已退量 / 净耗」三列。
> 主流系统里「已领料量」从来都是**净额**，退料会释放额度，不是一个只增不减的累计计数器。

## 1. 问题

M7-D 加了按行部分退料（`wo_material_issue_line.returned_qty`），M8-D 加了倒冲差异补领，M10-A 加了按工序倒冲。
这些功能各自都对，但它们之间有一个没对齐的地方：**退料量只有「用料差异报表」和「净需求」两处消费，其它所有按「已发料量」判断的地方都还在用 `issue_qty` 原值。**

四处实证（代码行号以当前 master 为准）：

| # | 位置 | 现状 | 后果 |
|---|------|------|------|
| 1 | `BackflushServiceImpl.issuedBackflushQty()` | `sums.merge(materialId, line.getIssueQty())` | 倒冲单退料后「已冲量」仍算满额，倒冲封顶虚高：后续报工不会再补，`supplement` 算出的 gap 也偏小 |
| 2 | `MaterialIssueServiceImpl.assertCumulative()` | `issued.merge(materialId, line.getIssueQty())` | **退了料领不回来**：领 100、退 30，再想领 30 直接被 30026「累计发料超出需求量」拦死 |
| 3 | `BackflushServiceImpl.supplement()` | 只校验流水状态，不校验工单状态 | 工单已 `COMPLETED`/`CLOSED` 后仍能追加投料，已入库成品的成本被事后改写 |
| 4 | `WorkOrderServiceImpl.complete()` | 只校验工序完成与产量 | 带倒冲缺口完工，缺口从此永久锁死，只在事后差异报表里能看到 |

第 1、2 条是同一个根因：**「已发料量」在仓储里有两个含义（累计投料事实 / 当前净投料），代码里只实现了一个，且选错了那个。**

### 推翻 M7-D 的旧口径（要说清楚）

M7-D 是**故意**让退料不重开倒冲缺口的，`BackflushServiceImpl.listByWorkOrder` 的原注释就写着「退料只减少净耗用，不影响已倒冲量口径」，
`MaterialVarianceTest.partialReturnKeepsGapClosed` 还专门锁死了这个行为。理由是怕「退了料又被冲回来」让现场困惑。

这个理由是站不住的，因为它假设了「退料 = 料没用完 = 省料」这一种解释。真实场景分两种：

| 场景 | 退料含义 | 正确账务 |
|------|----------|----------|
| 工单还要继续生产 | 这批料暂时用不上，退回库房 | 剩余产量仍需用料 → **必须补冲**，否则线边不够而系统不提示，形成隐形缺料 |
| 工单已完工/不再生产 | 清理线边余料 | 没有后续报工，自然不会补冲；净耗 < 需求就是「少耗」事实 |

旧口径在第一种场景下是错的：料退回库房了，线边只剩 70，还要做 3 件却没有任何提示，只能靠人记得手工补领。
而第二种场景在新口径下也不会被抹掉——工序全部完成后不会再有报工触发补冲，完工校验会如实显示缺口，要不要补由人决定。

至于「省料」这个管理信息，它属于 BOM 损耗率不准的问题，会体现为差异报表的负差异；在还要生产的时候，
「省料」这个判断本身就是错的（料还要用），不该拿它当依据。

第 3、4 条是同一个根因的另一面：**缺口没有负责人**。报工时缺料只留痕（M8-C 的既定取舍，报工不能被库存卡住，这是对的），但如果完工也不管，就没有任何环节会管。

## 2. 口径定义（本组件的唯一事实来源）

| 概念 | 公式 | 用途 |
|------|------|------|
| 需求 demand | `BomQty.demand(qtyPer, lossRate, planQty, baseQty)` | 与领料建议/齐套/倒冲/差异同公式，不新造 |
| 已发料 issued | `Σ issue_qty`（`ISSUED` 单据的行） | **仅**用于「发料总量」这类纯审计展示 |
| 已退料 returned | `Σ returned_qty` | 同上 |
| **净投料 net** | `issued − returned` | **所有额度判断只看它**：倒冲封顶、累计领料校验、差异分析 |
| 缺口 gap | `demand − net`（>0 才有缺口） | 补领、完工校验 |

**为什么净额化会让「退掉的料下次报工又被冲回来」，而这是对的**：

倒冲的语义是「把 BOM 标准需求投满」，不是「历史上一共扣过多少」。退了 30 说明产品里只投了 70，BOM 说要 100，
下一件报工时当然要补 30——这是补齐标准，不是重复扣料。SAP 的 262 退料同样会减少订单组件的 withdrawn quantity，
下次确认继续按产量比例冲。

若料确实用不完（BOM 损耗率虚高），那是主数据问题，会体现为「净耗 < 需求」的负差异，差异报表看得见；
不能靠「退料后不让它再冲」把主数据问题糊过去。

## 3. 边界

**做**
- 抽 `BackflushGapCalculator`（`@Component`，只依赖 `BomService` + 两个 mapper + `BomQty`），成为「净投料 / 缺口」的唯一实现；
- `BackflushServiceImpl.issuedBackflushQty` 与 `supplement` 的 gap 计算改为委托它；
- `MaterialIssueServiceImpl.assertCumulative` 的已发料改为净额；
- `supplement` 增加工单状态守卫（只允许 `RELEASED` / `IN_PROGRESS` / `ON_HOLD`）；
- `complete(id, force)`：默认校验缺口，有缺口抛 `30039` 并点名物料与数量；`force=true` 放行，写异常事件 + 工单备注留痕；
- 前端完工按钮接 `30039` → 二次确认 → 带 `force=true` 重试。

**不做（记入待办）**
- 线边仓（线边库存台账）：MES 现在没有线边库概念，退料一律回到 ERP 仓库，不引入第四种库存；
- 余料自动退回：需要线边余量真值，没有线边仓就做不了，手工按行退料够用；
- 完工时自动补冲剩余组件（SAP 的 TECO 自动 backflush）：现场完工前料已领完，自动补冲容易把「BOM 损耗率虚高」直接变成多扣料；
- 退料原因分类（SAP 262 的 reason for movement / Odoo scrap vs return）：当前退料只有「退回仓库」一种语义，等出现报废退料需求再加；
- 倒冲流水的工序级净额台账：工单级净额已能回答问题，工序级等有按工序成本核算需求时再说。

## 4. 数据

**无迁移。** 净额是 `issue_qty − returned_qty` 的实时计算，两张列都已存在（V14/V19）。
不落冗余净额列，因为它是派生值——落列就要维护同步点，AGENTS.md 里已经记过这条教训（「靠 remark 传递数据会断链」同理）。

`wo_backflush` 的 `supplemented_qty` 语义不变（「这张流水补过多少」），但要注意它**不参与** gap 计算，
gap 永远由 `demand − net` 现算，否则退料后 gap 就再也涨不回来。

## 5. 缺口计算（`BackflushGapCalculator`）

```java
/** 净投料：本工单所有 ISSUED 的 BACKFLUSH 领料行，按物料求 Σ(issue_qty − returned_qty) */
Map<Long, BigDecimal> netBackflushIssued(Long workOrderId);

/** 整单缺口：只算 ACTIVE BOM 里开了倒冲的组件，不分工序（完工校验用总账） */
List<Gap> gaps(WorkOrder order, Bom bom);   // Gap{ materialId, materialCode, demand, net, gap }

/** 缺口的可读描述：「MAT-002 缺 2、MAT-003 缺 1.5」 */
String describe(List<Gap> gaps);
```

三条实现约束：

1. **`returned_qty` 为 null 按 0**（老数据列默认 0，但历史行可能为 null）；
2. **整单只按物料汇总一次**，不按流水逐条算——多条倒冲流水各自的缺口相加会重复计算需求；
3. **不分工序**：完工时看的是整单总需求，组件挂在 seq 20 但 seq 20 报废没完工，缺口照样要算。

为什么抽独立组件而不是放进 `BackflushServiceImpl`：`BackflushServiceImpl` 已经注入了 `WorkOrderService`（取工序列表算末工序），
`WorkOrderServiceImpl` 再回头注入 `BackflushService` 会形成构造器循环依赖，Spring Boot 2.6+ 默认直接启动失败。
计算器只依赖 BOM 与领料数据，两边都能安全注入。

## 6. 接口与错误码

| 方法 | 路径 | 变化 |
|------|------|------|
| POST | `/api/v1/execution/orders/{id}/complete` | 新增可选 query `force`（默认 false） |
| POST | `/api/v1/execution/backflush/{id}/supplement` | 新增工单状态守卫，无签名变化 |
| GET | `/api/v1/execution/orders/{id}/backflush/gap` | **新增**：返回未清缺口清单 `[{materialId, materialCode, demand, net, gap}]` |

新开缺口接口而不是让前端从流水列表自己加总，理由有两条：损耗率公式在前端复刻一遍必然走偏；
不同物料的缺口数量量纲不同（件、千克、米），加总没有业务含义，只能逐物料列。

新增错误码：

```java
BACKFLUSH_GAP_ON_COMPLETE(30039, "存在未清倒冲缺口，不可完工")
```

30036 已被 `BACKFLUSH_NO_GAP` 占用，30037/30038 是采集认证，按序取 30039。

`complete` 的行为：

```
缺口为空           → 正常完工（行为完全不变）
缺口非空且未 force → 30039，消息点名物料：「存在未清倒冲缺口：MAT-002 缺 2、MAT-003 缺 1.5；请先补领或强制完工」
缺口非空且 force   → 完工，同时：
                     · 写异常事件 BACKFLUSH_GAP_ON_COMPLETE（描述含明细），异常台账可追
                     · order.remark 追加「强制完工，未清倒冲缺口：…」（有 480 字截断）
```

`supplement` 的守卫（复用既有 `30001 WORK_ORDER_STATUS_ERROR`，不新造码）：

```
RELEASED / IN_PROGRESS / ON_HOLD → 允许（暂停工单补料后恢复是常见路径）
COMPLETED / CLOSED               → 30001「工单 X 已完工/关闭，不能再补领倒冲」
CREATED / SCHEDULED / CANCELED   → 30001（按状态分别写消息：尚未下达 / 已取消）
```

## 7. 前端

**工单详情 · 完工按钮**（`views/execution/WorkOrder.vue`）

- 捕获 `code === 30039`：弹 `ElMessageBox.confirm`，正文用后端返回的 message（已带物料与缺口明细），
  确认文案「强制完工（缺口留痕）」/ 取消「先去补领」；
- 确认后 `complete(id, true)` 重试；
- 其余错误走既有拦截器提示，不改。

**工单详情 · 倒冲区**

- 表格上方加一行「未清缺口」提示区，数据来自 `GET /orders/{id}/backflush/gap`：
  有缺口时逐物料列出 `MAT-002 缺 2`，橙色标签；无缺口不占位；
- 这个提示和完工校验用的是同一个 `gaps()`，所以「看到有缺口」与「点完工被拦」永远一致；
- 流水表格本身不动（`issueQty / returnedQty / netQty` 后端已回填，M7-D 就在展示）。

> 注意：前端不要自己按 `issueQty` 汇总（踩坑 10 的老问题），也不要在前端算损耗率。

## 8. 测试计划（新增 `NetConsumptionTest`，6 例）

| 用例 | 断言 |
|------|------|
| `returnedQtyReopensBackflushCeiling` | 倒冲满额 → 对倒冲单退 2 → 工单净冲下降 2；下一件报工重新冲回 2，`Σ净` 回到需求 |
| `returnedQtyReleasesManualIssueQuota` | 领料满额 → 退 30 → 再领 30 成功（此前必报 30026） |
| `supplementRejectedOnCompletedOrder` | 工单完工后补领 → 30001，消息含「已完工」 |
| `completeBlocksOnBackflushGap` | 缺口 2 时完工 → 30039，消息含物料编码与数量 |
| `completeForceRecordsGap` | `force=true` → 完工成功；`wo_exception_event` 有 `BACKFLUSH_GAP_ON_COMPLETE`；remark 含缺口描述 |
| `completeWithoutGapUnchanged` | 无缺口完工 → 成功、无异常事件（回归既有 `WorkOrderFlowTest` 语义） |

`MaterialVarianceTest.partialReturnKeepsGapClosed` 被改写为 `partialReturnReopensGapByNetQty`：
差异口径（已领 20 / 已退 2 / 净 18 / 负差异 −2）全部不变，只把「补领必须认为没有缺口」改成「补领会补回 2」。
这是本组件唯一一处推翻既有断言的改动，理由见 §1。

回归重点：`BackflushTest`、`BackflushSupplementTest`、`BomOperationBackflushTest`、`MaterialReturnTest`（已覆盖部分退料）、
`MaterialVarianceTest`、`RequirementPlanTest` 必须全绿——
净额化会同时影响倒冲封顶与累计校验，这几个类覆盖了它们的上游。

## 9. 风险与后续

| 风险 | 处理 |
|------|------|
| 净额化后，老工单「退过料、之后又报过工」的历史数据，净冲量会比之前小 | 只影响展示与后续补领判断，不回补历史；差异报表本来就是净额口径，两边现在一致了 |
| `force` 被当成常规路径用 | 异常事件 + 备注双留痕，异常台账按类型可筛；`force` 不改变缺口数据，只在事后统计里可见 |
| 完工校验误伤「BOM 组件不在本工单工序」的存量数据 | 缺口只算 ACTIVE 且 `backflush=true` 的行，不参与倒冲的组件本来就不该有投料 |
| 循环依赖 | 计算器独立 `@Component`，不注入任何 Service |
| 存量在制工单带着历史缺口，补料可能补不动（库存不足），只能 force | 这不是本组件制造的缺口，是过去一直没人管；错误消息必须同时给出「补领」与「强制完工」两条路，前端二次确认，不留死锁 |

后续（不在本组件）：线边仓与余料自动退回、退料原因分类、完工自动补冲（SAP TECO）、工序级成本。
