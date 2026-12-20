# M25 预测与独立需求（MRP 第二需求源）

> 状态：已交付（2026-12-20，MES 单仓组件，ERP 零改动）
> 前置：M24-A 毛需求、M24-B 净需求、M24-E 按交期拆行、M24-F 在途分档、M24-G 提前期偏移
> 对标：SAP `MD61` 计划独立需求（PIR）+ 消耗（consumption）/ `MD04` 剩余 PIR、用友「预测订单」、金蝶「销售预测」；Odoo 无 PIR（只有补货规则），故不参考

## 1. 为什么要这一段

现在 MRP 的唯一需求源是「ERP 已审核销售订单的待交行」。备货型（MTS）业务里，销售订单往往在交付前一两周才下来，而采购提前期有 15 天、生产周期有 7 天——**等订单到了再排就必然迟到**。计划员现在的做法是自己在 Excel 里编预测、看着日历手工开工单，系统里完全看不到这部分需求，于是：

- 缺料时才发现「预测里其实要 3000 个纸箱」；
- 落了预测单又和真订单重复买料（没有冲销）。

本段给 MRP 加第二需求源：**预测（FORECAST）**与**独立需求（INDEPENDENT）**，并把「销售订单冲销预测」写成一条确定的算法，让计划员看到的是「净需求来源 = 销售订单 + 未被冲销的预测 + 独立需求」。

## 2. 范围界定（最重要的取舍）

| 对象 | 做什么 | 不做什么 | 理由 |
|------|--------|----------|------|
| 预测行 | `物料 + 需求日 + 数量`，草稿 → 生效 → 作废 | 不做月/周桶、不做版本（版本 1/2/3）、不做消耗模式配置（forward/backward/…） | 中小企业的预测就是「某天大约要多少」；桶化会把「12-25 要 30 件」变成「12 月要 900 件」，净需求没法按交期抵减（M24-E 拆行的意义就没了） |
| 冲销 | **计算时实时冲销，结果不落库** | 不存 `forecast.consumed_qty` | 销售退单、改交期、删除都只需重算；一旦落库，每种反向操作都得写回滚补偿，且两份真值必然漂移 |
| 独立需求 | 与预测同表，`demand_type = INDEPENDENT`，**不参与冲销** | 不做审批流、不做多级会签 | 独立需求（备货、样品、试产）本身就是计划员拍板的，再加审批只会让人绕过去直接在销售订单里造一条假单 |
| 需求日粒度 | 按日（与 M24-E 的 `(物料, 交期)` 行键一致） | 不做「期间需求」 | 同上 |
| 需求主体 | 成品与半成品都可以 | 不做「只允许成品做预测」的校验 | BOM 展开会自然处理：有 BOM 就是自制件需求、无 BOM 按采购件处理（与销售需求同一套规则） |
| ERP | **零改动** | 不往 ERP 写预测单 | 预测是 MES 计划域的数据；ERP 侧对应物是 SAP PIR（MD61），未来若对接只需在 `mrp_demand` 上落 `external_no` |

**「实时冲销不落库」是本段的核心取舍**。落库看着省算力，但会引出三个新状态：冲销记录表、解冲、以及「预测被改小到低于已冲销量」的守卫——而每次 MRP 计算本来就要全量扫一遍需求，多算一次贪婪匹配的成本可以忽略。

## 3. 数据模型（V40）

```sql
CREATE TABLE mrp_demand (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    doc_no VARCHAR(32) NOT NULL,                                  -- FC/IR + 日期 + 3 位流水
    demand_type VARCHAR(20) NOT NULL,                             -- FORECAST / INDEPENDENT
    material_id BIGINT NOT NULL,                                  -- ERP 物料 id（与 BOM/工单同口径）
    demand_date DATE NOT NULL,
    quantity DECIMAL(18,4) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',                  -- DRAFT / ACTIVE / CANCELLED
    version INT NOT NULL DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP, updated_by BIGINT, updated_time TIMESTAMP,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    remark VARCHAR(255),
    external_no VARCHAR(64)                                    -- 预留：SAP PIR 号等外部单号
);
CREATE UNIQUE INDEX uk_mrp_demand_doc_no ON mrp_demand (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_mrp_demand_lookup ON mrp_demand (tenant_id, demand_type, status, demand_date);
```

- 单号规则：`FC`（预测）/ `IR`（独立需求）+ `yyyyMMdd` + `-` + 当日流水（3 位起），生成走 `selectMaxDocNo` 自定义 `@Select`（不带 `deleted = false`，逻辑删除会让当日 max 回退撞唯一索引，AGENTS 记过）。
- **只 `ACTIVE` 进 MRP**：草稿是计划员正在编的，作废是留痕的。
- **`material_id` 存 ERP 物料 id**（= `md_material.erp_material_id`），与 `base_bom`/工单/BOM 展开同一口径（仓库既有约定「业务单据一律引用 erpMaterialId」）；页面选料的 option value 就是 `erpMaterialId`，计算时不需要再换 id，展示的编码/名称/单位从 `md_material` 一次 `in` 回填。

## 4. 冲销算法

### 4.1 输入

- 销售行 `S`：窗口内待交销售订单行（现有 `SalesDemandPort`），按物料分组，组内按 `需求日` 升序（null 排最后）。
- 预测行 `P`：窗口内 `ACTIVE` 的 `FORECAST`，按物料分组、`需求日` 升序。
- 独立需求 `I`：窗口内 `ACTIVE` 的 `INDEPENDENT`，不冲销。

### 4.2 规则

对每个物料独立做贪婪匹配：

```
remaining[i] = P[i].qty
for s in S（按需求日升序）:
    need = s.qty
    candidates = [i | remaining[i] > 0 且 |P[i].dateOhDays - s.date| <= consumeDays]
    排序：日期差升序 → 同日时更早的优先（backward 优先于 forward）
    for i in candidates while need > 0:
        take = min(need, remaining[i])
        remaining[i] -= take; need -= take
    记 consumedQty += (s.qty - need)     // 只做统计
```

- **窗口 `consumeDays`**：配置 `yichen.mes.mrp.forecast-consume-days`，默认 **7**；`0` = 只冲同日。
- **backward 优先**：同一天有两条预测时先冲更早的那条，等于优先消化「已经过去的预测」，避免历史预测在页面上长期挂着；这与 SAP 的「消耗期」语义一致（消耗期本身就是往前看一段）。
- 冲销可以跨多条预测行、也可以一条预测被多张订单合冲（贪婪）。
- **销售行冲销超额不报错**：剩下的销售需求照常进 MRP（本来就要满足）。

### 4.3 结果如何进 MRP

- 剩余预测 `remaining[i]` 与独立需求 `I` 一起，按 `(物料, 需求日)` 与销售行**合并**成同一批 `TopDemand`（同一交期相加），单号分别落 `FC…` / `IR…`，页面「来源订单」列直接可见。
- 同一物料同一天既销售又预测且预测未被冲完（销售超出了预测）：销售行与剩余预测**合并成一行**、数量相加——这正是 M24-A 的「同交期合并」语义，不需要新分支。
- 统计（`MrpResult` 新字段）：
  - `forecastLineCount` / `independentLineCount`：本次进入计算的预测行数 / 独立需求行数；
  - `forecastConsumedQty` / `forecastRemainingQty`：本窗口内被销售冲销的量 / 冲销后进入需求的量（两者之和 = 窗口内生效预测总量，可用作页面自证）。
- **需求日为空**：预测/独立需求的行本身要求 `demand_date NOT NULL`，不存在这个问题；销售行仍可能为 null（ERP 兜底），照现有逻辑（`FENCED` / 单独跳过）。

### 4.4 边界

- 预测日期落在 `[from, to]` 之外：不进本次计算（与销售行同口径）；窗口外的预测**也不能被窗口内的销售订单冲销**（否则会出现「本次没算这行预测，但订单把它的数量吃掉了」的错账）。
- 同物料、同日、一销售一预测：先冲销（销售优先），剩余预测与销售合并。
- `consumeDays` 越界（负数 / > 90）：按参数错误拒绝，不静默取默认（静默会让人以为配置生效了）。

## 5. 契约与接口

| 接口 | 说明 |
|------|------|
| `GET /api/v1/execution/demands` | 列表（`demandType` / `status` / `materialKeyword` / 日期区间 / 分页） |
| `POST /api/v1/execution/demands` | 新建（`demandType` + `materialId` + `demandDate` + `quantity` + `remark`），单号自动生成 |
| `PUT /api/v1/execution/demands/{id}` | 改单（仅 `DRAFT`） |
| `POST /api/v1/execution/demands/{id}/activate` | 生效（`DRAFT → ACTIVE`） |
| `POST /api/v1/execution/demands/{id}/cancel` | 作废（`DRAFT/ACTIVE → CANCELLED`，留痕） |
| `DELETE /api/v1/execution/demands/{id}` | 删除（仅 `DRAFT`，与 ERP 单据同一层次口径） |
| `GET /api/v1/execution/demands/{id}/consumption` | 冲销预览：返回该预测行当前被哪些销售单冲掉多少、剩余多少（实时算） |

MRP 接口 `GET /mrp/sales-demand`、`GET /mrp/net-demand` 的返回**只加字段不改语义**（M24-F/G 已立此规矩）。

权限：**沿用 `exe:workorder`，不新增权限种子**——与 `MrpController` 一致（那里已写明「与净需求同一批计划数据，不新增权限种子」）。需求池与 MRP 是同一角色的相邻工作，再拆一个码只会让「有 MRP 没需求池」的畸形授权变多。

## 6. 实现落点

| 文件 | 改动 |
|------|------|
| `db/migration/V40__mrp_demand.sql` | 新表 + 索引 |
| `execution/entity/MrpDemand.java` | 实体（继承 `BaseEntity`，DDL 逐列对齐） |
| `execution/mapper/MrpDemandMapper.java` | `selectMaxDocNoIncludeDeleted(docNoPrefix)` |
| `execution/dto/MrpDemandRequest.java` / `MrpDemandConsumption.java` | 请求 / 冲销预览 |
| `execution/service/MrpDemandService.java` + `impl` | CRUD、状态机、单号、冲销预览 |
| `execution/service/impl/MrpPlanServiceImpl.java` | `expand()` 里合并本地需求 + 冲销；`MrpResult` 加 4 个统计字段 |
| `execution/controller/MrpDemandController.java` | 6 个接口 + 权限注解 |
| 前端 `views/execution/Demands.vue` + `api/execution.ts` + 路由 | 需求池页 |
| `Mrp.vue` | 统计卡「预测行 / 独立需求行」、「预测已冲销 X」提示条、口径说明 |

**不改**：`SalesDemandPort` 契约、BOM 展开、净需求抵减、落单、ERP 任何模块。

## 7. 前端

**新页 `/execution/demands`（需求池）**：
- 顶部：类型切换（预测 / 独立需求）、状态筛选（默认「生效」）、物料关键字、日期区间；
- 列表列：单号、类型、物料编码/名称、需求日、数量、状态、备注、操作（编辑 / 生效 / 作废 / 删除 / 冲销明细）；
- 新建/编辑弹窗：类型（新建时可选，编辑不可改）、物料（远程搜索 `md_material`）、需求日、数量、备注；
- 「冲销明细」抽屉：只对预测行显示，列出「被 SO… 冲销 X（需求日）」，底部「剩余 Y 进入 MRP」；无冲销显示「暂未被销售订单冲销」。

**MRP 页**：统计卡加「预测行」「独立需求行」，净需求模式加一条黄色提示「预测已被销售订单冲销 X 件（剩余 Y 件进入需求）」，口径 hint 补一句「需求源 = 销售订单 + 未被冲销的预测 + 独立需求」。

## 8. 测试（真实 PG，`MrpForecastDemandTest`，约 11 例）

1. 只有预测：按 `(物料, 日期)` 进需求，`orderNos` 显示 `FC…`；
2. 独立需求不进冲销：销售订单全量照进，独立需求也照进；
3. 同物料同日销售 + 预测：销售优先冲销，剩余预测与销售合并成一行（数量 = 销售 + 剩余）；
4. 窗口内不同日：`|差| <= consumeDays` 才冲，边界（正好 7 天）冲、8 天不冲；
5. `consumeDays = 0`：只冲同日，相邻日不冲；
6. 一条预测被多张销售单合冲（剩 0 后不再出现）；
7. 窗口边界：预测在 `[from, to]` 外时既不进需求也不被冲销；
8. 只 `ACTIVE` 进需求（`DRAFT` / `CANCELLED` 不进）；
9. 统计自证：`forecastConsumedQty + forecastRemainingQty = 窗口内生效预测总量`；
10. 单号：同日两条预测流水递增；逻辑删除后再建不撞唯一索引；
11. 状态机：`ACTIVE` 不能改单（报错文案点名状态）、`CANCELLED` 不能重复作废。

`MrpPlanServiceImpl` 的既有 5 个测试类必须全绿（新增字段默认 0 / 空，不改旧语义）。

## 9. 真机验收

1. 造 3 条预测（同日 2 条 + 7 天后 1 条）+ 1 条独立需求；
2. 造 1 张销售订单（数量落在窗口内）；
3. MRP 净需求：核对剩余预测、独立需求、`forecastConsumedQty` / `forecastRemainingQty` 与手算一致；
4. 需求池页 + MRP 页浏览器回归（新增列、统计卡、提示条、冲销抽屉）。

## 10. 明确不做

- 月/周期间需求、预测版本、消耗模式（forward/backward/…）配置、预测准确率报表；
- 按客户/渠道区分预测（只按物料冲销）；
- 预测自动生成（如移动平均、指数平滑）；
- 把预测写回 ERP；
- 独立需求的审批流。

## 11. 自审

| # | 问题 | 回答 |
|---|------|------|
| Q1 | 冲销为什么不落库？ | 落库要维护「冲销记录 + 解冲 + 预测改小守卫」三套状态，而每次计算本来就要全量扫需求；实时算的另一个好处是销售退单/改交期立刻反映 |
| Q2 | 为什么 backward 优先？ | 同一天多条预测时，先冲更早的，避免历史预测长期挂着；与 SAP「消耗期往前看」语义一致 |
| Q3 | 销售超出预测怎么办？ | 照常进需求（本来就要满足），不做「超额警告」——警告会被当成「预测不准」的噪音 |
| Q4 | 为什么窗口默认 7 天？ | 中小企业订单提前期通常 1–2 周；7 天覆盖最常见的「提前一周下单」，且可配置 |
| Q5 | 为什么单号要 `selectMaxDocNoIncludeDeleted`？ | 逻辑删除让当日 `max` 回退，撞 `uk_mrp_demand_doc_no`（ERP 已踩过多次） |
| Q6 | 为什么 `material_id` 存 ERP 物料 id？ | 仓库既有约定「业务单据一律引用 erpMaterialId」，与 `base_bom`、工单、BOM 展开全程同一口径；页面 option value 直接用 `erpMaterialId`，计算时零转换 |
| Q7 | 同一物料同日预测 + 销售合并成一行会不会丢信息？ | 单号都保留在 `orderNos`（`FC…` + `SO…`），「来源订单」列可点开；M24-A 起同交期合并就是这个口径 |
| Q8 | `DRAFT` 为什么不能改类型？ | 单号前缀（FC/IR）与类型绑定，改了就是另一张单；删了重建更清楚 |
| Q9 | 作废与删除的层次？ | 作废放开到 `DRAFT/ACTIVE`（留痕），删除只放开 `DRAFT`——与 ERP 单据口径一致（AGENTS 记过） |
| Q10 | 需求池列表要不要显示「已冲销」？ | 不加列（避免每行一次匹配）；用「冲销明细」抽屉按需查，MRP 页给聚合数 |
| Q11 | 预测日期在窗口外但离得很近，会不会被漏冲？ | 会被漏冲（设计如此）：只有窗口内的预测参与计算，窗口外的销售也不进；两者口径一致才不会产生错账。页面提示窗口 |
| Q12 | 与 `demandLineCount` / `orderCount` 的关系？ | `demandLineCount` 仍只算销售行（不改旧语义），新增两个字段算本地需求行；`orderCount` 只统计 `SO` 单号，`FC`/`IR` 不进订单数 |
| Q13 | 会不会影响 M24-C 落单？ | 落单读的是 `MrpLine`（净需求行），预测进入需求后只是多几行，落单逻辑不变；`deliveryDate` 仍推需求日 |
| Q14 | 为什么不新增权限码？ | `MrpController` 已明确沿用 `exe:workorder`（同一批计划数据）；需求池是它的邻居页，新拆码会让「有 MRP 没需求池」的授权组合变多 |
| Q15 | 本地 `md_material` 里没有这个物料的名称怎么办？ | 需求行只存 id，展示靠 `md_material` 回填；查不到时编码/名称显示 `#id`，需求照常进 MRP（BOM 展开用的也是 ERP id，不依赖本地名称） |
| Q16 | ERP 不可用时预测还进不进需求？ | 不进。`expand()` 在 `openSalesItems` 返回 null 时直接返回 `erpMissing`——此时库存/在途/销售全未知，只算预测会给出一个必然被推翻的净需求，不如整页明示「需求未知」 |
| Q17 | 冲销预览接口 ERP 不可用怎么办？ | 返回 `erpMissing=true` + 空明细，前端提示「销售数据未知」，不把「查不到」显示成「未被冲销」（否则计划员会以为预测全剩） |

## 12. 交付节奏

1. 本文档确认 → 2. V40 + 实体/Mapper/Service/Controller → 3. `expand()` 合并与冲销 + 统计字段 → 4. 测试 11 例 + 既有 5 类回归 → 5. 前端需求池页 + MRP 页提示 → 6. 真机验收 + 浏览器回归 → 7. 文档同步（本文档 §13、`AGENTS.md`、`docs/progress-log.md` 视情况）→ 8. 提交推送。

ERP 侧**无改动、无迁移、无测试**。

## 13. 验收记录（2026-12-20）

### 13.1 落地清单

| 层 | 文件 | 说明 |
|----|------|------|
| DB | `V40__mrp_demand.sql` | `mrp_demand`（BaseEntity 全列 + `demand_type` / `material_id` / `demand_date` / `quantity` / `external_no`）+ `uk_mrp_demand_doc_no`（不含 `deleted`）+ `idx_mrp_demand_lookup` |
| 实体 | `MrpDemand`、`MrpDemandMapper.selectMaxDocNo(prefix)` | 单号生成走自定义 `@Select`（不带 deleted），逻辑删除后不会重号撞唯一索引 |
| 算法 | `ForecastConsumeCalculator`（纯静态） | `consume(forecasts, sales, consumeDays)` 贪婪匹配；MRP 与预览共用，口径唯一 |
| 配置 | `MrpConsumeSettings` | `yichen.mes.mrp.forecast-consume-days`（默认 7，0–90，越界启动即失败） |
| 服务 | `MrpDemandService(Impl)` | 增删改查 + `activate` / `cancel` + `consumption(id)` 预览；`FORECAST` / `IR` 单号 |
| 接口 | `MrpDemandController` | `/api/v1/execution/demands` 六个端点，权限沿用 `exe:workorder` |
| 计算 | `MrpPlanServiceImpl.expand()` 1.1 段 + `mergeLocalDemand` | 销售与本地需求按 `(物料, 需求日)` 合并，`orderNos` 保留 `SO` / `FC` / `IR` |
| 契约 | `MrpResult` +4 字段 | `forecastLineCount` / `independentLineCount` / `forecastConsumedQty` / `forecastRemainingQty` |
| 前端 | `views/execution/Demands.vue`、`api/execution.ts`、路由、菜单、`Mrp.vue` | 需求池页 + 冲销抽屉；MRP 页两张统计卡与提示条 |

ERP **零改动、零迁移、零测试**。

### 13.2 测试

- 新增 `MrpForecastDemandTest`（12 例）+ `ForecastConsumeCalculatorTest`（7 例）= **19 例**；
- M24 系列回归 `MrpDatedInTransitTest` / `MrpDemandSplitTest` / `MrpLeadTimeOffsetTest` / `MrpNetDemandFlowTest` / `MrpReleaseFlowTest` / `MrpSafetyStockFenceTest` / `MrpSalesDemandFlowTest` / `MaterialSyncTest` 共 **74 例全绿**；
- 真实 PostgreSQL（Testcontainers），跑完只清 `label=org.testcontainers=true` 的容器。

覆盖口径：只有 `ACTIVE` 进需求、独立需求不冲销、窗口边界（差 7 冲 / 差 8 不冲）、一预测被多单合冲、同日多预测更早优先、预测冲光不留空行、统计自证 `consumed + remaining = 总量`、预览与 MRP 同口径、单号递增与逻辑删除后不重号、状态机守卫。

### 13.3 真机验收（`yichen_mes` 库，V40 已迁移）

造数（MAT-002「包装纸箱」，ERP 物料 id `2128703411653185538`）：

| 单号 | 类型 | 需求日 | 数量 | 状态 |
|------|------|--------|------|------|
| `FC20261220-001` | 预测 | 2026-12-23 | 100 | ACTIVE |
| `FC20261220-002` | 预测 | 2026-12-23 | 50 | ACTIVE |
| `IR20261220-001` | 独立需求 | 2026-12-26 | 30 | ACTIVE |
| `SO20261220-003`（ERP） | 销售订单 | 2026-12-23 | 120 | 已审核 |

接口核对（`GET /execution/mrp/net-demand?from=2026-12-20&to=2027-01-10&fenceDays=0`）：

| 指标 | 结果 |
|------|------|
| `forecastLineCount` / `independentLineCount` | 2 / 1 |
| `forecastConsumedQty` / `forecastRemainingQty` | 120 / 30（100+50 全量，冲光 A 剩 B） |
| 2026-12-23 行 | `demandQty=150`（销售 120 + 预测 B 剩余 30），`orderNos=[SO20261220-003, FC20261220-002]` |
| 2026-12-26 行 | `demandQty=30 netQty=30`，`orderNos=[IR20261220-001]` |

冲销预览逐单核对：`FC…-001` 冲 100 剩 0、`FC…-002` 冲 20 剩 30、`IR…-001` 冲 0 剩 30，`consumeDays=7`、`erpMissing=false` —— 与 MRP 聚合数恒等。

### 13.4 浏览器回归（Playwright + 系统 Edge，25/25 通过，无 pageerror / console error / 错误提示）

接口侧 10 条：列表 3 张生效单、单号前缀、物料编码/名称/单位回填、B 被 `SO20261220-003` 冲 20 剩 30、独立需求冲 0、MRP 两个行数字段、冲销 120/剩余 30、12-23 行 150 且来源含 SO+FC、12-26 行 30 且来源 IR、未登录 10002。

页面侧 15 条：菜单「需求池」、默认筛「生效」列出 3 单、类型列「预测/独立需求」、提示条口径、冲销抽屉（单号/物料/窗口 7 天/已冲销 20/剩余 30/来源 `SO20261220-003` 20）、新建弹窗字段与「预测会被销售订单冲销」说明、MRP 统计卡「预测（行）2 / 独立需求（行）1」、提示条「冲销 120 / 剩余 30 进入需求」、口径含「需求源」、买件表 12-23 行需求 150 且来源显示 `SO…`、`FC…`。

截图：`docs/images/m25-demands-drawer.png`（需求池 + 冲销明细抽屉）、`docs/images/m25-mrp.png`（MRP 统计卡与提示条）、`docs/images/m25-demands-create.png`（新建弹窗）。

### 13.5 本轮踩坑

- **`getOrDefault(key, List.of())` 返回不可变列表，后面 `.sort()` 直接抛 `UnsupportedOperationException`**：`ForecastConsumeCalculator` 首版这样写，三个测试同时红。凡是「取不到就给空集合再原地排序/追加」的地方，默认值必须是 `new ArrayList<>()`。
- **MRP 页默认勾「只看缺口」会隐藏净需求为 0 的行**：12-23 行（销售 120 + 预测剩余 30，被库存/在制满足，`netQty=0`）在浏览器断言里查不到，看起来像「合并逻辑没生效」。浏览器回归凡是要断言「已满足行」，先取消该勾选。
- **需求池页提示文案别写「脚本口径」**：首版写了「脚本口径可用「冲销明细」逐单核对」，对用户没有意义，改为「每张预测的冲销来源可点「冲销明细」逐单核对」。
