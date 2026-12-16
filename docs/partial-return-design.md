# M7-D 补全：部分退料（按行退）设计

> 对标：SAP 262 退料（带 261 原凭证参考）、Oracle EBS「Return to Inventory」、用友/金蝶「退料单（按领料单行退）」、Odoo「Return from Production」。
> 目标：把 M7-D 只支持「整单红冲」补成现场能用的「按行部分退」。

## 1. 为什么现在做

M7-D 的红冲是整单反向：领 100、用 80、剩 20 想退，只能整单红冲 100 再重新领 80。
现场不会这么记账——多一次出库、多一条谱系、ERP 库存抖动两次。BOM、齐套、倒冲落地后，
领料单已经是准单据，退料必须能按行、按数量做。

## 2. 口径

| 项 | 口径 |
|----|------|
| 可退对象 | 状态 `ISSUED` 的领料单，且**未做过整单红冲** |
| 可退数量 | 行 `issueQty − returnedQty`，正数才可退；`returnedQty` 是新增列，累计退料量的唯一事实 |
| 行状态 | `ISSUED` → 部分退记 `PARTIAL_RETURNED`，退满记 `RETURNED`（单头保持 `ISSUED`，不自动变红冲） |
| 与整单红冲的关系 | **互斥**：单据只要有过任何退料记录，`reverse` 一律 30035 拒绝，避免重复回补 |
| 批次 | 按行回补原批次（`restoreForIssue`，写 `RETURN` 谱系边）；行无批次（不做批次管理）则只记数量 |
| ERP | 推 `MATERIAL_RETURNED`（入库），幂等键 `MR:<退料单号>:<行号>:RET`，price 留空沿用结存成本 |
| 单号 | `RT<yyyyMMdd><4位>`，与 `MR`（手工领料）/`MB`（倒冲）区分 |

## 3. 数据模型（V19）

```sql
ALTER TABLE wo_material_issue_line ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) DEFAULT 0;

CREATE TABLE wo_material_return (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    work_order_id BIGINT NOT NULL, work_order_doc_no VARCHAR(32),
    issue_id BIGINT NOT NULL, issue_doc_no VARCHAR(32),
    return_time TIMESTAMP, returned_by BIGINT,
    version INT DEFAULT 0, created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    status VARCHAR(16) DEFAULT 'RETURNED'
);

CREATE TABLE wo_material_return_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    return_id BIGINT NOT NULL, line_no INT NOT NULL, issue_line_id BIGINT NOT NULL,
    material_id BIGINT, material_code VARCHAR(64), batch_id BIGINT, batch_no VARCHAR(64),
    qty DECIMAL(18,4) NOT NULL,
    version INT DEFAULT 0, created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE INDEX idx_return_line_return ON wo_material_return_line(return_id) WHERE deleted = FALSE;
```

不引入 DRAFT→审核：退料是「实物已经回到库房」的既成事实，一次过账最贴近现场；审核流留给未来大额退料管控。

## 4. 流程

```
POST /execution/issues/{id}/returns { lines:[{issueLineId, qty, remark}] }
  ├─ 校验：单据 ISSUED、行属于本单、qty>0 且 ≤ issueQty − returnedQty
  ├─ 建 RT 单头 + 行（lineNo 递增）
  ├─ 逐行 restoreForIssue（回补批次 + RETURN 谱系），回填 batchNo
  ├─ 更新领料行 returnedQty / 行状态
  └─ 写 Outbox MATERIAL_RETURNED（issueDocNo=RT 单号，lineNo=退料行号）
```

全流程同一事务：任一行失败（批次已被动过、超退）整单回滚，不留半截退料。

## 5. 错误码

| 码 | 含义 |
|----|------|
| 30034 `MATERIAL_RETURN_EXCEEDED` | 退料数量超出可退量（含行不属本单、行未发放） |
| 30035 `MATERIAL_RETURN_CONFLICT` | 该领料单已有退料记录，不能再整单红冲 |

## 6. 接口与前端

- `POST /api/v1/execution/issues/{id}/returns` — 提交退料
- `GET /api/v1/execution/returns?pageNum&pageSize&keyword` — 退料单列表
- `GET /api/v1/execution/returns/{id}` — 退料单详情
- `GET /api/v1/execution/issues/{id}/returns` — 该领料单的退料记录（详情抽屉用）
- 领料详情抽屉：行加「已退」列 + `ISSUED` 且可退时「退料」按钮 → 小对话框填数量 → 提交后刷新详情与退料记录表
- 「红冲」按钮在已有退料时提示 30035（不做前端预判，避免状态不同步）

## 7. 测试计划（新增 `MaterialReturnTest`，5 例）

1. **部分退**：领 8、退 3 → `RT` 单、行 `returnedQty=3`、行状态 `PARTIAL_RETURNED`、批次 42→45、`RETURN` 谱系边、`MATERIAL_RETURNED` 事件载荷 `issueDocNo` 为 RT 单号
2. **超退**：退 9 → 30034，且批次、`returnedQty`、Outbox 都没有变化（事务回滚）
3. **退满**：退 8 → 行状态 `RETURNED`，再退 1 → 30034
4. **行不属本单**：拿另一张单的行 ID 退 → 30034
5. **已退后整单红冲**：30035，单据仍 `ISSUED`

## 8. 验收标准

- 全量 `mvn test` 通过（97 + 5 = 102）
- 真机：领料 8 → 退 3 → MES 批次 +3、ERP 原料仓 +3（`biz_no=RT...`）、Outbox `SENT`；再整单红冲返回 30035
- 浏览器：详情抽屉退料 3 → 已退列变 3、退料记录出现 RT 单、「退料」按钮仍可点（还剩 5）；0 pageerror

## 9. 不做

- 退料单审核/作废（一次过账，冲正走反向退料或盘点调整）
- 退料到指定仓位（当前统一退回领料仓，与红冲一致）
- 倒冲料的「自动回退」（倒冲已扣的料要退，走人工退料；报工红冲落地时再一起做反向倒冲）
- 退料与质量判定联动（不合格退料走 NCR/报废，不混进库存账）
