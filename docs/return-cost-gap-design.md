# M109 退料成本缺口与偏差纠正（设计）

> 状态：已实现（2026-12-27，后端 + 前端 + 测试 9 例 + 真机验收 + e2e 10 项，见 §12）
> 关联：M21-B（成本回写与 `/issues/backfill-cost`）、M107（领料成本缺口台账，§12 明确把退料留给单独一期）、M108（缺口一键重推死信）
> 对标：SAP 的退货/退料成本回冲（MBST 冲销时按原移动平均价回冲）、用友/金蝶「红字出库成本未取到」异常台账

## 1. 问题

M107 的缺口台账只覆盖**领料侧**（`issue_qty > 0 且 issued_cost_amount = 0`），退料侧完全没有入口。M107 设计 §12 把退料留给「退料回写失败」单独一期，并写明了原因：`returned_cost_amount` 是**累加**语义，回填服务「已有金额就跳过」，无法判断分次退的差异。

真机库（`yichen_mes`，2026-12-27）把这句话坐实成了三个具体缺陷：

| 缺陷 | 真机证据 | 后果 |
|---|---|---|
| **A. 退料回填从未被触发** | 有退量的领料行 7 行，`issued_cost_amount > 0` 的 6 行 `returned_cost_amount` 全为 0；而 `MATERIAL_RETURNED` 事件 19 条**全部 SENT**（ERP 侧 `MES_IN` 流水与金额都在） | 台账不列退料行 → 一键补齐只取领料单号（MB/MR），RT 单从没进过回填 → 退成本永远 0 |
| **B. 分次退被「已回写就跳过」吞掉** | `RT202612170003` + `RT202612170004` 退同一领料行（`issue_line_id=2133548683166277633`）各 1 件，累计 `returned_qty=2`，原领料 2 件 6.4 元 → 应回写 6.4，实际只写 **3.2** | 第 1 张写了、第 2 张被跳过；退料成本少一半，且**不会自愈**（再点补齐也跳过） |
| **C. ERP 成本聚合把「0 数量的调整流水」算进退货成本** | `RT202612160001` 在 ERP 有 1 条 `MES_IN`（3 件 ×10=30）+ 5 条 `COST_ADJ`（`quantity=0`，金额 51.282 / −7.3647 / −6.6312 / +7.3647 / +6.6312）。`OpenApiQueryService.transactionCosts` 按 `qty.signum() < 0` 判方向，`qty=0` 被判成 `IN`，于是退料聚合出 81.282 → 单价 27.0940 → 3 件写 **81.2820**，而正确值是 **30** | 一旦真去跑退料回填，写进去的金额是虚增的；这是**把错误的数写进账**，比缺数更危险 |

三条合起来的现状：退料成本要么是 0（缺），要么写一半（偏），要么一旦动手补就写错（虚增）。**退料侧今天既没有台账也没有可信的回写口径。**

缺口金额（真机，按「原领料单价 × 累计退量」算）：应回写 `136.4`，实际 `3.2`，差 **`133.2`**。

## 2. 目标与非目标

**做**
- 缺口台账扩成「领料缺口 + 退料偏差」双口径，一行带 `gapType`，前端能一眼分开；
- 退料回写改成**按原领料行重算覆盖**（幂等），修掉 B（分次退吞单），并让 A 有个能点的入口；
- 修掉 C：ERP 成本聚合只认 `quantity > 0` 的业务流水，调整流水（`COST_ADJ` 等）不参与退货/领料成本。

**不做**
- 不新建业务表、不加迁移（缺口与偏差都是派生事实，落表必与源数据不同步，M107 §2 的判断照旧）；
- 不改 ERP 的 `GET /open/v1/inventory/costs`（`quantity=0` 的行照旧返回，它对「成本重估查证」有用；过滤口径放在消费方，见 §5）；
- 不做定时自动重算（同 M107 §12：没有告警与值班口径的自动改数是运维能力）；
- 不处理「退料单本身推失败」——`MATERIAL_RETURNED` 的重推沿用 M108 的机制，本期不扩到该主题（M108 §10 已写明边界）。

## 3. 口径：什么叫「退料偏差」

```sql
h.status = 'ISSUED' AND h.deleted = FALSE AND l.deleted = FALSE
AND COALESCE(l.returned_qty, 0) > 0                       -- 有退量
AND COALESCE(l.issued_cost_amount, 0) > 0                 -- 领料成本已有（否则属于领料缺口）
AND COALESCE(l.returned_cost_amount, 0)
    <> ROUND(l.issued_cost_amount / l.issue_qty * l.returned_qty, 4)   -- 与「应回写」不一致
```

四条的理由：

- **`returned_qty > 0`**：没退过料的领料行不参与；
- **`issued_cost_amount > 0`**：领料本身没成本时，退料成本无从算起——这一行已经被「领料缺口」口径列出，**不能重复显示成两行**（否则操作者会对着同一行点两次）；
- **判据是「不一致」而不是「= 0」**：B 类缺陷（写了 3.2、应 6.4）用 `= 0` 抓不到，而这正是真机里已经发生的那种；
- **`ROUND(..., 4)`**：金额列 `DECIMAL(18,4)`，比较必须按列精度收敛，否则 `6.4000` 与 `6.40000001` 会被判成偏差（AGENTS 坑 42 的同款：判等按显示/落库精度取容差）。

台账口径变成两条口径的并集，且**同一行最多命中其中一条**（`issued_cost_amount > 0` 与 `= 0` 互斥），所以天然不需要去重：

```sql
AND (
      ( COALESCE(l.issue_qty, 0) > 0 AND COALESCE(l.issued_cost_amount, 0) = 0 )      -- ISSUE 缺口
   OR ( COALESCE(l.returned_qty, 0) > 0 AND COALESCE(l.issued_cost_amount, 0) > 0
        AND COALESCE(l.returned_cost_amount, 0)
            <> ROUND(l.issued_cost_amount / l.issue_qty * l.returned_qty, 4) )        -- RETURN 偏差
    )
```

## 4. 回写策略：覆盖重算，单价只认「原领料单价」

**应回写金额**（下称 `expected`）：

```
expected = ROUND(issued_cost_amount / issue_qty * returned_qty, 4)
```

即「原领料单价 × 累计退量」，**只依赖 MES 本地已有数据，不再问 ERP**。

理由三条：

1. **覆盖而不是累加**。`expected` 只由「累计退量 × 单价」决定，与「点过几次补齐」无关，天然幂等——B 类缺陷（累加语义 + 已写就跳过，导致第二次退料被吞）被彻底消掉，也不需要给退料行加「已同步」标记列；
2. **台账判据与补齐算法必须同源**。台账在 SQL 里判「是否偏差」，若补齐用另一套（ERP 流水单价）算 `expected`，就会出现「页面按 A 判偏差、补齐按 B 改值」——已写对的行被永久标成偏差，点补齐又不改。判据能进 SQL 的，只能是从本行两列推导出来的那个式子；
3. **不采纳 ERP `IN` 流水单价**（原方案的优先级 1）：除了会碰到 C 类污染（§5），真机还有两层不确定——批次对不上（MES 行带真实批次，ERP `MES_IN` 37/45 条落 `DEFAULT`，M107 §11 已记录）、同单同物料多批次要加权；而 ERP 回写的 `issued_cost_amount` 本身就是权威口径，链路没断。

已知取舍：若同一领料行的多次退料跨了**成本重估**（单价变了），覆盖会按当前单价统一抹平，不保留逐次差异。中小离散制造的分次退基本同月同批；要保留逐次差异就得给退料行加 `cost_synced` 标记并写迁移，留作将来真要时的另一期。

保留 `addReturnedCost`（累加）不动，新增 `setReturnedCost`（覆盖）——回写路径改调用后者；累加方法 grep 后若无其他调用方，一并删掉（避免留死代码）。

## 5. C 类污染的处置：退料不走 ERP 金额，同时给聚合加一道闸

`direction` 是 ERP 用 `qty.signum() < 0` 从**带符号数量**推出来的（`OpenApiQueryService.transactionCosts`），而 `COST_ADJ` 这类调整流水 `quantity = 0`、只有 `cost_amount`：符号不为负 → 被判成 `IN` → 一旦按「IN 金额」算退货成本，重估调整就被算进退货成本。真机对照（`RT202612160001`）：

| 口径 | 聚合金额 | 单价（÷3） | 3 件写多少 |
|---|---|---|---|
| 现状代码（含 `COST_ADJ`） | 81.2820 | 27.0940 | **81.2820** ❌ |
| 只认 `quantity > 0` | 30.0000 | 10.0000 | 30.0000 ✅ |
| 本地领料单价（本期采用） | — | 10.0000 | 30.0000 ✅ |

处置分两层：

1. **主**：退料不再取 ERP 金额（§4），C 在退料路径上失去作用面；
2. **加固**：`MaterialCostBackfillService` 的两个聚合分支仍加一道闸——**聚合前先过 `quantity > 0`**：

```java
BigDecimal qty = row.getQuantity() == null ? BigDecimal.ZERO : row.getQuantity();
if (qty.signum() <= 0) { continue; }   // 调整流水（COST_ADJ 等）：只改金额、不改数量，不是这次业务的成本
```

当前领料分支（只认 `OUT`）恰好不受影响（`COST_ADJ` 被判 `IN`），但这是**巧合**而不是设计：哪天 ERP 加了带负数量的调整类型，或者有人把某处改回按 ERP 金额算退货，这道闸就是唯一挡板。成本一行 `if`，值得。

注：`quantity > 0` 而不是 `<> 0`。出库流水在 `inv_transaction` 存的是**负数**数量（`MES_OUT` 为 −N），但 `OpenApiQueryService` 已用 `absQty` 返回绝对值，到 MES 侧一律非负；写 `> 0` 更能表达「这是一次真实的收发」。

## 6. 流程：一次点击，两侧都收敛

`POST /api/v1/execution/issues/cost-gaps/backfill` 的流程扩成三步（接口与权限不变）：

1. **补领料**：按单号问 ERP 取成本，`backfillIssue`（现有逻辑 + §5 的 qty 闸）；
2. **纠退料**：对这批单号下**所有有退量的领料行**执行覆盖重算（`resyncReturnCosts(docNos)`）——纯本地取数、纯本地写，不调 ERP；
3. **回查**：`gapLinesAfter` 现在是「领料缺口 + 退料偏差」的总行数。

`resyncReturnCosts(docNos)`：

```
领料单号 → wo_material_issue_line(returned_qty > 0 AND issued_cost_amount > 0)
        → expected = ROUND(issued_cost_amount / issue_qty * returned_qty, 4)
        → 与当前 returned_cost_amount 不等 → setReturnedCost 覆盖写；相等 → 计入 skipped
```

- **不再要求传 RT 单号**：退料偏差行挂在**原领料单**上（`wo_material_return_line.issue_line_id → wo_material_issue_line.issue_id`），所以台账里的 `docNos` 已经覆盖所有要重算的领料单，`selectGapDocNos` 一行都不用改；
- **RT 单号仍被接受**：调用方手工传 RT 单号（旧前端、脚本）时先解析成其原领料单号（`wo_material_return_line` → `issue_line_id` → `issue_id` → `doc_no`）再走同一流程，不报错、不落 `missing`；
- **`issued_cost_amount = 0` 的行跳过**：它属于领料缺口，等第 1 步补完成本后自身的退料偏差要在同一轮被处理——所以第 1 步跑完后，`resyncReturnCosts` 必须在**补完成本的同一事务之外**重新读行（`backfillIssue` 已写完库，重新 select 即可看到新金额）。

## 7. 接口与字段

端点不变，只有 DTO 扩字段：

`CostGapRow` 新增：

| 字段 | 含义 |
|---|---|
| `gapType` | `ISSUE`（领料缺口）/ `RETURN`（退料偏差） |
| `returnedCostAmount` | 已回写的退料成本 |
| `expectedReturnedCost` | 应回写的退料成本（`ISSUE` 行为 null） |

`CostGapPage.Summary` 新增：`issueGapLines` / `returnGapLines`（按 `gapType` 分别计数），`gapLines` 保持为两者之和（前端「共 N 行」不用改口径）。`gapQty` 的口径按类型取：`ISSUE` 行计 `issue_qty`、`RETURN` 行计 `returned_qty`（两条 SQL 都要同步，避免「汇总与列表不同口径」，M40 坑 41）。

`CostGapBackfillResult` 新增：`issuePricedLines` / `returnCorrectedLines`。原 `pricedLines` 语义改为两者之和（保持向后兼容，前端旧文案不会变成 0）——**这条要在字段注释里写明**，否则下一个人会以为 `pricedLines` 只是领料（AGENTS 坑 54：一个字段不能同时表达两件事，所以另立新字段而不是复用）。

`returnedQty` 已存在，前端直接用。

## 8. 前端

`views/execution/CostGap.vue`：

- 表格加「类型」列（`ISSUE` → 红标签「领料缺口」、`RETURN` → 橙标签「退料偏差」），放在第一列；
- `RETURN` 行的「金额」列改为单列「退料成本（已回写 → 应回写）」，格式 `3.2 → 6.4`：已回写标红、应回写标绿，`ISSUE` 行显示 `-`；
- 顶部卡从「缺口行数/单据数/数量」改为四张：**领料缺口 N 行 / 退料偏差 M 行 / 在册单据 K 张 / 数量合计**（`summary.issueGapLines / returnGapLines / gapDocs / gapQty`）。原设计写三张，实现时保留了「在册单据」——退料偏差行和领料缺口行常常同属一张单，运维要按单去核库存，单据数不能丢；
- 一键补齐结果条：「补齐领料 A 行，纠正退料 C 行，跳过 D 行，剩余台账 E 行」，并单独一行解释「退料按原领料单价 × 累计退量覆盖重算，不取 ERP 退料回库金额」；
- 「重推死信」按钮只对 `ISSUE` 行有意义（退料事件重推不在本期），`hasDead` 只认 `gapType === 'ISSUE'` 且 `eventState === 'DEAD'` 的行。

## 9. 测试清单（`ReturnCostGapTest`）

| 用例 | 断言 |
|---|---|
| `issueGapOnlyWhenNoCost` | 领料成本 0 的行进台账且 `gapType=ISSUE`，不计入 `returnGapLines` |
| `returnGapWhenNeverWritten` | 退过料、领料有成本、退成本 0 → 台账 1 行 `gapType=RETURN`，`expectedReturnedCost` 正确 |
| `partialReturnTwiceWritesFullAmount` | 同领料行两次退料各 1 件（原 2 件 6.4）→ 补齐后 `returned_cost_amount = 6.4`，**这是 B 类缺陷的回归锁**（现状会停在 3.2） |
| `unitComesFromIssueCost` | 原领料 3 件 30 元（单价 10），退 2 件 → 写 20.0000，**不乘也不除错数量** |
| `resyncIsIdempotent` | 连点两次补齐，第二次 `returnCorrectedLines = 0` 且金额不变 |
| `skipReturnWhenIssueCostMissing` | 领料成本 0 的行不是退料偏差（归 ISSUE），补齐时不写退成本 |
| `adjustedRowsDoNotPolluteCost` | stub 的 ERP 响应混入 `quantity=0` 的 `IN` 行（模拟 `COST_ADJ`，真机 81.2820 vs 30.0000）→ 领料 fallback 单价与不含调整行时一致（§5 加固的回归锁） |
| `rtDocNoResolvesToIssueDoc` | 传 RT 单号 → 解析到原领料单并重算，不落 `missing` |
| `summarySplitsByGapType` | `issueGapLines + returnGapLines = gapLines`，且筛选条件同口径 |

造数与 M107 一致：`issued_cost_amount` 显式给 `"0"` / `"20.0000"`，别把 qty 当成本传（M107 §9 的坑）。`@Primary` 子类替身覆盖 `ErpOpenApiClient.fetchCosts`（不用 Mockito，AGENTS 坑 26）。

## 10. 真机验收计划

1. 重打 jar、重启 MES（六个环境变量 + `--spring.data.redis.port=16379`），ERP 保持 18080；
2. 打开「成本缺口」页：确认台账从 7 行变 13 行（7 领料 + 6 退料），退料行的「已回写/应回写」显示 `0.0000 / 80.0000` 这一档；
3. 点一键补齐，期望 `issuePricedLines=0`（7 行领料全是 DEAD 事件，补不出来）、`returnCorrectedLines=6`、`gapLinesAfter=7`；
4. psql 核对：6 行退成本变成 `80 / 20 / 10 / 10 / 10 / 6.4`，合计 `136.4`，退料偏差归零；
5. 再点一次补齐：`returnCorrectedLines=0`、`gapLinesAfter` 不变（幂等）；
6. 浏览器回归脚本 `e2e/m109-return-cost-gap.mjs`：台账含退料行、标签正确、补齐后偏差行消失、重复点不重复写。

## 11. 已知不做与备查

- **退料逐次单价**：见 §4 取舍；
- **退料事件重推**：`MATERIAL_RETURNED` 若哪天出现 DEAD，按 M108 的方式扩主题即可，本期台账的 `eventState`/`eventError` 对 `RETURN` 行仍会填（取的是同一张领料单的 `MATERIAL_ISSUED` 事件，语义上表示「这张单的领料事件状态」，前端不展示给退料行）；
- **`issued_cost_amount` 与 `issue_qty` 的匹配性**：`issue_qty = 0` 的行不会进任何口径，不需要额外守卫；
- **ERP 侧**：本里程碑不改 ERP。

## 12. 实施与验收记录（2026-12-27）

### 12.1 实施中撞到的两处硬坑（已写进 AGENTS.md 坑 163/164）

1. **注解 SQL 里的 `<>` 会让 MyBatis 解析 XML 失败，整个 Spring 上下文起不来**：`GAP_WHERE` 原本写 `returned_cost_amount <> ROUND(...)`，`@Select` 的 `<script>` 按 XML 解析，`<` 非法 → `SAXParseException: 元素内容必须由格式正确的字符数据或标记组成`。表现是 9 个用例全 `ERROR`、报错只有外层 `Failed to load ApplicationContext`，根因埋在 `Caused by` 的第 2 层。改用 `!=`（PostgreSQL 支持）即可；也可以用 `<![CDATA[...]]>`。
2. **text block 拼接片段时接缝没有换行，会粘成一个 token**：`ELSE """ + EXPECTED_RETURN_COST + """` 让 `ELSE` 与 `ROUND` 拼成 `ELSEROUND`，javac 不报错、MyBatis 报 SAX 错、JSqlParser 直接点名 `Encountered unexpected token: "ELSEROUND"`——看到这种「把两个词粘成一个」的 token 名，就是接缝换行丢了。片段两侧各留一个换行即可。

### 12.2 测试

`ReturnCostGapTest` 9 例首跑全 ERROR（第 1 个坑），修完 9 例全绿。**反向验证**两条：

| 反向改动 | 变红的用例 | 说明 |
|---|---|---|
| 覆盖写改回 `addReturnedCost`（累加） | `partialReturnTwiceWritesFullAmount`：`expected 0 but was 1` | B 类缺陷（分次退只写一半）确实被锁住 |
| `GAP_WHERE` 的退料偏差分支改成 `OR FALSE`（回到 M108 单口径） | `returnGapWhenNeverWritten` / `partialReturnTwiceWritesFullAmount` / `summarySplitsByGapType` 3 例 | 「判据是不一致，不是 =0」被锁住 |

与既有回归合并跑：`ReturnCostGapTest + MaterialCostGapTest + CostGapRepushTest = 32 例全绿`。

### 12.3 真机验收（`yichen_mes`，tenant 1）

| 步骤 | 结果 |
|---|---|
| 台账首屏 | `gapLines=13, issueGapLines=7, returnGapLines=6, gapDocs=12, gapQty=210`，与设计预测一致 |
| 退料行「应回写」 | `6.4 / 10 / 10 / 10 / 20 / 80`，合计 **136.4**；已回写合计 **3.2** |
| 第一次一键补齐 | `pricedLines=6, issuePricedLines=0, returnCorrectedLines=6, skippedLines=6, missingDocs=6 张（全是 DEAD 领料单）, gapLinesAfter=7` |
| psql 核对 | 6 行退成本变成 `80 / 20 / 10 / 10 / 10 / 6.4`，`SUM(returned_cost_amount)=136.4`（原 3.2），偏差归零 |
| 第二次一键补齐（幂等） | `returnCorrectedLines=0`，`gapLinesAfter=7` 不变，台账 `returnGapLines=0` |
| 剩余 7 行 | 全是 `ISSUE` + `DEAD`（ERP 指定批次可用 0），属 M108 已记录的数据性问题，不在本期范围 |

`issuePricedLines=0` 与 `missingDocs` 6 张一起说明了一件事：**领料侧这次一行都没补出来，不是算法没跑，而是 ERP 侧根本查不到这 6 张单的成本**——结果条把 `missingDocs` 单独列出，用户能立刻区分「补了没用」和「查不到」。

### 12.4 浏览器回归

`e2e/m109-return-cost-gap.mjs`（10 项）：四张卡文案、表格有「退料偏差」类型行、表头有「退料成本（已回写 → 应回写）」、偏差行显示 `0 → 80`、点补齐后结果条出现「纠正退料 1 行」「补齐领料 N 行」、退料偏差卡归零、表格不再有退料偏差行、零 `pageerror`、零接口 `code≠0`。造数用 psql 把 `MR202612160003` 的 `returned_cost_amount` 打回 0（脚本头部有注释）。

反向验证：把 `gapTypeOf` 改成恒返回 `'ISSUE'` → 2 项变红（类型标签、`0 → 80` 展示）。
