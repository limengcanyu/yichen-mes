# M24-G 采购提前期偏移（建议下单日）

> 状态：**已交付**（MES 单仓组件，ERP 零改动）；测试 9+1 例全绿（真实 PG），真机三段 + 浏览器 20 断言全绿
> 前置：M24-B 净需求、M24-D 安全库存与围栏、M24-F 在途按交期分档
> 对标：SAP MD04「可用日期 vs 采购提前期（planned delivery time）」、Odoo `product.supplierinfo.delay` / `purchase.order.line.date_planned`、用友/金蝶「请购建议下单日」

## 1. 为什么要这一段

MRP 现在只回答「缺多少」，不回答「**最晚什么时候必须下单**」。计划员看到「MAT-002 12-25 缺 30 件」，得自己拿日历往回数：提前期 7 天 → 今天 12-19 已经过了下单日，得立刻下。算错一天就是断料，漏看一行就是停线。

已有的一半在 ERP：`base_material.lead_time_days`（V24：「采购提前期（天），**0 = 未维护**」），采购订单下单时用它推算预计到货日。MES 侧完全没用上——`md_material` 没有这个字段，MRP 页也看不出「该不该今天下单」。

**这一段只补「日期」，不动「数量」**：净需求算法一行不改，只多给一个 `需求日 − 采购提前期` 的建议下单日、以及「已过/临近/正常」三态。

## 2. 范围界定（最重要的取舍）

| 对象 | 做什么 | 不做什么 | 理由 |
|------|--------|----------|------|
| 采购件 | 「建议下单日」列 + 三态高亮 + 统计「已过下单日 N 行」 | 不改净需求、不改 PR 的 `deliveryDate`、不加筛选 | 提前期是主数据、减法可确定 |
| 自制件 | 不加日期列，缺口行提示「开工时机走 APS 倒排」 | **不**用「需求日 − 制造提前期」算开工日 | MES 已有 APS-2 倒排输出 `latest_start`（无限产能最晚开工）与 `feasibility`。MRP 再造一个减法，会和 APS 的答案矛盾（APS 考虑工位产能、并行度、日历），计划员不知道该信哪个 |
| 存储 | 实时计算，不落库 | 不存「建议下单日」快照 | 提前期与需求日都会变；存下来就会出现「昨天算的下单日」压在今天的页面上 |

**自制件不做减法**是这一段的核心取舍。SAP 里制造提前期（FERTH）与采购提前期（WEBAZ）本来就分属两个字段、两套算法（前者要跑排程），ERP 现在只有一个 `lead_time_days` 且语义明确写着「采购提前期」。硬拿它给自制件算开工日，等于把「7 天采购」当成「7 天生产」，比不算更糟。

## 3. 数据来源

### 3.1 ERP 零改动

`BaseMaterial.leadTimeDays`（`Integer`，V24）已在实体上，开放物料接口 `/open/v1/base/materials` 直接回实体 → 自动透出（M24-D 已确认「加字段即自动透出」）。**本段 ERP 不改一行代码**，只做真机核对。

### 3.2 MES 镜像（V39）

```sql
ALTER TABLE md_material ADD COLUMN IF NOT EXISTS lead_time_days INT NOT NULL DEFAULT 0;

COMMENT ON COLUMN md_material.lead_time_days IS
  '采购提前期天数（ERP base_material.lead_time_days 的同步镜像）：0 = 未维护，不推算建议下单日';
```

**`NOT NULL DEFAULT 0`，同步时 null 归 0**（与 `safety_stock` 同构）：

- 不用可空列：`MaterialSyncService` 更新走 `updateById`，它**跳过 null**——ERP 把提前期从 7 清空时，库里旧值 7 会残留，页面继续按 7 天算。归一成 0 就没有这个坑，且与 ERP「0 = 未维护」的语义一致（镜像层不做 0 → null 的反向加工）。
- MES 侧把 `null / 0 / 负数` 一律当「未维护」。**要表达「当天到货」必须填 1**，这个限制写进字段注释与页面提示。

同步链路：`ErpMaterialDto` 加 `leadTimeDays` → `MaterialSyncService.copy()`（`null → 0`）→ `Material` 实体加 `Integer leadTimeDays`。

## 4. 计算口径

### 4.1 建议下单日

```
suggestedOrderDate = earliestDate − leadTimeDays      // 仅 BUY 行，且 leadTimeDays > 0 且 earliestDate != null
```

| 输入 | 输出 |
|------|------|
| 需求日 12-25、提前期 7 | 12-18 |
| 需求日 12-25、提前期 0 / 负数（镜像层 null 已归 0） | `null`（未维护，**不猜**） |
| 需求日 null（销售行没交期）、提前期 7 | `null`（缺起点，算不出） |
| 自制件行 | `null`（本段不做） |

`null` 与「需求日当天」是两件事：填 0 会让页面显示「今天下单」，看起来正常，实则提前期根本没维护——这正是要防的。

### 4.2 三态（后端算，前端只渲染）

与 M12-D 采购订单 `deliveryStatus=OVERDUE|DUE_SOON` **完全同构**，今天一律用服务端 `LocalDate.now()`：

| 状态 | 条件 | 页面 |
|------|------|------|
| `OVERDUE` | `suggestedOrderDate < 今天` | 红色 + tooltip「已过建议下单日 N 天，需立即下单」 |
| `SOON` | `今天 ≤ suggestedOrderDate ≤ 今天 + 3` | 橙色 + tooltip「临近下单日」 |
| `NORMAL` | `suggestedOrderDate > 今天 + 3` | 常规 |
| `null` | 无建议下单日，**或本行没有缺口** | 日期照常显示、不标色（无建议日显示「—」） |

**`orderDateState` 只在「净需求 > 0」时才判定**：已满足的行（`netQty = 0`）与供给未知的行（`netQty = null`）没有「今天要不要动手」这个问题——给它们标红会出现「红了一片但都不用管」，统计卡与红色行数也对不上。`suggestedOrderDate` 本身仍照算照显示（纯日期信息，不含行动判断）。

于是 **「标红的行」≡「`orderDateState == OVERDUE` 的行」≡「统计卡上的数字」**，三者恒等。

**为什么后端算而不是前端比日期**：① 与 M12-D 同构，全系统一个「今天」；② 可以写测试断言三态（前端算的话浏览器回归才能覆盖）；③ 统计卡的数字与行高亮必然一致。

### 4.3 统计与「未维护」显式化

- `MrpResult.lateOrderCount` = `orderDateState == OVERDUE` 的采购行数（因为 state 已按「有缺口」过滤，这里不再重复判断）。只算有缺口的行：已满足的行过了下单日也没有行动意义（不用买），算进来会把统计数字撑大、失去执行力。
- `MrpResult.leadTimeMissingCount` = 采购件中「**有缺口**（`netQty > 0`）但提前期为 0/null/负数」的行数。页面在 `> 0` 时显示一条黄色提示条：「N 行未维护采购提前期，无法给出建议下单日，请在 ERP 物料页补齐」。

为什么要这条提示：`lead_time_days` 的默认值就是 0，功能刚上线时**几乎全是未维护**，页面上「建议下单日」会整列都是「—」，看起来像没生效。未维护必须自己说出来（与 M24-B 的「供给未知」、M24-F 的「已回落汇总」同一原则：**沉默的缺失比错误的数字更难查**）。

## 5. 接口契约

`GET /api/v1/execution/mrp/net-demand` 的响应（`MrpResult`）：

```jsonc
{
  "buyLines": [{
    "materialId": "...", "materialCode": "MAT-002", "earliestDate": "2026-12-25",
    "netQty": 30,
    "leadTimeDays": 7,                 // 新增：镜像值原样回显（null/0 = 未维护）
    "suggestedOrderDate": "2026-12-18",// 新增：仅 BUY 且可算时非空
    "orderDateState": "OVERDUE"        // 新增：OVERDUE / SOON / NORMAL / null
  }],
  "lateOrderCount": 3,                 // 新增：OVERDUE 且有缺口的采购行数
  "leadTimeMissingCount": 2            // 新增：有缺口但提前期未维护的采购行数（页面提示条）
}
```

**毛需求接口（`/sales-demand`）不填这三个字段**：毛需求没抵供给，「该不该下单」还没结论，给了反而误导（与「安全库存/可用库存列只在净需求显示」同一逻辑）。

## 6. MES 实现

| 层 | 文件 | 改动 |
|----|------|------|
| 迁移 | `V39__material_lead_time.sql` | `md_material.lead_time_days INT` |
| 同步 | `ErpMaterialDto` / `Material` / `MaterialSyncService.copy()` | 加 `leadTimeDays`，原样落库 |
| 算法 | `MrpPlanServiceImpl` | 新增 `queryLeadTimes(materialIds)`（一次 `in` 查镜像，无 N+1）；`fillRow` 内对 BUY 行算建议日与三态 |
| DTO | `MrpLine` / `MrpResult` | 加 `leadTimeDays` / `suggestedOrderDate` / `orderDateState` / `lateOrderCount` / `leadTimeMissingCount` |
| 前端 | `Mrp.vue` | 采购件表（净需求）「需求日」后加「建议下单日」列；统计卡加「已过下单日（行）」；口径提示补一句 |

`fillRow` 现在 5 参（M24-F），加提前期 Map 后按「物料 → 提前期」查；**不要为每行单独查库**。

## 7. 前端

- **列**：只有 `mode === 'net'` 且采购件表有，插在「需求日」**之后**（读起来是「什么时候要 → 什么时候得下单」）。宽度 120，`suggestedOrderDate || '—'`；`OVERDUE` 红色（复用 `.due-missing` 那套警示色语义令牌）、`SOON` 橙色；tooltip 写清「= 需求日 − 采购提前期（N 天）」。
- **列宽预算**：采购件表加这一列后总宽约 1430px，1680 视口（去掉侧栏 ~200）只剩 ~50px 余量。落地时先量实际渲染，超了就按既有手法收敛：物料编码 130→120、来源订单 `min-width` 180→160，**不要靠压缩字号**（AGENTS.md 的「新增列表列要先算总宽」坑）。
- **统计卡**：现有「有缺口（行）/ 可落单（行）/ 已满足（行）/ 未知（行）」+ 围栏外，新增「**已过下单日（行）**」。六项在 1680px 下需要 `flex-wrap`，不压字号。
- **提示条**：`leadTimeMissingCount > 0` 时显示黄色 alert（`type=warning`），说明「N 行未维护采购提前期，无法给出建议下单日，请在 ERP 物料页补齐」；与两类「未知」红色 alert 区分开（那是算不出来，这是主数据没维护）。
- **口径提示**补一句：「建议下单日 = 需求日 − 物料采购提前期（来自 ERP 物料主数据，0 或空视为未维护）；只提示不改变净需求；自制件的开工时机请看 APS 倒排的『最晚开工』。」
- **自制件表**：页脚加一行静态说明（不自建日期列）。

## 8. 测试计划

新增 `MrpLeadTimeOffsetTest`（号段 `9_995_*`，日期相对 `LocalDate.now()`）：

1. `suggestsOrderDateByLeadTime` —— 提前期 5、需求日 +10 → 建议日 +5、`NORMAL`
2. `zeroLeadTimeMeansUnmaintained` —— 提前期 0 → `suggestedOrderDate` null、state null
3. `missingDueDateLeavesSuggestionNull` —— 销售行无交期 → null
4. `onlyBuyLinesGetSuggestion` —— 自制件行 null
5. `overdueWhenOrderDatePassed` —— 提前期 10、需求日 +3 → 建议日 −7 → `OVERDUE`
6. `soonWithinThreeDays` —— 建议日 = 今天 +2 → `SOON`；= 今天 +3 仍 `SOON`；= 今天 +4 → `NORMAL`
7. `lateOrderCountOnlyCountsShortage` —— 一条 OVERDUE 有缺口 + 一条 OVERDUE 已满足（`state=null`）→ count = 1、只有一行红
8. `missingLeadTimeCountExposesRows` —— 两条有缺口、提前期 0/null → `leadTimeMissingCount = 2`（已满足行不计）
9. `grossModeHasNoSuggestion` —— `sales-demand` 三字段全空、两个计数为 0

`MaterialSyncTest` 补 1 例：ERP 回 `leadTimeDays=7` → `md_material.lead_time_days = 7`；回 null → 落 **0**（列 NOT NULL，且 `updateById` 跳过 null 会让旧值残留）。

测试夹具直接写 `md_material`（含 `lead_time_days`），**不走同步链路**——`MrpLeadTimeOffsetTest` 只验算法与三态，同步由 `MaterialSyncTest` 单独覆盖，两者互不依赖。

## 9. 真机验收

1. ERP 物料接口返回 `leadTimeDays`（`curl` 开放接口，验签走 MES 客户端或脚本）。
2. `PUT /base/materials/{id}` 把 MAT-002 提前期改 7（ERP 业务接口，让 `updated_time` 前移）→ 调 `POST /api/v1/base/materials/sync` 触发 MES 同步、`GET .../sync/status` 确认 `updated ≥ 1` → `md_material.lead_time_days = 7`（M24-D 踩过「直改库不同步」）。
3. MRP 净需求：MAT-002 12-25 行的建议下单日 = 12-18，`OVERDUE`；12-28 行 = 12-21，`OVERDUE`；某远期行 `NORMAL`。
4. 统计卡「已过下单日（行）」与表内红色行数一致。
5. 把提前期改回 0 → 同步 → 建议列全变「—」、统计归 0（验证「未维护不猜」）。

浏览器回归（Playwright + Edge headless）复用 M24-F 脚本骨架：
- 建议下单日列存在、12-25 行显示 `2026-12-18` 且为红色（`OVERDUE`）
- 提前期改 0 后该列显示「—」、无红色
- 统计卡「已过下单日」数字与红色行数一致
- 口径提示含「提前期」与「APS 倒排」

## 10. 明确不做

- **自制件制造提前期**（需求日 − 制造天数/PERT）——与 APS `latest_start` 冲突，见 §2。
- **「只看已过下单日」筛选**——工具栏已有「只看缺口」「围栏」，「只看缺口」默认开时行数本就不多；真需要再加。
- **把建议下单日写进 PR / 工单**——PR 记「要什么、什么时候要」，下单时点是执行决策；ERP PR 也没有该字段，硬写会把计划日期钉成事实。
- **提前期变更历史 / 供应商级提前期**——ERP 只有物料级一个值（M12-D 口径），不做多供应商差异化（那要 `supplier_material` 主数据，属另一段）。
- **提前期自动推算**（按历史到货准时率）——数据量不够，先让主数据可信。
- **落单时校验「已过下单日」**——净需求是事实、落单是决策，拦住只会让缺口被隐藏。

## 11. 自审

| # | 问题 | 回答 |
|---|------|------|
| Q1 | 为什么不给自制件算开工日？ | APS-2 倒排已输出 `latest_start` + `feasibility`，MRP 的减法不考虑工位产能/日历/并行度，两套答案必然矛盾。见 §2 |
| Q2 | 提前期 0 为什么当「未知」而不是「当天」？ | ERP V24 注释写明「0 = 未维护」。当当天会显示一个看起来合理的日期，掩盖主数据缺失 |
| Q3 | 建议下单日要不要落库？ | 不落。提前期与需求日都会变，落库等于把昨天的推断压到今天的页面 |
| Q4 | 三态为什么后端算？ | 与 M12-D `deliveryStatus` 同构、口径唯一、可单测；前端只做颜色 |
| Q5 | `SOON` 阈值为什么 3 天？ | 沿用 M12-D `DUE_SOON` 的既有阈值，不新引入数字 |
| Q6 | 已满足的行过了下单日要不要算？ | 不算，且 `orderDateState` 直接置 null（日期仍显示）。不买就没行动意义，标红会「红了一片但都不用管」，统计与高亮也对不上 |
| Q7 | 毛需求模式为什么不给？ | 没抵供给，「该不该下单」还没结论；与安全库存列只在净需求显示同逻辑 |
| Q8 | 提前期特别大（如 999）会怎样？ | 建议日会拉到很早，显示 OVERDUE。这是真实结论（该料提前期太长，早就该下单），不裁剪 |
| Q9 | 物料同步滞后会怎样？ | 建议日基于上次同步的快照。页面口径提示已注明「来自 ERP 物料主数据」，与安全库存同处理 |
| Q10 | 会不会和围栏冲突？ | 不冲突。围栏管「本次落单动不动手」，建议日管「下单时机」；围栏外的行可以同时是 OVERDUE，两者都显示 |
| Q11 | 为什么列不做成可空？ | `updateById` 跳过 null，ERP 清空提前期时旧值会残留。`NOT NULL DEFAULT 0` + 同步 null 归 0，与「0 = 未维护」一致 |
| Q12 | 跨时区？ | 系统单时区（CST），服务端 `LocalDate.now()` 即业务日；不引入时区参数 |
| Q13 | 提前期为负数？ | 视为未维护（防御性判断 `> 0` 才计算）。ERP 前端已限制最小 0，负数只可能来自脏数据 |
| Q14 | 全公司都没维护提前期，页面会不会像坏掉？ | 会，所以有 `leadTimeMissingCount` + 黄色提示条点明「未维护」，推动补主数据而不是让人以为功能没生效 |

## 12. 交付节奏

1. 本文档确认 → 2. V39 + 同步链路 + 算法 + DTO → 3. 测试（9+1 例，真实 PG）→ 4. 前端列/统计卡/提示 → 5. 真机验收 + 浏览器回归 → 6. 文档同步（本文档 §13 验收记录、`AGENTS.md`、`docs/progress-log.md`）→ 7. 提交推送。

ERP 侧**无改动、无迁移、无测试**，只需在验收时确认开放物料接口透出 `leadTimeDays`。

## 13. 验收记录

### 13.1 测试（真实 PostgreSQL 18，Testcontainers）

| 类 | 例数 | 覆盖 |
|----|------|------|
| `MrpLeadTimeOffsetTest` | 9 | 建议日 = 需求日 − 提前期；提前期 0 当未维护；OVERDUE；SOON 边界（今天 / 今天+3 / 今天+4）；已满足行给日期不给状态；缺需求日不误判；自制件无偏移；毛需求模式不给；统计与行数恒等 |
| `MaterialSyncTest`（补 1 例） | 8 | `leadTimeDays=7` 落 7；缺省落 0；**ERP 回 null 时旧值必须被清成 0**（`updateById` 跳过 null） |

回归另跑 `MrpDatedInTransitTest`(11) + `MrpNetDemandFlowTest`(8) + `MrpReleaseFlowTest`(10)，与 M24-F 口径无冲突。

### 13.2 真机造数（2026-12-20）

| 物料 | ERP 提前期 | 需求日 | 建议下单日 | 三态 | 说明 |
|------|-----------|--------|------------|------|------|
| MAT-002 | 7 | 12-22/12-24/12-25/12-28 | 12-15/12-17/12-18/12-21 | null | 已被在途覆盖（净 0），日期照显示、不标色 |
| MAT-FAR-001 | 15 | 12-30 | 12-15 | **OVERDUE** | 缺口 20，`lateOrderCount=1` |
| MAT-LT-005 | 5 | 12-25 | 12-20（今天） | **SOON** | 缺口 30 |
| MAT-LT-000 | 0（未维护） | 12-28 | — | null | 缺口 20，`leadTimeMissingCount=1` |

同步链路核对：ERP 物料走 `PUT /base/materials/{id}`（前移 `updated_time`）→ `POST /base/materials/sync` → `md_material.lead_time_days` 依次为 7 / 15 / 5 / 0，与 ERP 一致。

### 13.3 接口核对

`GET /api/v1/execution/mrp/net-demand?from=2026-12-19&to=2027-02-17&fenceDays=10`

- `buyLines[].leadTimeDays` / `suggestedOrderDate` / `orderDateState` 与上表逐行一致；
- `lateOrderCount = 1`、`leadTimeMissingCount = 1`，与「OVERDUE 行数」「有缺口且提前期 null 的行数」相等；
- 毛需求 `GET /sales-demand` 三类新字段全为 null、两个统计为 0。

### 13.4 浏览器回归（Playwright + Edge headless，20 断言全绿）

脚本 `/tmp/pw/browser-m24g.cjs`：接口 9 条 + 页面 11 条（两列存在、OVERDUE「已过」红、SOON「临近」黄、未维护「—」、已满足行不带标签、统计卡、黄色提示条、口径文案、自制件表无该列），无 `pageerror` / `console.error`。截图已归档 `docs/images/m24g-mrp.png`（整页）、`docs/images/m24g-buy-table.png`（采购件表：OVERDUE 红「已过」/ SOON 黄「临近」/ 未维护「—」）。

### 13.5 落地时发现并修掉的偏差

1. **列定义从「可空」改成 `NOT NULL DEFAULT 0`**：`MaterialSyncService` 更新走 `updateById`，跳过 null —— ERP 把提前期清空时旧值残留，页面会按已下线的提前期继续算。归一成 0 后「清空 = 未维护」自然成立，并补了专门用例。自审 §11 Q11 已同步。
2. **列宽横向溢出**：加两列后采购件表总宽超视口，`来源订单` 被裁。压「物料编码/名称/来源订单/数量列」，`建议下单日` 给足 140（日期 + 标签同一行，否则标签换行导致行高不齐）。
3. **列表里「已满足行仍显示建议日」容易被当 bug**：`只看缺口` 默认勾选时这些行本就不显示，取消勾选后可见，tooltip 注明「本行已满足，仅作参考」。

### 13.6 明确不做（复核）

自制件制造提前期、只看已过下单日筛选、把建议日写进 PR/工单、提前期变更历史、供应商级提前期、提前期自动推算、落单时校验已过下单日。
