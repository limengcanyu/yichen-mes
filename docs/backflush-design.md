# M8-C BOM 倒冲领料（Backflush）设计

> 对标：SAP PP 倒冲（Backflushing，移动类型 261，物料主数据 MRP2 视图 Backflush 标识）、
> Oracle EBS WIP「Backflush」组件、用友 U8/金蝶 K3 的「倒冲领料」、Odoo MRP 的
> 「Consumable / 自动消耗组件」。
> 目标：中小离散制造里**按产出后扣料**的主流做法，不追多层倒冲与差异回补的完整闭环。

## 1. 为什么现在做

M8-B1 做了 BOM，M8-B2 做了领料建议，M8-B3 做了齐套校验与强制下达。三件事都指向同一个缺口：
**一线根本不会逐张开领料单**。现场真实动作是「先干，干完系统按 BOM 自动扣料」，即倒冲。
没有倒冲，BOM 就只是一张纸，库存账和生产永远对不上。

做完倒冲，MES 的物料侧形成完整闭环：

```
下达（齐套校验 30032）
   └─ 人工领料（MR，M7-B）── 也可不用
   └─ 倒冲领料（MB，自动，本组件）
         └─ 批次扣减 + 谱系边 + ERP outbound（复用 M7-B 全链路）
```

## 2. 口径（必须与领料建议 / 齐套校验同源）

| 项 | 口径 |
|----|------|
| 触发点 | **末工序报工**（`OperationTask.seq == maxSeq`）的合格数增量。中间工序不触发——一期单层 BOM，组件只在成品形成时才真正被消耗 |
| 单次倒冲量 | `本轮合格数 × qtyPer ÷ baseQty × (1 + lossRate)`，4 位小数（与 `MaterialSuggestService` 完全同一公式，抽公共方法，禁止另写一份） |
| 累计封顶 | `min(本轮标准量, 需求总量 − 已倒冲量)`。防止尾数误差导致累计超领（超领会被 ERP 侧按 30026 拒掉） |
| 只倒冲谁 | **只倒冲 BOM 行上 `backflush = true` 的组件**，默认 `false`。没显式开启就不动，避免上线后库存被意外扣空 |
| 报废数 | 不参与倒冲。报废料已在领料时发出或在损耗率里体现，再按报废倒冲等于双重扣料 |
| 结存来源 | MES 批次台账（`tr_batch`，与 M7-B 发料扣减同源）；ERP 结存只用于齐套校验，不用于倒冲扣减 |

`backflush` 放 **BOM 行**而不是物料主数据：同一物料装 A 产品要实发（贵重件、需检批次），
装 B 产品可以倒冲（标准件、按件计）。SAP 放物料主数据是集中治理思路，
中小企业按 BOM 行配置更贴合现场，且不必动 ERP 主数据。

## 3. 数据模型（V18）

```sql
-- 1) BOM 行：是否倒冲
ALTER TABLE base_bom_line ADD COLUMN IF NOT EXISTS backflush BOOLEAN DEFAULT FALSE;

-- 2) 领料单区分来源（复用整条扣减链路，不新建单据表）
ALTER TABLE wo_material_issue ADD COLUMN IF NOT EXISTS issue_type VARCHAR(16) DEFAULT 'MANUAL';
ALTER TABLE wo_material_issue ADD COLUMN IF NOT EXISTS source_task_id BIGINT;

-- 3) 倒冲流水（幂等 + 累计口径的唯一事实来源）
CREATE TABLE wo_backflush (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    work_order_id BIGINT NOT NULL,
    work_order_doc_no VARCHAR(32),
    task_id BIGINT NOT NULL,
    report_id BIGINT NOT NULL,
    issue_id BIGINT,                    -- 生成的领料单头
    status VARCHAR(16) NOT NULL,        -- DONE / PARTIAL / FAILED
    message VARCHAR(500),
    version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
) ;
CREATE UNIQUE INDEX uk_wo_backflush_report ON wo_backflush(report_id) WHERE deleted = FALSE;
```

`report_id` 唯一索引即幂等键：一条报工只能倒冲一次，重放直接返回原记录。

## 4. 执行流程

```
OperationTaskServiceImpl.report()
  ├─ 原逻辑：写报工单、累计工序、汇总工单（不变）
  └─ 末工序 && qualified > 0
        └─ 事务提交后（afterCommit）调 BackflushService.backflush(reportId)
              ├─ REQUIRES_NEW：独立事务，失败绝不回滚报工
              ├─ 无 BOM / 无 backflush 行 → 直接返回 null（不写流水，日志 debug）
              ├─ 算本轮各组件倒冲量（封顶）
              ├─ 建一张 issue_type=BACKFLUSH 的领料单（单号 MB<yyyyMMdd><4位>）
              │     └─ 复用 MaterialIssueService.create + issue（扣批次、谱系、Outbox）
              ├─ 成功 → wo_backflush DONE
              ├─ 部分行批次不足 → PARTIAL + 生成 BACKFLUSH_SHORTAGE 异常事件
              └─ 整体失败（BOM 没了 / 无可用批次 / ERP 推送异常）→ FAILED + 异常事件
```

**为什么用 afterCommit 而不是同步调用**：报工是现场最高频动作，不能因为库存账不平就报不了工。
SAP 的倒冲失败也是「确认成功 + 物料凭证错误进 COGI 待处理」，与本设计等价：
报工成功，差异进异常事件队列（`wo_exception_event`），由计划员补账。

**为什么复用 `wo_material_issue`**：扣批次、写 `CONSUMED` 状态、写 `CONSUME` 谱系边、
写 `MATERIAL_ISSUED` Outbox 推 ERP outbound、幂等键 `MR:<单号>:<行号>` —— M7-B 已经全部做完并验收过。
另建一套倒冲扣减逻辑等于把这段最容易出错的事务代码复制一遍。

## 5. 批次选择（FEFO）

- 候选：该物料中 `status = AVAILABLE`、`quantity > 0`、未过期（`expiry_date IS NULL OR expiry_date >= now()`）的批次
- 排序：`expiry_date ASC NULLS LAST, created_time ASC`（先到期先出，无到期日按先进先出）
- 一个组件可跨多批次：逐批扣减，直到满足本轮量
- 批次总量不足：**按可用量部分扣减**，差额计入 `PARTIAL` + 异常事件，绝不整单放弃已有库存

## 6. 错误码与异常

| 码 | 含义 |
|----|------|
| 30033 `BACKFLUSH_FAILED` | 倒冲整体失败（无 BOM/无行/写单失败），只在手工补倒冲接口暴露；自动流程只落异常事件不抛给报工 |

异常事件（复用 `wo_exception_event`，`status=OPEN`）：

| type | 描述格式 |
|------|----------|
| `BACKFLUSH_SHORTAGE` | `倒冲缺料：MAT-001 需 21.0000 实扣 15.0000（差 6.0000），工单 WO202612160011` |
| `BACKFLUSH_FAILED` | `倒冲失败：<原因>，工单 WO202612160011，报工 WR202612160021` |

## 7. 接口与前端

- `GET /api/v1/execution/orders/{id}/backflush` — 工单倒冲流水（docNo/status/数量/生成单号/消息），工单详情抽屉展示
- `POST /api/v1/execution/reports/{reportId}/backflush` — 手工补倒冲（运维/异常补救用）：**只对 `FAILED` 记录重试**，成功则把该流水置 `DONE` 并回填 `issue_id`，不新建流水（`report_id` 唯一）。`DONE` 直接返回原记录，`PARTIAL` 不追加——缺口由计划员开人工领料单补账
- 领料发料页：列表加「来源」列（手工 / 倒冲），筛选项多一个 `issueType`
- BOM 页：行编辑加「倒冲」开关（`el-switch`），列表行显示「倒冲」标签
- 工单页：已下达工单的操作抽屉里展示倒冲摘要（本单倒冲 N 条 / 缺料 M 条）

## 8. 测试计划（新增 `BackflushTest`，5 例）

1. **末工序报工触发倒冲**：BOM 行 `backflush=true`，报工合格 10 → 倒冲 `10×2×1.05=21.0000`，生成 `MB` 单 `ISSUED`，批次从 100 扣到 79，`wo_backflush` 一条 `DONE`
2. **累计不重复**：再报工 5 → 只扣 `10.5`（本轮量），累计 31.5，旧记录不被改写
3. **库存不足部分扣**：批次只剩 15 → 扣 15，流水 `PARTIAL`，产生 `BACKFLUSH_SHORTAGE` 异常事件，**报工本身成功、工单状态不变**
4. **非倒冲组件不动**：`backflush=false` 的行不产生扣减、不出现在领料单
5. **幂等**：同 `reportId` 调两次手工补倒冲，只产生一张领料单，第二次返回首条记录

> 测试注意：倒冲走「报工事务提交后」触发，测试方法**不能加 `@Transactional`**（否则永不提交、倒冲不跑），
> 清表仍用 `JdbcTemplate` 物理 DELETE。

## 9. 验收标准

- 全量 `mvn test` 通过（92 + 5 = 97）
- 真机：ERP 18080 + MES 18081，把 `BOM-MES-E2E 1.0` 的 `MAT-001` 行开 `backflush=true`，末工序报工 10 → `MB2026...` 单 `ISSUED`、批次 100→79、ERP 原料仓 100→79、`MATERIAL_ISSUED` SENT
- 浏览器：BOM 页开倒冲开关并保存；工单报工后工单抽屉看到倒冲流水；领料页「来源=倒冲」筛选能查到该单；0 pageerror

## 10. 不做（明确留到后面）

- **差异回补**：实际耗用与标准用量的差异调整（SAP 的 261 差异、Odoo 的差异过账）——需要盘点/成本口径一起做
- **多层 BOM 逐层倒冲**：一期单层，表结构（`base_bom_line.backflush`）已不堵多级
- **按工序配置倒冲点**：SAP 可在工艺路线工序上指定倒冲点，一期固定为末工序
- **报工红冲/撤销**：报工单目前没有红冲入口，倒冲也就没有反向流程；将来加报工红冲时同步加 `BACKFLUSH` 反向领料
- **倒冲料与实发料混用同一工单的配额控制**：谁先谁后由现场决定，系统只做封顶
