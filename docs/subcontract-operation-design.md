# M118 委外工序：MES 标记 + ERP 委外单开放接口（设计）

> 里程碑：M118（MES 侧）/ 配套 ERP V98
> 目标：让「工序可以包给外协厂做」这件事在 MES 有位置、在 ERP 有单据、两端有锚点。
> 本期只做**标记 + 契约 + 查询**，不发料、不收货、不动成本——那是 M119/M120。

## 0. 结论先行

| 决策 | 内容 | 为什么 |
|---|---|---|
| D1 | 委外标记挂在**工序主数据**（`base_operation`），不下沉到 BOM 行 | 委外是「这道工序谁做」，与「这件成品用哪些料」正交；SAP 用工序控制码 PP01/PP02 表达同一件事 |
| D2 | 供应商**不做镜像表**，工序只存 `supplierId` + `supplierName` 冗余，下拉走 ERP 已有 `/open/v1/base/suppliers` | MES 落库镜像只为「MRP 要算量」的物料；供应商只被引用，落库会多一条同步链路和一份会过期的名字 |
| D3 | 委外单加 `external_no` + `source_type` + `source_ref` 三个映射位，不新建「委外需求」表 | 与请购单 `external_no` 同一惯例；业务键 `(external_no, source_ref)` 让「同一工单同一工序」永远只有一张委外单 |
| D4 | **一张委外单 = 一个工单的一个委外工序**，不是整单一起外协 | 明细形状天然对得上：成品行 = 工单产出物，组件行 = 该工序的领料行（`wo_material_issue_line.operation_task_id` 已存在） |
| D5 | 委外单只 **create + submit**，不自动 approve | 审批归 ERP 权限与 Flowable 流程，跨系统接口不能绕过本系统审批 |
| D6 | 工单工序任务（`wo_operation_task`）**快照**五列 | 工单下达后再改工序主数据，不应影响在制工单的委外归属与单价 |

**本期不做**：委外发料出库、委外收货回写、委外费进工单成本、委外工序的报工替代（M119/M120）；委外工序的质检规则差异（沿用工序 `inspectionRequired`）。

## 1. 对标

| 系统 | 对应概念 |
|---|---|
| SAP PP | 工艺路线工序的 Control key（PP01 自制 / **PP02 委外**），委外工序带外协供应商与加工费；外协 PO 由工序需求触发 |
| Oracle EBS | Routing Operation 的 `Outside Processing` 标记 + Outside Processing 采购单 |
| 用友/金蝶 | 工艺路线工序「委外」属性 + 委外加工单 |
| Odoo | BoM Operation 勾 `Subcontracted`，由 subcontracted MO 生成供应商收货 |

共同点：**委外是工序级属性，最终落成一张以「外协供应商 + 加工费 + 供料清单」为形状的采购类单据**。我们的落点与之一致，只是把单据做成 ERP 既有的 `pur_subcontract`。

## 2. 数据模型

### 2.1 MES `base_operation`（工序，V60）

| 列 | 类型 | 语义 |
|---|---|---|
| `is_outsourced` | `BOOLEAN NOT NULL DEFAULT FALSE` | 是否委外 |
| `subcontract_supplier_id` | `BIGINT` | 外协供应商（ERP `base_supplier.id`，不落镜像） |
| `subcontract_supplier_name` | `VARCHAR(128)` | 冗余名字，仅供列表/详情展示，不作为口径 |
| `subcontract_price` | `DECIMAL(18,4) NOT NULL DEFAULT 0` | 加工费单价（元/件，不含税，与 ERP 全系统口径一致），0 = 未定价 |
| `subcontract_lead_days` | `INTEGER NOT NULL DEFAULT 0` | 外协提前期（天），0 = 不按提前期提示 |

校验（服务层）：`is_outsourced=true` 时**供应商必填**；`subcontract_price < 0` 或 `lead_days < 0` 一律 `10001`；`is_outsourced=false` 时四列一律清零（避免「取消委外后残留单价」让 M119 误判）。

### 2.2 MES `wo_operation_task`（工单工序任务，V60 同批）

同样五列（命名一致），含义是**下达那一刻的快照**：

- 下达时按 `operationId` 从 `base_operation` 复制；主数据后来改了不影响在制工单；
- 手工调整只允许在工单 DRAFT 状态（与工单其它字段一致），已下达后只读；
- 委外任务**仍要建**，只是执行主体是外协厂——不改变现有「任务 = 工序实例」的模型，报工/完工在 M120 由委外收货驱动。

### 2.3 ERP `pur_subcontract`（V98）

| 列 | 类型 | 语义 |
|---|---|---|
| `external_no` | `VARCHAR(64)` | 外部单号 = MES 工单号（`WO202612290001`） |
| `source_type` | `VARCHAR(32)` | 来源类型，本期只 `MES_WO` |
| `source_ref` | `VARCHAR(64)` | 来源定位 = 工序序号（`030`），与 `external_no` 组成业务键 |

索引：`CREATE INDEX idx_pur_subcontract_external ON pur_subcontract (tenant_id, external_no, source_ref)`。
不做唯一索引——与请购单 `external_no` 一致（逻辑删除会让唯一索引挡住重建，ERP 坑 17 同款），业务键查重在服务层做。

## 3. 接口契约（ERP 开放平台）

### 3.1 建单（本期实现，MES 在 M119 才调）

`POST /api/v1/open/v1/purchase/subcontracts`，scope `purchase:write`

```json
{
  "idempotencyKey": "WO202612290001-030-v1",
  "externalNo": "WO202612290001",
  "sourceType": "MES_WO",
  "sourceRef": "030",
  "supplierId": "2132...",
  "warehouseId": "2100...",
  "subcontractDate": "2026-12-29",
  "remark": "MES 委外工序 030 热处理",
  "items": [
    { "materialId": "2137...", "quantity": 60, "unitPrice": 12.5,
      "components": [ { "materialId": "2128...", "qtyPerUnit": 1 } ] }
  ]
}
```

返回：

```json
{ "bizNo": "SC202612-009", "externalNo": "WO202612290001", "sourceRef": "030",
  "status": "SUBMITTED", "lineCount": 1, "totalProcessingAmount": 750.00, "idempotent": false }
```

`status`：建完立即提交。**没配审批规则时是「提交即通过」→ `APPROVED`**（M60 既有语义，`submit` 里 `started=false` 直接 `markApproved`），配了规则才停在 `SUBMITTED`。两者都算已提交，客户端不要硬判 `SUBMITTED`。

规则：

1. `idempotencyKey` 必填（`^[A-Za-z0-9_.:-]{4,128}$`），与既有写接口同一套 `sys_open_idempotency` 语义：命中 SUCCESS 回缓存、同键不同内容 `40001`、处理中 `40002`。
2. **业务键查重**：`(external_no, source_ref)` 已存在一张未删除的委外单 → 直接返回该单（`idempotent=true`），不新建。这条挡的是「MES 换了幂等键重推同一工序」。
3. 校验：供应商存在且启用、仓库存在、成品物料存在、`quantity > 0`、`unitPrice >= 0`、组件 `qtyPerUnit > 0`、明细行物料不重复。
4. 建单后**立即 submit**（与请购 `SUB-` 直接进审批一致），不 approve。
5. 幂等记录与委外单同事务，失败整单回滚。

### 3.2 状态查询（本期实现）

`GET /api/v1/open/v1/purchase/subcontracts?externalNos=WO202612290001`，scope `purchase:read`

按 `external_no` 批量（≤20 个）返回每张单的头 + 行：

```json
[{ "externalNo": "WO202612290001", "sourceRef": "030", "bizNo": "SC202612-009",
   "status": "APPROVED", "supplierId": "...", "subcontractDate": "2026-12-29",
   "items": [ { "lineNo": 1, "materialId": "...", "quantity": 60,
                "unitPrice": 12.5, "receivedQty": 0 } ] }]
```

用途：M119 下发前查「这张单是不是已经建过」，M120 查「收了多少」——同一接口两用，不再单独开「收货量」端点。

### 3.3 供应商简表（已存在，不新增）

`GET /open/v1/base/suppliers?pageNum&pageSize&keyword`，scope `base:read`。MES 工序页的下拉用它。

## 4. MES 侧改动

- 实体 `Operation` / `OperationTask` 各加五字段；`OperationService.save/update` 做上述校验与「取消委外清零」。
- 工序维护页 `views/base/Operation.vue`：表单加「委外加工」开关 + 供应商下拉（远程搜索走 ERP）+ 加工费单价 + 外协提前期；列表「工位类型」列后加一列「委外」（显示 `供应商名 · ¥12.5/件`，未委外显示 `—`）。
- 工单工序任务下发处复制五列（`WorkOrderService` 或工序任务生成处，与 `stdMinutes`/`laborRate` 同批复制）。
- `ErpOpenApiClient` 加 `fetchSuppliers(keyword)`（只读，失败降级为空列表 + 页面提示，不阻塞工序保存）。
- 工单详情工序列表：委外任务在序号后打「委外」标签，供应商与单价进 tooltip。

**不做**：工单页「生成委外单」按钮（M119）、委外任务报工入口（M120）。

## 5. 测试计划

ERP `OpenApiSubcontractTest`（Testcontainers + 真 PG18）：

| 用例 | 断言 |
|---|---|
| T1 建单成功 | 返回 `SC…` 单号、状态 ∈ {SUBMITTED, APPROVED}（不得停在 DRAFT）、`totalProcessingAmount = 60 × 12.5 = 750` |
| T2 幂等键重放 | 同键同体第二次 → `idempotent=true`、单号相同、库里只有 1 张 |
| T3 同键不同体 | 改 `quantity` 再发 → `40001` |
| T4 业务键查重 | 换幂等键、同 `external_no+source_ref` → `idempotent=true`、不新建 |
| T5 同一工单不同工序 | 两道工序 → 两张单（业务键含工序序号） |
| T6 供应商不存在 | `10001` 且不建单（`base_supplier` 无启停列，「已停用」在本项目不可表达，不设该用例） |
| T7 数量 0 / 负 | `10001` |
| T8 明细物料重复 | `10001`（文案含「同一物料」） |
| T9 组件 qtyPerUnit ≤ 0 | `10001` |
| T10 映射位必填 | 缺 externalNo / 缺 sourceRef / sourceType 非 MES_WO → 一律 `10001` |
| T11 状态查询 | 按 externalNos 返回头行，`receivedQty=0`，未知 externalNo 只省略不报错 |
| T12 查询守卫 | 空列表 / 超 20 个 → `10001` |
| T13 映射位落库 | 库里 `external_no/source_type/source_ref` 三列对得上 |

MES `OperationOutsourceTest`（8 例）：默认不委外、勾委外缺供应商拦、单价负数拦、提前期负数拦、取消委外清零四列、保存回读、工单下达快照复制、主数据改动不影响已下达任务。

反向验证（必须实红）：

- A：去掉业务键查重 → T4 红（新建了第二张）；
- B：去掉 `is_outsourced=false` 清零 → MES「取消委外清零」红；
- C：委外任务快照去掉复制 → MES「快照复制」红；
- D：`submit` 改成只建草稿 → T1 的状态断言红。

## 6. 验收（真机）

1. ERP 打 jar 重启 → `now at version v98`；MES 重启 → `v60`。
2. curl 建一张委外单（用真机供应商/物料/仓库），核对 `SC` 单号、`SUBMITTED`、`totalProcessingAmount`；重放同键 → `idempotent=true`。
3. 换键同业务键 → 仍 `idempotent=true` 且单号不变。
4. 状态查询返回头行；`receivedQty=0`。
5. MES 工序页把 030 工序勾委外、选供应商、填 12.5 / 3 天 → 保存 → 列表显示「xx厂 · ¥12.5/件」；取消委外 → 四列清零、列表显示 `—`。
6. 建一张工单下达 → 库里 `wo_operation_task` 五列与工序一致；改工序主数据单价 → 已下达任务不变。

## 7. 后续（不在本期）

- M119：工单下达/手动触发 → 委外单（本期接口）+ 委外发料（复用 `/inventory/outbound` 的 `SUB_ISSUE` 语义）+ 幂等表 `wo_subcontract_push`。
- M120：委外收货回写任务完工、工单进度、委外费进成本分项。
