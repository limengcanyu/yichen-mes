# 领料发料单设计（M7-B：物料消耗 → ERP 出库回写）

> 状态：已实现（2026-12-15，V12）；实现与联调记录见 `docs/erp-integration.md` 第 9 章
> 关联：`docs/erp-integration.md` §8（完工入库已上线）、`docs/state-machine.md`、`docs/domain-model.md`
> 目标：补齐 MES 执行域缺失的「物料消耗」单据，并把发料结果通过 Outbox 推送到 ERP `inventory/outbound`。

---

## 1. 为什么需要这张单

当前缺口有两个：

1. **业务缺口**：工单能开工、报工、完工，但没有任何「领了多少料」的记录。批次台账有 `consume` 接口，却没有单据去触发它，现场只能手工调批次。
2. **集成缺口**：ERP V16 的 `POST /api/v1/open/v1/inventory/outbound` 已经可用，MES 侧没有业务来源可以推——完工入库只解决成品进，原料出还是空的。

所以这张单同时承担两个职责：**记录实际用料（含批次）** + **触发 ERP 原料仓出库**。

## 2. 范围

**本期做**
- 领料单头 + 行（手工录入行，按工单归属）
- 发料确认：扣减批次、写谱系边、写 Outbox
- 前端列表页 + 新建抽屉 + 发料确认
- ERP 出库回写（按行推送，行级幂等）

**本期不做**
- BOM 驱动自动带出需求行（MES 还没有 BOM，等物料缓存表落地后做）
- 超领审批流（先硬校验累计不超需求，审批二期）
- 退料/冲销（`REVERSED` 状态本期不启用，先留状态位）
- 与 PDA 扫码领料联动（PDA 下一期接）

## 3. 领域模型

### 3.1 单据头 `wo_material_issue`

| 字段 | 类型 | 说明 |
|---|---|---|
| id / tenant_id / version / deleted / 审计四件套 | 同 BaseEntity | 必填列 |
| doc_no | VARCHAR(32) | `MR` + yyyyMMdd + 4 位序号（MR=Material Requisition） |
| work_order_id | BIGINT | 必填，领料必须挂在工单上 |
| work_order_doc_no | VARCHAR(32) | 冗余，列表展示与 ERP 备注用 |
| issue_time | TIMESTAMP | 发料确认时间 |
| issued_by | BIGINT | 发料人 |
| status | VARCHAR(16) | DRAFT / ISSUED / CANCELED |

### 3.2 单据行 `wo_material_issue_line`

| 字段 | 类型 | 说明 |
|---|---|---|
| id / tenant_id / version / deleted / 审计 | 同 BaseEntity | |
| issue_id | BIGINT | 头 ID |
| line_no | INT | 行号，行内唯一 |
| material_id | BIGINT | 引用 ERP 物料 ID |
| material_code | VARCHAR(64) | 冗余，批次号与展示需要 |
| required_qty | DECIMAL(18,4) | 需求量（手工填，BOM 落地后由 BOM 带出） |
| issue_qty | DECIMAL(18,4) | 实发量，> 0 |
| batch_id / batch_no | BIGINT / VARCHAR(64) | 可空；batch_no 由发料确认时从批次台账回填，供展示与 ERP 备注 |
| operation_task_id | BIGINT | 可空，领料归属到具体工序 |
| status | VARCHAR(16) | 跟随头，冗余便于行级排查 |

### 3.3 状态机（并入 `States`）

```
MATERIAL_ISSUE:
  DRAFT    → ISSUED, CANCELED
  ISSUED   → （本期终态）
  CANCELED → （终态）
```

`ISSUED` 不可改、不可删，与既有单据（采购/工单）的"确认后只读"约定一致。

## 4. 业务规则

1. **归属校验**：工单必须存在且未 `CANCELED`；行必须属于该工单的物料（本期不校验 BOM，只校验物料存在）。
2. **数量校验**：`issue_qty > 0`；同一张单内同物料多行合计不超 `required_qty` 合计；对同一工单，所有 `ISSUED` 单据的该物料累计发放量不超需求量（超领报 30026）。
3. **批次校验**：填了 `batch_id` 就必须 `batch.materialId == line.materialId`（否则 30027），且批次状态为 `AVAILABLE`/`LOCKED`，扣减走 `BatchService.consume`，数量不足由它抛 30014。
4. **事务边界**：发料确认 = 状态迁移 + 逐行 `consume` + 写 Outbox，全部在同一本地事务；任一行失败整单回滚（不会出现"扣了批次但没写事件"）。
5. **幂等**：同一张单重复调用 `issue`，状态机守卫直接报 30025，不会二次扣减。
6. **无批次物料**：`batch_id` 为空时只校验数量并写事件，不碰批次台账——避免给所有物料强加批次管理。

## 5. 与 ERP 的回写契约

Outbox 主题 `MATERIAL_ISSUED`，载荷：

```json
{
  "issueDocNo": "MR202612150001",
  "workOrderDocNo": "WO202612150001",
  "lines": [
    { "lineNo": 1, "materialId": 2132780654155288578, "quantity": 12.5, "batchNo": "STEEL-20261201-001" }
  ]
}
```

投递规则：

| 项 | 取值 |
|---|---|
| 目标接口 | `POST /api/v1/open/v1/inventory/outbound` |
| 仓库 | 配置 `yichen.mes.erp.default-issue-warehouse-id`（原料仓，与成品仓分开） |
| 幂等键 | `MR:<docNo>:<lineNo>`（每行一个，重复投递只命中幂等） |
| externalNo | 领料单号 `MR...` |
| 部分成功 | 逐行推送，已成功的行重试时被 ERP 幂等拦下，最终一致；只要有一行失败，整条事件标 `FAILED` 重试 |
| 成本 | 出库不传 `price`（ERP 出库按移动加权成本，忽略该字段） |

不改 ERP 代码——`externalNo` 已在上一轮落到 `inv_transaction.biz_no`，领料单号可直接反查。

## 6. 接口清单

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/execution/issues` | `exe:material:issue` | 分页 + 工单号/状态/日期筛选 |
| GET | `/api/v1/execution/issues/{id}` | 同上 | 详情（含行） |
| POST | `/api/v1/execution/issues` | 同上 | 创建草稿（头 + 行一起提交） |
| PUT | `/api/v1/execution/issues/{id}` | 同上 | 编辑（仅 DRAFT，整单覆盖行） |
| POST | `/api/v1/execution/issues/{id}/issue` | 同上 | 发料确认 → ISSUED |
| POST | `/api/v1/execution/issues/{id}/cancel` | 同上 | 取消（仅 DRAFT） |

新增错误码：`30025 领料单状态不允许该操作`、`30026 累计发料超出需求量`、`30027 批次与物料不匹配`。

## 7. 前端

新增 `views/execution/MaterialIssue.vue` + `api/issue.ts`，菜单挂「生产执行 → 领料发料」，权限码 `exe:material:issue`（V2 里 `exe:manage` 下加子菜单）。

页面沿用现有外壳：列表（单号/工单号/状态/发料时间/行数）、新建抽屉（选工单 → 加行：物料、需求量、实发量、批次）、行内「发料」「取消」。发料按钮走 `runLocked` 防重。

## 8. 表结构（V12 草案）

```sql
CREATE TABLE wo_material_issue (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    work_order_id BIGINT NOT NULL, work_order_doc_no VARCHAR(32),
    issue_time TIMESTAMP, issued_by BIGINT,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500), status VARCHAR(16) DEFAULT 'DRAFT'
);
CREATE UNIQUE INDEX uk_wo_material_issue_doc_no ON wo_material_issue (tenant_id, doc_no) WHERE deleted = FALSE;

CREATE TABLE wo_material_issue_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32), version INT DEFAULT 0,
    issue_id BIGINT NOT NULL, line_no INT NOT NULL,
    material_id BIGINT NOT NULL, material_code VARCHAR(64),
    required_qty DECIMAL(18,4), issue_qty DECIMAL(18,4) NOT NULL,
    batch_id BIGINT, batch_no VARCHAR(64), operation_task_id BIGINT,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500), status VARCHAR(16) DEFAULT 'DRAFT'
);
CREATE INDEX idx_issue_line_header ON wo_material_issue_line (issue_id);
```

同步 `src/test/resources/schema.sql`（两张表 + 权限种子）。

## 9. 测试计划

**后端（新增 `MaterialIssueFlowTest`）**
1. 创建草稿 → 行落库、单号 `MR+日期+0001`
2. 发料确认：批次 `remainingQty` 扣减、谱系边写入、`Outbox(MATERIAL_ISSUED)` 生成
3. 重复发料被状态机拒绝（30025），批次不再扣减
4. 行数量超需求量 → 30026，整单回滚（头仍是 DRAFT、批次未动）
5. 批次与物料不匹配 → 30027
6. 无批次行：只写事件，批次台账不变
7. 跨租户：租户 2 看不到租户 1 的单据

**投递（扩展 `OutboxDispatchTest`）**
8. `MATERIAL_ISSUED` 两行 → 桩收到两次 `/inventory/outbound`，幂等键 `MR:***:1 / :2`
9. 第一行 200、第二行 500 → 事件 FAILED；重试时第一行命中幂等（`idempotent=true`）、第二行成功 → SENT

**真实联调**
10. ERP 原料仓初始 100 → MES 发料 12.5 → ERP 结存 87.5，流水 `biz_type=MES_ISSUE`、`biz_no=MR...`
11. 重投事件 → 结存不变

**前端**
12. 新建/编辑/发料/取消四条路径 + 双击只发一次请求 + 窄屏无溢出

## 10. 验收标准

- `mvn test` 全绿（当前 51 + 预计 10 左右新增）
- `npm run build` 通过
- 真实联调：MES 发料 → ERP 原料仓结存下降、流水可按 `MR` 单号查到、重投不重复扣减
- 状态机文档与 `States.java` 同步

## 11. 风险

| 风险 | 处理 |
|---|---|
| 无线程安全的单号生成（`count+1` 并发重号） | 沿用现状，V9 已有 (tenant_id, doc_no) 唯一索引兜底，冲突报错重试；二期换 Redis 自增 |
| 手工录入易错（无 BOM 校验） | 本期靠 `required_qty` 与累计发放校验兜底，BOM 落地后改为 BOM 带出 |
| 出库价格缺失导致 ERP 成本不准 | 出库按 ERP 移动加权成本，不依赖 MES 传价；成本准确度取决于入库价，属 ERP 侧口径 |
