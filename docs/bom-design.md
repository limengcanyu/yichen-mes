# 制造 BOM 设计（MES 二期 M8-B）

## 1. 背景与定位

MES 现在能做工单、领料、批次追溯，但**领料明细全靠人手工敲**：一张 20 行的工单要照着图纸一条条录组件、算用量。BOM 缺失是当前最挡路的一环。

**决策：BOM 落在 MES，ERP 不做。** 理由：

- ERP（`yichen-erp`）定位是「进销存 + 财务」，`base_material` 只有物料主数据，没有 BOM 概念；BOM 是制造域知识（用量、损耗率、关键件、与工艺路线的绑定），塞进 ERP 会让 ERP 变重；
- 物料仍以 ERP 为唯一权威——BOM 行只存 `component_material_id`（= ERP `base_material.id`），和领料单、批次台账引用同一套 ID，跨系统对账不断链；
- 将来若 ERP 需要 BOM 做采购计划，走开放平台**只读同步**（MES → ERP），不改权威方向。

**本轮范围（M8-B）**：BOM 主数据 CRUD + 版本与发布状态机 + 工单引用 BOM + 「按 BOM 生成领料建议」**人工确认**。不做自动倒冲、不做多级 BOM、不做替代料——这些都留到 BOM 主数据跑起来之后。

**一期按单层实现，但不堵死多级（三条硬约束）**：

1. 发布时**不校验「组件必须是采购件」**——组件自己可以有 ACTIVE BOM，父子关系由 `component_material_id → base_bom.product_material_id` 天然形成，单层升多级不需要改表；
2. 展开算法**一开始就带环检测**（A 用 B、B 用 A 直接拒绝），哪怕只展开一层也顺手写掉，避免将来加递归时才发现数据里有环；
3. 领料建议的返回结构预留 `level` 字段（一期恒为 1），将来递归展开不改接口契约。

## 2. 数据模型

两张表，沿用 `base_` 前缀与 `BaseEntity` 全字段（`id/tenant_id/doc_no/status/version/created_*/updated_*/deleted/remark` 一个不能少，DDL 必须逐列对齐，见踩坑 16）。

### 2.1 `base_bom`（BOM 头）

| 列 | 类型 | 说明 |
|---|---|---|
| `code` | VARCHAR(64) | BOM 编号，与 `route` 一致用业务码 |
| `name` | VARCHAR(128) | 名称，默认取产品名 + 版本 |
| `bom_version` | VARCHAR(32) | 版本号，如 `1.0`（与乐观锁 `version` 严格区分） |
| `product_material_id` | BIGINT | 产出物料（ERP material id） |
| `base_qty` | DECIMAL(18,4) | 基准产出量，默认 1（BOM 常按 100/1000 件配比） |
| `routing_id` | BIGINT | 可选，绑定工艺路线，便于校验"有 BOM 有工艺" |
| `status` | VARCHAR(16) | `DRAFT / ACTIVE / ARCHIVED` |

索引：

- `UNIQUE (tenant_id, code, bom_version) WHERE deleted = FALSE`
- `UNIQUE (tenant_id, product_material_id) WHERE status = 'ACTIVE' AND deleted = FALSE` —— **同一产品只能有一个生效 BOM**，用部分唯一索引在库层兜住，Service 校验只是友好提示
- `INDEX (tenant_id, product_material_id)`

### 2.2 `base_bom_line`（BOM 行）

| 列 | 类型 | 说明 |
|---|---|---|
| `bom_id` | BIGINT | 头 ID |
| `line_no` | INT | 行号，从头 10 起按 10 递增 |
| `component_material_id` | BIGINT | 组件物料（ERP material id） |
| `qty_per` | DECIMAL(18,4) | 单位用量（相对 `base_qty`，必须是"每 1 个基准产出"的用量，避免两套口径） |
| `loss_rate` | DECIMAL(6,4) | 损耗率 0~1，建议领料时 `×(1+loss_rate)` |
| `is_key` | BOOLEAN | 关键件：发料必须扫批次（一期只做标记与页面提示） |
| `unit` | VARCHAR(32) | 冗余单位，来自物料缓存，用于对账核对 |
| `status` | VARCHAR(16) | 跟随头：`DRAFT / ACTIVE / ARCHIVED` |

索引：`UNIQUE (bom_id, component_material_id) WHERE deleted = FALSE`（同一组件不许重复行，用量合并写一行）、`INDEX (bom_id)`。

**为什么行也存 status**：领料建议只允许读 `ACTIVE` 行；头归档后行跟着归档，用行状态过滤比每行 join 头便宜，也和 `wo_material_issue_line` 的写法保持一致（该项目一贯头行同状态）。

## 3. 状态机与校验

```
DRAFT ──发布──> ACTIVE ──归档──> ARCHIVED（终态）
  ↑                 │
  └──复制新版本──────┘（ACTIVE 不可编辑，只能复制出新 DRAFT）
```

规则：

1. `DRAFT` 可改头可改行；`ACTIVE` 只读；`ARCHIVED` 只读且不可再发布；
2. 发布校验：至少 1 行、产品不能出现在自己的组件里（一级自环）、每个组件的 `erpMaterialId` 在 `md_material` 存在且未停用、`qty_per > 0`、`0 ≤ loss_rate < 1`；
3. 发布时若该产品已有 `ACTIVE` BOM → `30029 BOM_ALREADY_ACTIVE`，提示先归档旧版本（不自动归档，避免误伤在产工单）；
4. 已发布 BOM 被工单引用后**不允许删除**（逻辑删除也不行），只能归档；删除只对 `DRAFT` 开放；
5. 复制新版本：复制头行 → `status=DRAFT`、`bom_version` 由用户填（默认在旧版本末位 +1，如 `1.0 → 1.1`）；
6. 组件物料停用（ERP `status != ENABLED`）时，新建/发布拦截，已有 ACTIVE BOM 不追溯（历史工单还要能追溯）。

## 4. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/base/boms` | `base:bom` | 分页列表（`keyword` 匹配 code/name/产品编码、`status`、`productMaterialId`） |
| GET | `/api/v1/base/boms/{id}` | `base:bom` | 详情（头 + 行 + 产品/组件名称单位） |
| POST | `/api/v1/base/boms` | `base:bom` | 新建（头 + 行一次性提交，`items[]`） |
| PUT | `/api/v1/base/boms/{id}` | `base:bom` | 改（仅 DRAFT，整单覆盖行） |
| POST | `/api/v1/base/boms/{id}/publish` | `base:bom` | 发布 DRAFT → ACTIVE |
| POST | `/api/v1/base/boms/{id}/archive` | `base:bom` | 归档 ACTIVE → ARCHIVED |
| POST | `/api/v1/base/boms/{id}/copy` | `base:bom` | 复制为新版本 DRAFT（body 可带 `bomVersion`） |
| DELETE | `/api/v1/base/boms/{id}` | `base:bom` | 删（仅 DRAFT，逻辑删除头行） |
| GET | `/api/v1/execution/orders/{id}/material-suggest` | `exe:material:issue` | 按工单的 BOM 算领料建议行（不落库；路径沿用 `orders` 控制器） |

`material-suggest` 返回结构：`{workOrderId, bomId, bomCode, bomVersion, planQty, baseQty, message, lines:[{lineNo, materialId, materialCode, materialName, unit, qtyPer, lossRate, isKey, suggestQty, onHandQty, shortage, level}]}`。

计算口径（**唯一权威，写在文档里避免前后端各算一套**）：

```
suggestQty = qtyPer × planQty ÷ base_qty × (1 + lossRate)，四舍五入保留 4 位
```

`onHandQty` 取 ERP 库存读接口的原料仓结存，`shortage = suggestQty - onHandQty`（>0 才提示）。库存接口不可用时 `onHandQty=null`、`shortage=null`，**不能阻断建议生成**——领料建议是辅助，ERP 挂了也要能手工开单。

工单没有 BOM 时返回 `bomId=null` + 空行 + `message="该产品未配置生效 BOM"`，前端提示后让人手工录入，不报错。工单引用的 BOM 已归档时同样不给行，`message` 说明已归档——历史工单不因为版本下线而算出过期用量。

库存从哪来：执行域**不能依赖** openapi 模块（openapi 依赖 execution），所以 `execution.stock.MaterialStockPort` 声明端口，`openapi.adapter.ErpMaterialStockAdapter` 实现（`GET /api/v1/open/v1/inventory/stocks`，按 `defaultIssueWarehouseId` 过滤，取第一条）。适配器契约是**任何失败都返回 null**（未启用 / 超时 / 无记录 / 无权限），调用方按"库存未知"处理，绝不把 0 当缺料。

## 5. 工单联动

`wo_order` 增 `bom_id BIGINT`（V16），创建工单时按 `productMaterialId` 自动带出当前 `ACTIVE` BOM 的 id 与版本快照到 `remark` 不必要——只存 `bom_id`，页面展示实时查。

**为什么存 id 而不是版本字符串**：BOM 发布后不可改，id 天然等于"某个确定版本"，不会出现"存了 1.0 但 1.0 被改过"的漂移；换版本时改 `bom_id` 即可，历史工单仍指向旧的（旧 BOM 归档但不删）。

领料单创建仍接收 `items[]` 手输，**不由后端自动替换成 BOM 清单**。前端在「新建领料单」和「编辑」里加「按 BOM 生成明细」按钮，调 `material-suggest` 后填入表格，人可改数量和删行。原因：现场经常少领/分批领，自动锁死反而是障碍；自动倒冲等 M8-D 单独做。

## 6. 前端

新增页面 `/base/bom`「制造 BOM」，挂在「基础建模」下（排工艺路线之后）。页面数 14 → 15。

- 列表：产品、版本、状态 tag、行数、更新时间；筛选 `keyword` + `status`；操作列按状态给「编辑 / 发布 / 归档 / 复制 / 删除」；
- 编辑：头（产品下拉走物料缓存、版本、基准量、可选工艺路线）+ 行表格（组件下拉、用量、损耗率、关键件开关、行号自动、删行）；行表格用 `el-input` 装 ID（踩坑 14），数量损耗率才用数字控件；
- 详情抽屉：只读展示头行 + 用量合计；
- 领料页「按 BOM 生成明细」：调建议接口填表，缺料行标红提示，不改用户已填内容前先确认。

## 7. ERP 侧改动

**本轮 0 改动。** 只读物料、只读库存都是现成接口。

将来（M8-D 之后）若要 ERP 做采购计划，再加 `GET /api/v1/open/v1/base/boms`（MES 推、ERP 存快照），届时单独写设计。

## 8. 权限与迁移

`V16__bom.sql`：

- `base_bom` / `base_bom_line` 建表 + 索引；
- `wo_order` 增 `bom_id`；
- `sys_permission` 新增 id=64（parent 20，name 制造 BOM，code `base:bom`，type MENU，path `/base/bom`，sort 3），`sys_role_permission` 绑 role 1（id 起 70065，接 V15 的 70064）；一律 `WHERE NOT EXISTS` 兜重复执行；
- 先 `select max(id)` 核对真库再定 id（踩坑 9、MES 侧同类事故）。

测试 schema（`src/test/resources/schema.sql`）同步两张表 + `wo_order.bom_id`。

## 9. 测试计划

| 用例类 | 数量 | 覆盖 |
|---|---|---|
| `BomServiceTest` | 7 | 建草稿（头行同存）；发布成功并锁 ACTIVE 唯一（第二次 30029）；行校验四连；两产品成环 30030；ACTIVE 只读与归档后重发；复制新版本；列表关键词与行数 |
| `MaterialSuggestTest`（原计划名 `BomSuggestTest`） | 4 | 建工单自动带出 ACTIVE BOM；`qtyPer×planQty÷baseQty×(1+loss)` 算准（base_qty=100 + 缺口 0.55）；工单无 `bom_id` 按产品回退、产品无 BOM 给提示空行；引用 BOM 已归档给提示 |

实际：MES 84 → **88 个 `@Test` / 16 个测试类**（库存用例用 `@Primary` 端口桩替掉 ERP 适配器，ERP 不参与单测）。

## 10. 验收标准

1. `mvn test` 全绿（88 tests），前端 `npm run build` 通过；
2. 真机：建一个 3 行 BOM（含 1 个关键件、1 行带 5% 损耗）→ 发布 → 同一产品再发布被拒 30029 → 建工单自动带出 `bom_id` → 领料页点「按 BOM 生成明细」得到 3 行且用量与手算一致 → 改数量后正常发料，ERP 库存扣减与领料单一致；
3. 浏览器回归：菜单入口、建 BOM、行增删、发布、ACTIVE 只读、归档、复制、领料建议填充、缺料标红、无 pageerror；
4. AGENTS.md 同步（页面 15、测试 88/16、BOM 条目、下一步改为「BOM 倒冲」）。

## 11. 对标基线

对标基准与完整映射见 `docs/benchmark-alignment.md`（家族级文档）。BOM 这一块的对齐结论：

- **结构对齐**：头 + 行的形态与 SAP `MAST/STKO/STPO`、Odoo `mrp.bom / mrp.bom.line` 一致，字段语义对得上（`base_qty` 对应 SAP 的 base quantity、Odoo 的 `product_qty`；`loss_rate` 对应 SAP 组件报废率）；
- **故意简化**（理由与触发条件已在对照表第 5 节登记）：只做生产用途 BOM（SAP 有生产/工程/成本/销售四种用途）、无生效日期与 ECN、无替代料组、BOM 与工艺路线弱关联；
- **命名纪律**：对外一律用「制造 BOM / production BOM」，不用"配方""料表"等本地叫法，保证顾问和客户能直接对上主流系统的说法。

## 12. 实施顺序（一次一个组件）

1. **M8-B1 主数据**：V16 迁移 + 实体/Mapper/Service/Controller + `BomServiceTest`（6 例）+ 前端 BOM 页 + 浏览器回归；
2. ✅ **M8-B2 工单联动与领料建议**（已完成，见 §15）：`wo_order.bom_id`、工单创建带出、`material-suggest` 接口、领料页按钮 + `MaterialSuggestTest`（4 例）；
3. **M8-C（下一个组件，另起设计）**：BOM 倒冲领料（完工按实际产出自动扣料 + 差异回补），届时才需要 ERP 侧的"倒冲流水"语义确认。

## 13. 风险与取舍

- **只做单层 BOM**：多级 BOM（半成品再展开）会让领料建议变成递归展开 + 中间半成品库存判断，一期收益不值复杂度；单层已覆盖大多数机加工/装配厂。
- **不做替代料**：替代料要配合"发料时选替代"和批次约束，等 BOM 用量跑顺再说。
- **不做生效日期**：版本靠人工发布控制，工厂实际也是"新版发布、旧版归档"的粗粒度节奏；生效日期容易做成半成品功能。
- **BOM 与工艺路线只做弱关联**（`routing_id` 可空、不校验步骤级对应），强绑定需要工序级投入产出定义，属于 M8-C 之后。
- **`base_qty` 口径风险**：现场若按"每 100 件"配比，用量换算必须除 `base_qty`，前后端都只走 `material-suggest` 一处计算，禁止页面自己乘。

## 14. 实现与验收（M8-B1，2026-12-16）

- 迁移 `V16__bom.sql`：`base_bom` + `base_bom_line`（含两个部分唯一索引）+ `wo_order.bom_id` + 权限 `base:bom`（id 64，ADMIN 绑定 70065）
- 后端：`Bom` / `BomLine` 实体、`BomService` / `BomServiceImpl`、`BomController`（`/api/v1/base/boms`），错误码 `30029 BOM_ALREADY_ACTIVE` / `30030 BOM_CYCLE` / `30031 BOM_STATUS_ERROR`
- 环检测：`dfsForCycle` 沿组件自身的 ACTIVE BOM 递归，深度上限 20——一期只展开单层，算法已按通用递归写
- 前端：`src/api/bom.ts` + `src/views/base/Bom.vue`，路由 `/base/bom`，基础建模菜单加「制造 BOM」
- 测试：`BomServiceTest` **7 用例**（草稿头行/发布与 ACTIVE 唯一/行校验四连/两产品成环/ACTIVE 只读与归档后重发/复制版本/列表关键词与行数），MES 全量 **84 个 `@Test`** 全绿
- 真机：V16 迁移成功；curl 建 2 行 BOM（关键件 + 5% 损耗）→ 发布 → 同产品再发布 `30029` → 复制得 `1.1 DRAFT` → 组件填自身 `30030`
- 浏览器：Playwright **19 条断言**全绿（菜单、列表、远程选物料自动带名称/单位、保存、详情、发布、ACTIVE 只读、复制、重复发布提示、归档、草稿筛选、无 pageerror），脚本 `/tmp/pw/browser-m14.cjs`
- 过程中修掉：页面 `await bomApi.*` 未包 `catch`，重复发布被拒时冒 `pageerror: Object`（同 AGENTS 踩坑 15）

## 15. 实现与验收（M8-B2，2026-12-16）

- 实体：`WorkOrder` 补 `bomId`（V16 已建列，之前只缺字段）；`WorkOrderServiceImpl.create` 在 `bomId` 为空且 `productMaterialId` 有值时查 ACTIVE BOM 自动带出
- 建议链路：`MaterialSuggestService` / `Impl`（`/api/v1/execution/orders/{id}/material-suggest`）+ `MaterialSuggest` / `MaterialSuggestLine` DTO；只用 `line.status=ACTIVE` 的行，`level` 恒 1
- 端口适配：`execution.stock.MaterialStockPort`（只按物料查默认领料仓结存，仓库维度暂不暴露）← `openapi.adapter.ErpMaterialStockAdapter`；客户端补 `ErpOpenApiClient.fetchStock` + `ErpStockDto`
- 前端：领料抽屉加「按 BOM 生成明细」按钮 + BOM 版本/缺料数提示 + 「ERP 结存 / 缺口」列（未知显示"库存未知"而不是 0）；不自动灌行，必须人点按钮
- 测试：`MaterialSuggestTest` **4 用例**，MES 全量 **88 个 `@Test` / 16 类** 全绿
- 真机：老工单（`bom_id` 为空）按产品回退命中 `BOM-MES-E2E 1.0`，`MAT-001` 建议 105；在 ERP 原料仓造 100 结存后同一接口返回 `结存 100 / 缺口 5`；新建工单自动带出 `bomId=2133024051227115521`，产品无 BOM 的工单 `bomId=null`
- 浏览器：Playwright **13 条断言**全绿（进入页面、按钮可用、2 行明细、105 建议量、结存缺口、BOM 提示、保存回列表、无 BOM 警告不灌行、无 pageerror），脚本 `/tmp/pw/browser-m15.cjs`
- 环境坑：ERP 开放应用缺 `inventory:read` → 「无权限访问」（补 scope 即好）；ERP Redis 停机导致签名校验 503，且 ERP 进程早于 Redis 启动时需重启才恢复（详见 AGENTS 踩坑 21/22）
