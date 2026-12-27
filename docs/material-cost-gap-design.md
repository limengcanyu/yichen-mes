# M107 领料成本缺口台账与一键补齐（设计）

> 状态：设计中 → 待实现
> 关联：M21-B（成本回写与 `/issues/backfill-cost`）、M22-A（未回填行数卡完工入库）、M106（对账看板里「MES 金额显示为 —」的根因）
> 对标：SAP 的「物料凭证未估价」清单（MB51/OMJJ 的 price control 缺失清单）、用友/金蝶的「出库单未取到成本」异常台账

## 1. 问题

M21-B 把 ERP 过账金额回写到 `wo_material_issue_line.issued_cost_amount`，但回写是**尽力而为**：

1. `MaterialIssueHandler.recordCost()` 整体 `try/catch`，失败只 `log.warn`——事件仍算投递成功（这是对的：库存已经动了，不能因为金额没写就让事件重试到 DEAD）；
2. 因此「哪几行缺成本」没有任何持久化的索引，只能靠人工猜单号再调 `POST /execution/issues/backfill-cost`；
3. 前端**没有这个接口的任何入口**（`grep backfill-cost` 在 `yichen-mes-ui/src` 零命中）；
4. 后果是三处可见的：工单材料成本算成半截（M22-A 只拦「完工入库」，已完工的历史单不拦）、成本类报表缺额、M106 对账里 MES 金额恒显示 `—`。

换句话说：能力（回填服务）早就有了，**缺的是「知道该补哪些」和「一个能点的按钮」**。

## 2. 目标与非目标

**做**
- 一个「缺口台账」：把「有实发量、金额为 0」的领料行连单据/工单/物料/事件状态一起列出来；
- 一个「一键补齐」：不给单号也能补——自动取台账里的单号去问 ERP；
- 补齐后立刻回显「还剩多少缺口」，让操作者看到收敛。

**不做**
- 不新建表、不加迁移里的业务表（缺口是「金额=0 且有量」的派生事实，落表就会与源数据不一致）；
- 不改 `recordCost` 的降级语义（库存投递不能因金额失败，M21-B 的取舍是对的）；
- 不做定时任务自动补（先在页面上给人一个明确的动作；定时补数要另配告警与值班口径，见 §10）；
- 不处理退料缺口（`returned_qty > 0 且 returned_cost_amount = 0`）——见 §10。

## 3. 口径：什么叫「缺成本」

```sql
h.status = 'ISSUED'                    -- 只认已发料；草稿/已红冲不参与
AND h.deleted = FALSE AND l.deleted = FALSE
AND l.issue_qty > 0                    -- 有实发量
AND COALESCE(l.issued_cost_amount, 0) = 0   -- 金额为 0（含 NULL）
```

四条都是必要的：
- **只认 `ISSUED`**：`REVERSED`（红冲）的行金额本来就该留着给审计看，不补；
- **`issue_qty > 0`**：0 数量的行没有成本是正常的；
- **`= 0` 而不是 `IS NULL`**：V28 的列默认值是 `0`，用 `IS NULL` 会一行都查不到；
- **不做「金额与数量是否匹配」的判定**：单价 0 的赠品/样品是真的 0 成本，不能当缺口。

## 4. 数据：不建表，靠派生查询

台账 SQL 只 join 两张表，且都用冗余列（`wo_material_issue.work_order_doc_no`、`wo_material_issue_line.material_code`），不再连 `wo_order` / `md_material`：

```sql
SELECT l.id AS line_id, h.id AS issue_id, h.doc_no, h.work_order_doc_no,
       l.line_no, l.material_id, l.material_code,
       l.issue_qty, l.returned_qty, l.issued_cost_amount, h.issue_time
FROM wo_material_issue_line l
JOIN wo_material_issue h ON h.id = l.issue_id
WHERE h.status = 'ISSUED' AND h.deleted = FALSE AND l.deleted = FALSE
  AND l.issue_qty > 0 AND COALESCE(l.issued_cost_amount, 0) = 0
```

索引：`wo_material_issue_line(tenant_id, issue_id)` 已有（V12 建）；`wo_material_issue(tenant_id, doc_no)` 唯一索引已有。缺口扫描是小表上的条件过滤，本里程碑**不加索引**。

实现位置：`com.yichen.mes.openapi.mapper.MaterialCostGapQueryMapper`（**必须在 `mapper` 包**，AGENTS 坑 155），与 M106 的 `ErpReconcileQueryMapper` 同款——只读 `wo_*` 表、不写。`summary` 与列表用同一条 WHERE 的两条 SQL（`count/sum` 与分页），不要「先分页再在 Java 里汇总」。

## 5. 事件状态：区分「没推成功」和「推成功但没回写」

同一个「金额 0」有两种完全不同的原因，页面必须能分辨，否则操作者会对着一个从未推送成功的单反复点「补齐」：

| `eventState` | 含义 | 该做什么 |
|---|---|---|
| `SENT` | `MATERIAL_ISSUED` 事件已投递成功 → ERP 有流水，金额本该回写 | 点补齐（大概率一次就好） |
| `PENDING` | 事件存在但未投递成功（`NEW` / `FAILED` / 重试中） | 先去「事件投递」页重投，再回来补 |
| `DEAD` | 已置死信 | 事件投递页查原因；补齐补不出来 |
| `NONE` | 没有对应事件（M106 之前的历史数据） | 补齐会落到 `missing`，需要人工判断 |

实现：一次批量查 `sys_outbox`（`topic = 'MATERIAL_ISSUED'`, `doc_no IN (...)`），在 Java 侧按 `doc_no` 取「最差状态」聚合（`DEAD > PENDING > SENT`），不做 SQL 侧聚合（避免 `GROUP BY` 与分页打架）。

## 6. 接口

### 6.1 缺口台账

```
GET /api/v1/execution/issues/cost-gaps?pageNum=1&pageSize=20&docNo=&workOrderDocNo=&materialCode=
权限：exe:material:issue（沿用领料，不加新权限码）
```

```json
{
  "records": [{
    "lineId": "2136...", "issueDocNo": "MR202612260001", "workOrderDocNo": "WO202612160015",
    "lineNo": 1, "materialId": "2128...", "materialCode": "MES-E2E-001",
    "issueQty": 2.0, "returnedQty": 0, "issuedCostAmount": 0,
    "issueTime": "2026-12-26T10:12:33", "eventState": "SENT"
  }],
  "total": 37, "pageNum": 1, "pageSize": 20,
  "summary": { "gapLines": 37, "gapDocs": 6, "gapQty": 128.0 }
}
```

`summary` 是**全量筛选结果**的汇总（不是当前页），与 M50 账龄表的约定一致：只在页面内自证、不与外部账对的合计，就跟筛选走。`gapQty` = `SUM(issue_qty)`。

### 6.2 一键补齐

```
POST /api/v1/execution/issues/cost-gaps/backfill
权限：exe:material:issue
Body: { "docNos": ["MR202612260001"] }   // 可省；省略=自动取台账里的单号
```

```json
{
  "requestedDocs": 6,        // 实际交给回填服务的单号数
  "truncated": false,        // 缺口单号超过上限被截断
  "pricedLines": 35,         // 服务侧报「已定价」的行数（口径见下）
  "skippedLines": 0,         // 服务侧跳过（已有金额/查不到行）
  "missingDocs": ["RT202612010001"],  // ERP 查不到流水 → 事件多半没推成功
  "gapLinesAfter": 2         // 补齐后剩下的缺口行数（操作者据此判断是否继续）
}
```

编排规则：
1. 传了 `docNos` 就补这些（最多 50，超了 `10001`）；
2. 没传就从台账取**去重**单号：`SELECT DISTINCT h.doc_no ... ORDER BY h.doc_no LIMIT 51`，**取到 51 条即截断到 50**并置 `truncated = true`（不静默丢弃，页面顶部黄条提示「还有 N 张未处理，请缩小筛选范围」）；
3. **补的是整单，不是缺口行**：`MaterialCostBackfillService` 的语义是「按单号问 ERP、按 (物料, 批次) 聚合、覆盖写整单所有行」。同一张单里原本已有金额的行会被改写成 ERP 的聚合值——两者本应相等（同一个出库金额），所以这是幂等的；但**不要**误以为「只补缺的那几行」。这也是 `pricedLines` 不能与「补齐的行数」画等号的原因：它数的是服务处理过的行。
4. 复用 `MaterialCostBackfillService.backfill()`，不重写成本取数逻辑；
5. 补齐后再查一次缺口行数得到 `gapLinesAfter`——这是本接口唯一的收敛证明，也是前端判断「要不要继续补」的依据。

## 7. V56：历史 outbox 补 `doc_no`（M106 遗留）

M106 起事件写入点会落 `doc_no`，但在此之前写入的 72 条事件 `doc_no` 为空，导致对账看板把这些已成功推送的历史单报成「缺事件」。用一条**纯数据修复**迁移补上：

```sql
DO $$
DECLARE r RECORD; v TEXT;
BEGIN
  FOR r IN SELECT id, payload FROM sys_outbox WHERE doc_no IS NULL AND payload IS NOT NULL LOOP
    BEGIN
      v := COALESCE((r.payload::jsonb) ->> 'issueDocNo',   -- MATERIAL_ISSUED / MATERIAL_RETURNED
                    (r.payload::jsonb) ->> 'docNo',        -- WO_COMPLETED
                    (r.payload::jsonb) ->> 'workOrderDocNo'); -- INSPECTION_DECIDED
      IF v IS NOT NULL AND length(v) <= 32 THEN
        UPDATE sys_outbox SET doc_no = v WHERE id = r.id;
      END IF;
    EXCEPTION WHEN others THEN NULL;   -- 非法 JSON 行原样跳过，不阻断迁移
    END;
  END LOOP;
END $$;
```

三条约束：
- **必须用 `DO` 块逐行 + `EXCEPTION`**：`payload::jsonb` 遇到非法 JSON 会直接抛错让整个迁移失败，而 `sys_outbox.payload` 是 `TEXT`（V5），历史里存不存在非 JSON 内容无法先证明；
- **`length(v) <= 32`**：`doc_no` 是 `VARCHAR(32)`，超长会报 `value too long`；
- **只补 NULL**，已有值不动（否则会覆盖 M106 之后写入的正确值）。

## 8. 前端

新页面 `views/execution/CostGap.vue`（「成本缺口」）+ 路由 `/execution/cost-gaps` + 手写侧栏菜单——**三处同改**（AGENTS 坑 49）。

- 顶部：三张口径卡（缺口行 / 涉及单据 / 缺口数量）+ 「一键补齐」按钮（`el-button type="primary"`，带 loading）；
- 筛选：单号 / 工单号 / 物料编码 + 查询重置；
- 表格列：单号、行号、工单号、物料编码、发料数量、已退、已发成本（恒 0，红字）、发料时间、事件状态（`el-tag`：已投递/待投递/死信/无事件）；
- 补齐结果用 `ElMessage` + 顶部 `el-alert`：`补齐 N 行，仍缺 M 行`；`truncated` 时黄条；`missingDocs` 非空时列出前 5 个单号（剩余折叠成「等 N 张」）。

不做「每行一个补齐按钮」（行级补齐没有意义：ERP 的成本接口是按单号取数）。

## 9. 测试清单（`MaterialCostGapTest`）

ERP 用 `@TestConfiguration` + `@Primary` 子类 override `ErpOpenApiClient.fetchCosts()`（照 `MaterialCostTest.HandlerStub` 的写法，AGENTS 坑 26：Java 25 上不用 Mockito）。

1. 缺口台账只列 `ISSUED` + 有量 + 金额 0 的行（造：正常单、DRAFT 单、REVERSED 单、0 数量行、已有金额行）；
2. `eventState` 四种状态各一条（SENT / NEW / DEAD / 无事件），且同一单号多事件取最差；
3. 关键词筛选（单号 / 工单号 / 物料编码）各命中；
4. `summary` 是全量口径而非当前页（`pageSize=1` 时 `gapLines` 仍为总缺口）；
5. 一键补齐（传 `docNos`）：ERP 返回成本 → 行金额写入 → `gapLinesAfter` 下降；
6. 一键补齐（不传 `docNos`）：自动取台账单号，`requestedDocs` 等于去重单号数；
7. 缺口单号超过 50 → `truncated = true` 且只补 50 张；
8. ERP 查不到流水 → 进 `missingDocs`，行金额保持 0、不写 0 覆盖（`missing` 不落库）；
9. `docNos` 传 51 个 → `10001`；
10. 补齐两次：第二次**金额不变**且 `pricedLines = 0`、`skippedLines > 0`——`MaterialCostBackfillService` 对「已有金额且等于目标值」的行记 `skipped` 并跳过写入（真机二次补齐同样返回 `pricedLines = 0`，见 §11）。**这是「结果幂等、计数不幂等」**：数据不动，但返回里会报 skipped，别把 skipped 当成「又写了一遍」；
11. 批次兜底：MES 行有批次、ERP 只回 `DEFAULT` → 按「物料级加权单价 × 本行实发数量」补，`fallbackLines` 单独计数（§11）；
12. 兜底按行数量分摊：同物料两个批次各 2 / 6，ERP `DEFAULT` 共 8 件 80 元 → 分别补 20 / 60（不是「整单金额只给第一行」）；
13. 精确批次优先：ERP 同时给 `DEFAULT` 与真实批次时取真实批次金额，`fallbackLines = 0`。

测试里 ERP 用 `@TestConfiguration` + 记录型假客户端（AGENTS 坑 26：不用 Mockito inline mock）。

**造数注意**：缺口行＝「有实发量 + `issued_cost_amount = 0`」，造数 helper 的 cost 参数必须显式给 `"0"`——第一版把 cost 当 qty 传（写成 10 / 1 / 2），10 例里挂了 7 例，全部红在「台账 0 行」上。

## 11. M107-B 补记：批次对不上时的兜底（真机验收发现）

真机验收第一次跑一键补齐时返回 `pricedLines = 0 / skippedLines = 0 / missingDocs = []`——**什么都没干，也不报缺**。查明原因：

- MES 行带真实批次（`MAT-001-20261216-0002` 等），而 ERP `inv_transaction` 的 `MES_OUT` 流水 **37/45 条落的是 `DEFAULT`**（推送时批次没落库）；
- 原回填按 `(materialId, batchNo)` 精确建键，两边永远对不上 → 每行都走「金额为 null → continue」，且因为**单号确实查到了流水**，也不会进 `missing`。用户视角就是「按钮点了没反应」。

修法（`MaterialCostBackfillService`）：

1. 先用精确 `(物料, 批次)` 聚合金额（原逻辑不变，含「同键多行只给第一行」）；
2. 精确键取不到时，退化为**物料级加权单价 × 本行数量**：`单价 = ΣDEFAULT.costAmount ÷ ΣDEFAULT.quantity`（中间 6 位、结果 4 位四舍五入）；多行各自分摊，不受 `used` 限制；
3. 单价算不出来（数量 0 / 金额空）或算出 0 → **跳过不写**（AGENTS 坑 45：0 金额不要往下游传）；
4. `Result.fallback` 单独计数 → `CostGapBackfillResult.fallbackLines` → 前端结果条明示「其中 N 行是批次对不上、按物料级单价估算补的，建议到 ERP 核对」。

真机实测（同一库，2026-12-27）：

| 步骤 | requestedDocs | pricedLines | fallbackLines | missingDocs | gapLinesAfter |
|---|---|---|---|---|---|
| 补齐前台账 | — | — | — | — | 23 行 / 22 单 |
| 单张 `MR202612160003` | 1 | 1 | 1 | 0 | 22（8 件 × 10 元 = 80 元） |
| 一键补齐（不传单号） | 21 | 15 | 10 | 6 | 7 |
| 再补一次 | 6 | 0 | 0 | 6 | 7（不变） |

剩下 7 行的 `eventState` **全是 `DEAD`**——即「事件根本没推到 ERP」，所以 ERP 没有流水可补。这正是台账要把事件状态并排列出来的原因：`DEAD` 该去重推事件，`SENT` 才该点一键补齐。

## 12. 已知不做与备查

- **退料缺口**：`returned_cost_amount` 是**累加**语义（同一原领料行可分次退），补数服务靠「已有金额就跳过」兜重复；要在台布里表现为「缺」就得知道「应退多少」，而 ERP 的成本接口按单号给的是聚合值，无法判断分次退的差异。硬做会把「已退 3 次、其中 1 次没回写」误判成「该退 1 次」。留给「退料回写失败」单独一次里程碑，届时需要 ERP 侧按 `sourceIssueDocNo + 行号` 返回明细。**注意退料回填本身已有批次兜底**（§11 同款，累加到 `issueLine.returned_cost_amount`），只是台账不列退料行；真机当前有 6 行「有退量、退成本 0」，等那一期一起收；
- **定时自动补齐**：定时任务在没有告警与值班口径时等于「悄悄改数」。要做得配「补齐次数超阈值告警 + 每次补齐落审计」，属于运维能力，另开；
- **`recordCost` 留痕**：现在是 `log.warn`，加了台账之后不再需要额外的「失败表」——台账本身就是留痕（金额还是 0 就是没成功）。**不要为了留痕新建 `cost_write_failure` 表**，那会与台账口径重复且必然不同步（AGENTS 坑 62 的同款判断）；
- **ERP 侧**：本里程碑不改 ERP。`/open/v1/inventory/costs` 已能按单号批量返回成本，够用。
