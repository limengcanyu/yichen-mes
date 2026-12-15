# MES 物料主数据缓存与拉取（M7-C）

> 状态：已实现（V13 迁移 + 68 个测试 + 真机联调通过）
> 关联：`docs/erp-integration.md` 第 3 章（主数据单向断层）、ERP `OpenApiController#materials`

## 1. 问题

MES 的领料发料、后续 BOM、报工物料消耗都需要物料主数据，但 MES 目前**没有物料表**：

- 领料页让用户手填 19 位 ERP 物料 ID，现场不可能用；
- 累计需求校验只能靠人工填 `requiredQty`，无法按 BOM 或库存口径校验；
- 物料编码/名称/规格/单位这些展示信息全靠人工记。

ERP 侧已有只读接口 `GET /api/v1/open/v1/base/materials`（scope `base:read`，支持 `keyword`、`updatedTimeAfter` 增量与分页），MES 从未消费。

## 2. 目标与非目标

**目标**

1. MES 落一张物料缓存表，从 ERP 增量拉取，页面可按编码/名称/规格搜索；
2. 领料页物料列改成远程搜索下拉（value 用 ERP 物料 ID），保留手填兜底；
3. 定时增量同步 + 手动同步入口，同步失败不影响 MES 主业务。

**非目标**

- 不做双向同步（MES 不创建/修改物料，主数据唯一权威在 ERP）；
- 不做 BOM（下一步单独做，届时引用本表的 `erp_material_id`）；
- 不做客户/供应商/仓库缓存（同一套机制，需要时照抄）。

## 3. ERP 侧契约

```
GET /api/v1/open/v1/base/materials?pageNum=1&pageSize=200&keyword=&updatedTimeAfter=2026-12-15T00:00:00
Headers: X-App-Key / X-Timestamp(ms) / X-Nonce / X-Signature
签名串: GET\n/api/v1/open/v1/base/materials\n<canonicalQuery>\n<ts>\n<nonce>\nSHA256("")
响应: {code:0, data:{records:[...], total, pageNum, pageSize}}
```

`records[]` 元素（ERP `BaseMaterial`）：

| 字段 | 类型 | 说明 |
|---|---|---|
| id | Long（ERP 以字符串下发） | 物料主键，MES 只读引用 |
| code / name / category / unit / spec | String | 主数据 |
| purchasePrice / salePrice | BigDecimal | 价格 |
| updatedTime | LocalDateTime | 增量水位依据 |
| deleted | Boolean | ERP 逻辑删除 |

注意两点：

1. ERP 全局把 `Long` 序列化为字符串（雪花 ID 防丢精度），所以 `total`、`id` 都可能是字符串，MES 解析必须用 `JsonNode.asLong()`，不能强转。
2. `pageSize` 上限由 ERP 限制 200，超出会被截断，MES 固定用 200。

## 4. 表设计（V13）

`md_material`（业务表，带 `tenant_id`，遵循 BaseEntity 全列）：

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | MES 本地雪花 ID |
| tenant_id | BIGINT | 租户 |
| erp_material_id | BIGINT NOT NULL | ERP 物料主键，业务唯一键 |
| code / name / category / unit / spec | VARCHAR | 主数据快照 |
| purchase_price / sale_price | DECIMAL(18,4) | 价格快照 |
| erp_updated_time | TIMESTAMP | ERP 侧更新时间，增量水位 |
| sync_time | TIMESTAMP | 本次落库时间 |
| version / created_* / updated_* / deleted | - | BaseEntity 标准列 |

索引：`UNIQUE (tenant_id, erp_material_id) WHERE deleted = FALSE`；`(tenant_id, code)` 普通索引用于搜索。

## 5. 同步算法

1. 取本地水位：`MAX(erp_updated_time)`，为空表示全量首拉；
2. 从 `pageNum=1` 开始按 200 条翻页，携带 `updatedTimeAfter=<水位>`；
3. 逐条按 `erp_material_id` upsert：命中则更新快照与 `erp_updated_time`，未命中则插入；
4. 一页一个事务，页内失败整页回滚并中止本次同步（水位不前移，下次重试）；
5. `records.size() < pageSize` 或累计条数 ≥ `total` 时结束；
6. 结果以 `{fetched, inserted, updated, watermark, durationMs}` 返回并写入内存状态，供 `/sync/status` 查看（重启清空，不做同步日志表）。

**触发**

- 定时：`@Scheduled(fixedDelayString = yichen.mes.erp.material-sync-interval-ms)`，默认 10 分钟，初始延迟 20s，`yichen.mes.erp.enabled=false` 时直接跳过；
- 手动：`POST /api/v1/base/materials/sync`，返回同样的统计结构，便于首次部署后立刻拉一次。

**失败处理**：同步异常只记 `WARN` 日志 + 内存状态，不抛到调用方以外的地方（手动触发会返回错误信息）。物料缓存缺失时领料页提示"请先同步物料"，不允许静默用空值继续。

## 6. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/base/materials?keyword=&pageNum=&pageSize=` | 分页搜索，`keyword` 匹配 code/name/spec |
| POST | `/api/v1/base/materials/sync` | 手动增量同步 |
| GET | `/api/v1/base/materials/sync/status` | 上次同步结果与水位 |

## 7. 前端

- 新增 `src/api/material.ts`；
- 领料页工具栏加「同步物料」按钮（loading + 结果提示：新增/更新条数）；
- 领料行物料列改成 `el-select`（`filterable` + `remote`，300ms 防抖，选项显示 `编码 名称（规格）`，value 为 `erpMaterialId`），选中后自动回填 `materialCode`；
- 缓存为空时下拉显示"物料缓存为空，请先点上方『同步物料』"。

## 8. 测试与验收

**单测（`MaterialSyncTest`，H2 + 本地 HttpServer 桩）**

1. 首次全量：桩返回 2 条（id 用字符串），落库 2 条，字段逐项断言；
2. 增量：第二次同步请求必须带 `updatedTimeAfter`，且同名物料 `name` 被更新、条数不变；
3. 分页：`total=3 / pageSize=2` 拉两页合并为 3 条；
4. 未启用 ERP 时手动同步直接返回 skipped，不发请求；
5. 重复同步幂等：连续两次全量，条数不变。

**真机验收**

1. 给 ERP 开放应用补 `base:read` scope；
2. MES 起在 18081，`yichen.mes.erp.enabled=true` + 凭据，手动 POST `/api/v1/base/materials/sync`，核对与 ERP `base_material` 条数一致；
3. 浏览器回归：领料页搜索物料 → 选中 → 保存 → 详情显示物料编码；再跑一遍 M7-B 全流程断言。

## 9. 实现与验收记录（2026-12-15）

**落地位置**

| 关注点 | 位置 |
|---|---|
| 表与索引 | `V13__material_cache.sql`（含 BaseEntity 全列，少一列 SQL 直接报列不存在） |
| 实体/仓储/查询 | `yichen-mes-base`：`Material`、`MaterialMapper`、`MaterialService#search` |
| 查询接口 | `MaterialController` `GET /api/v1/base/materials` |
| ERP 拉取 | `ErpOpenApiClient#fetchMaterials`（新增带签名的 GET，canonical query 与 ERP 过滤器同算法） |
| 同步算法 | `openapi/masterdata/MaterialSyncService` |
| 定时触发 | `MaterialSyncScheduler`（默认 10 分钟，ERP 关闭即返回） |
| 手动触发/状态 | `MasterDataSyncController` `POST /sync`、`GET /sync/status` |
| 前端 | `src/api/material.ts` + 领料页物料列改远程搜索下拉、工具栏「同步物料」 |

**真机证据**

- ERP 开放应用 `ak_0145…` 补上 `base:read` scope（原只有 `inventory:write`），PSQL 更新 `sys_open_app.scopes`
- MES 启动 20 秒后定时同步自动跑通：ERP `base_material` 现存 10 条（13 条已逻辑删除被接口过滤），MES `md_material` 正好 10 条
- 手动 `POST /api/v1/base/materials/sync` → `fetched=1, updated=1`（增量命中水位之上的那条改动），`watermark=2026-12-15T18:11:47.75914`
- 关键字 `mes-e2e`（小写）命中 `MES-E2E-001`，确认 `LOWER()` 改造生效
- 浏览器回归 26 条断言全绿：物料下拉搜到 `MES-E2E-001 MES完工成品（E2E）`、选中后自动回填物料编码、保存→详情→发料→状态流转，且发料后 ERP 生成 `biz_no=MR202612150008`、`quantity=-3` 的 `MES_ISSUE` 流水

**顺带修掉的问题**

- `md_material` 漏 `doc_no/status` 两列 → 继承 `BaseEntity` 的实体必须逐列对照 DDL（H2 测试直接报 `Column "DOC_NO" not found`）
- 测试库清理不能用逻辑删除：会把已删行重复置 `deleted=true` 撞唯一索引，改用 `JdbcTemplate` 物理删除
- PostgreSQL `LIKE` 区分大小写，页面搜 `mes` 查不到 `MES-E2E-001`，查询改 `LOWER(col) LIKE LOWER(?)`
