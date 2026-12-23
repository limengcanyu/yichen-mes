# M40 设备备件领用（保养/维修耗用备件 → ERP 出库 → 成本回读）

> 目标：M38/M39 把「该不该保养、该看哪几眼」管住了，但**修的时候用了什么件、花了多少钱**一片空白——
> 维修工从备件柜拿走一个轴承，MES 没有任何记录，设备维修成本永远算不出来。
> 本里程碑只做一件事：**让每一次「从库房拿走备件」都成为一张单，并把 ERP 出库的真实金额记回设备与保养任务**。
>
> 对齐对象：SAP PM 的 *Goods Issue to Maintenance Order*（移动类型 261 打 PM 订单）、Oracle EAM 的
> *Material Issue to Work Order*、Odoo Maintenance 的 *Consume Parts（stock move）*、用友/金蝶设备管理的「备件领用单」。
> 只对齐「设备 + 任务 + 物料 + 数量 + 出库 + 金额」这条最小闭环，不做设备 BOM、不做库存预警、不做批次指定。

---

## 1. 现状与缺口

| 已有 | 说明 | 缺口 |
|------|------|------|
| `base_equipment` | 设备台账 | 没有「这台设备常备哪些件」 |
| `base_maint_task`（M38） | 保养/临时维修任务，可开工完成 | 完成时只能写一句文字说明，**没有耗用明细与金额** |
| `base_check_sheet`（M39） | 点检异常可转维修任务 | 同上 |
| `md_material`（M7-C） | ERP 物料只读快照（`erpMaterialId` + 编码/名称/单位） | 只能被工单领料用 |
| `wo_material_issue`（M7-B/D） | 生产领料出库（`MR` 单号，异步 Outbox → ERP `inventory/outbound`） | **语义是生产耗料**，强制挂工单；备件不该进生产领料台账，否则工单用料差异、倒冲封顶全会被备件污染 |
| `ErpOpenApiClient.outbound`（M21） | 出库接口，返回 `bizNo/unitCost/costAmount/idempotent` | 没人调它做出库以外的事 |

**结论**：需要一张**独立于生产领料**的备件领用单，直接挂设备（可选挂任务），出库走 ERP 同一套出库接口，
金额回写成设备/任务的维修成本。**不新建库存**——库存永远只有 ERP 一份台账。

---

## 2. 概念映射（对标口径）

| 本设计 | SAP PM | Oracle EAM | Odoo Maintenance | 用友/金蝶 |
|--------|--------|-----------|------------------|-----------|
| 备件领用单 `base_spare_issue` | Goods issue to PM order（Mvt 261） | Material Issue to Work Order | Consume Parts（stock.move） | 备件领用单 / 备件出库单 |
| 领用行 `base_spare_issue_line` | Order component / reservation line | Work order material line | move line | 领用明细 |
| 挂设备（必） | Functional Location / Equipment | Asset | Equipment | 设备 |
| 挂任务（可） | PM Order | Work Order | Maintenance Request | 维修工单/保养计划 |
| 行金额 | Material document value | Transaction cost | move value | 出库金额 |
| 出库仓库 | 备件库（storage location） | Stores | spare stock location | 备件仓 |

**与 SAP 的一处刻意差异**：SAP 的备件需求来自 *Equipment BOM / Task List material*（先有计划用量、再做领用）。
中小厂绝大多数没有维护设备 BOM，硬要求先建 BOM 的结果是「没人用」。所以这里**允许不挂 BOM 直接领**，
BOM/常备件清单进 §9 不做清单——等有客户真的维护了设备 BOM 再补「建议领用量」。

---

## 3. 设计决策

### D1 单据直接挂设备，任务可选

`equipmentId` 必填；`maintTaskId` 可空。给了任务就必须**属于同一台设备**，且状态属于
`OPEN / IN_PROGRESS / DONE`（`CANCELED` 拒绝——撤销的任务不该再产生成本）。
允许给 `DONE` 的任务补记料：现场「先修完、第二天补单」是常态，硬拦只会让人把料记到库里消失。

### D2 物料取 `md_material` 快照，行内固化编码/名称/单位

新建时按 `erpMaterialId` 找 `md_material`，找不到直接 `10001` 点名（缓存没同步就不要瞎猜）；
行上存 `material_code/material_name/unit` 快照，物料改名/逻辑删除后历史单仍能自解释（同 M39 项目快照）。

### D3 单号 `SP + yyyyMMdd + 4 位`，**含已逻辑删除取 max**

草稿可删，计数式取号必然回退撞号（AGENTS 坑 17/134 已经踩过两次）。用
`@Select maxSeqIncludingDeleted(head)` + `uk_spare_issue_doc_no` 双保险。

### D4 状态只有 `DRAFT → ISSUED`，且「有没有真出库」看行不看头

- `DRAFT`：可改（整单替换行）、可删——**但只要有任意一行已出库就不许删**（否则 ERP 出库成了孤儿）；
- `ISSUED`：不可改、不可删。
- 不做红冲/退库（§9）：维修备件退库是低频长尾，真退就走 ERP 的入库单，不在 MES 造第二个口径。

### D5 出库**逐行同步调 ERP**，行级落标记与金额（本设计最重要的一条）

`POST /{id}/issue` 逐行调用 `SpareStockPort.issue(...)`，幂等键 `SP:<单号>:<行号>`：

```
for line in lines where !issued:
    resp = port.issue(key=SP:docNo:lineNo, materialId, quantity, externalNo=docNo)
    line.issued = true; line.unitCost = resp.unitCost; line.costAmount = resp.costAmount; line.erpBizNo = resp.bizNo
    mapper.updateById(line)      ← 每条立即落库
if 全部行 issued: 单头 issued_at/total_amount + status=ISSUED（条件更新 where status='DRAFT'）
else: 单头保持 DRAFT，返回「N 行已出库 / M 行失败：原因」
```

**这个循环绝对不能包在 `@Transactional` 里**：ERP 的库存变动是外部副作用，本地事务回滚不了它。
包了事务的典型症状是「数据库说草稿、ERP 说已出库」，而且用户一刷新就重试，ERP 端只能靠幂等键兜住一半。
所以：**外部调用成功 → 立即提交这一行的标记**（无事务的独立语句），失败行留给下一次点击重试。

### D6 部分成功是正常结局，不是异常

三行领用、第二行库存不足时：第 1、3 行出库成功并落金额，返回
`30007 备件出库部分失败：第 2 行 轴承 6204 库存不足（可用 0）`，单头仍是 `DRAFT`。
用户补货后再点「出库」，**只会调未出库的行**（已出库的行不再发请求，二次保险靠 ERP 幂等键）。

### D7 成本口径：行金额直接用 ERP 返回值，单头 = Σ已出库行

不自己算 `unitCost × quantity`：跨批出库时 ERP 给的是**加权均价**，自己乘会留厘级尾差（AGENTS 坑 42 同源）。
`total_amount` 只在全部行出库、单头转 `ISSUED` 时写一次。

### D8 任务/设备成本是**派生**，不落列

`MaintTask` 加 `@TableField(exist=false) BigDecimal spareCost`，由
`SELECT maint_task_id, SUM(cost_amount) FROM base_spare_issue_line l JOIN base_spare_issue i ON ... WHERE l.issued` 批量回填，
**只在 `page()` 与 `detail()` 两处出口都回填**（AGENTS 坑 58：漏一个出口就是「列表有、详情没有」）。

### D9 仓库取配置：备件仓优先，回落领料仓，都没有就报错

新增 `yichen.mes.erp.default-spare-warehouse-id`；为空回落到 `default-issue-warehouse-id`；
两者都为空时出库抛 `10005`，消息点明「未配置 yichen.mes.erp.default-spare-warehouse-id」——
不要静默用 0（0 号仓库在 ERP 里不存在，报错会变成一句看不懂的「仓库不存在」）。

### D10 出库前不做库存预校验，也不指定批次

库存权威只在 ERP；预校验要么读缓存要么多打一次接口，还会和真实出库之间留竞争窗口。
出库失败 ERP 会给出「可用 0」这类明确文案，落到 D6 的部分失败提示里，比 MES 自己猜准。
批次同理：走 ERP 默认 FIFO/FEFO 策略，MES 不指定。

### D11 与生产领料**互不越界**

备件单不能挂工单，工单领料不能挂设备（现有 `wo_material_issue` 不动）。
两套台账各自独立，工单用料差异/倒冲封顶不会被备件污染；对 ERP 来说是两类出库，`externalNo` 分别是 `MR…` 与 `SP…`。

### D12 并发与状态守卫

- 单头转 `ISSUED` 用 `update ... where status='DRAFT'` 并检查行数，0 行 → `30003`（已被他人处理）；
- 行标记用 `updateById` 并检查返回行数（AGENTS 坑 52：MyBatis-Plus 更新 0 行不抛异常）；
- 已有行出库的单，`update` / `delete` 一律 `30003` 并说明「已有 N 行出库，不能改/删」。

---

## 4. 迁移 V51

```sql
-- M40 设备备件领用：保养/维修耗用备件的出库单（库存权威在 ERP，MES 只记「谁在哪台设备上用了什么、多少钱」）

CREATE TABLE base_spare_issue (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL DEFAULT 0,
  doc_no        VARCHAR(32) NOT NULL,
  version       INTEGER DEFAULT 0,
  status        VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
  equipment_id  BIGINT NOT NULL,
  maint_task_id BIGINT,
  maint_task_no VARCHAR(32),                      -- 任务单号快照
  issued_at     TIMESTAMP,                        -- 全部行出库成功的时刻
  total_amount  DECIMAL(18,4),                    -- Σ 已出库行金额（ERP 返回值累加）
  created_by    BIGINT,
  created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by    BIGINT,
  updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted       BOOLEAN DEFAULT FALSE,
  remark        VARCHAR(500),
  CONSTRAINT ck_spare_issue_status CHECK (status IN ('DRAFT', 'ISSUED'))
);
CREATE UNIQUE INDEX uk_spare_issue_doc_no ON base_spare_issue(tenant_id, doc_no);
CREATE INDEX idx_spare_issue_eq ON base_spare_issue(tenant_id, equipment_id, created_time DESC);
CREATE INDEX idx_spare_issue_task ON base_spare_issue(tenant_id, maint_task_id);

COMMENT ON TABLE base_spare_issue IS '设备备件领用单：DRAFT 可改可删（未出库时），ISSUED 不可改；库存只在 ERP 变动';
COMMENT ON COLUMN base_spare_issue.status IS 'DRAFT 未出库 / ISSUED 全部行已出库';
COMMENT ON COLUMN base_spare_issue.total_amount IS 'Σ 已出库行 cost_amount（ERP 返回的加权金额，不自己乘单价）';

CREATE TABLE base_spare_issue_line (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL DEFAULT 0,
  doc_no        VARCHAR(32),                      -- 明细行不用单号/状态，列存在只因继承 BaseEntity（AGENTS 坑 133）
  status        VARCHAR(16),
  version       INTEGER DEFAULT 0,
  issue_id      BIGINT NOT NULL,
  line_no       INTEGER NOT NULL,
  material_id   BIGINT NOT NULL,                  -- ERP base_material.id
  material_code VARCHAR(64),
  material_name VARCHAR(128),
  unit          VARCHAR(16),
  quantity      DECIMAL(18,4) NOT NULL,
  issued        BOOLEAN NOT NULL DEFAULT FALSE,   -- 行级出库标记：true 表示 ERP 已出库，永不重发
  unit_cost     DECIMAL(18,4),                    -- ERP 返回的本笔单位成本（跨批加权）
  cost_amount   DECIMAL(18,4),                    -- ERP 返回的本笔成本总额
  erp_biz_no    VARCHAR(64),                      -- ERP 库存流水号，对账用
  created_by    BIGINT,
  created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by    BIGINT,
  updated_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted       BOOLEAN DEFAULT FALSE,
  remark        VARCHAR(500),
  CONSTRAINT ck_spare_line_qty CHECK (quantity > 0)
);
CREATE UNIQUE INDEX uk_spare_line_no ON base_spare_issue_line(tenant_id, issue_id, line_no) WHERE deleted = FALSE;
CREATE INDEX idx_spare_line_issue ON base_spare_issue_line(tenant_id, issue_id);

COMMENT ON TABLE base_spare_issue_line IS '备件领用明细：物料编码/名称/单位为快照；issued=true 后金额与 erp_biz_no 才有值';
COMMENT ON COLUMN base_spare_issue_line.issued IS '行级出库标记：部分成功时只有成功行为 true，重试只调未出库行';
```

不新增权限种子（沿用 `base:maint`，见 D-权限与 AGENTS 坑 48）。

---

## 5. 后端清单与接口

### 5.1 新增文件（`yichen-mes-base`）

| 文件 | 职责 |
|------|------|
| `entity/SpareIssue.java` | 头：设备/任务/状态/金额 + 展示字段（`equipmentCode/Name`、`lines`） |
| `entity/SpareIssueLine.java` | 行：物料快照、数量、`issued`、成本、`erpBizNo` |
| `mapper/SpareIssueMapper.java` | `@Select maxSeqIncludingDeleted(head)` |
| `mapper/SpareIssueLineMapper.java` | 空 `BaseMapper` |
| `service/SpareStockPort.java` | **SPI**：`SpareStockResult issue(SpareStockRequest req)` + 两个 record |
| `service/SpareIssueService.java` + `impl/SpareIssueServiceImpl.java` | page/detail/create/update/delete/issue |
| `controller/SpareIssueController.java` | `/api/v1/base/spare-issues` |
| `dto/SpareIssueOutcome.java` | 出库结果：`issuedLines / failedLines / message` |

`SpareStockPort` 沿用 M38 `EquipmentStatePort` 的姿态：base 只定义接口，实现放在能调 ERP 的模块；
base 侧用 `ObjectProvider<SpareStockPort>` 取，**拿不到实现时明确报「未接入 ERP，无法出库」**（不能静默成功）。

### 5.2 新增文件（`yichen-mes-openapi`）

| 文件 | 职责 |
|------|------|
| `adapter/ErpSpareStockAdapter.java` | 实现 `SpareStockPort`：取备件仓（D9 回落）、组 `StockWriteRequest`、调 `client.outbound`，把 `ErpCallException` 转成带可读原因的 `BusinessException` |

### 5.3 改既有

| 文件 | 改动 |
|------|------|
| `entity/MaintTask.java` | 加 `@TableField(exist = false) BigDecimal spareCost` |
| `service/impl/MaintTaskServiceImpl.java` | `page()` / `detail()` 批量回填 `spareCost`（D8，两个出口都要） |
| `config/ErpIntegrationProperties.java` | 加 `defaultSpareWarehouseId` |

### 5.4 接口表

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/base/spare-issues` | 分页：`equipmentId` / `status` / `keyword`（单号或任务号） |
| GET | `/api/v1/base/spare-issues/{id}` | 详情（含行与金额） |
| POST | `/api/v1/base/spare-issues` | 建草稿（头 + 行整单提交） |
| PUT | `/api/v1/base/spare-issues/{id}` | 改草稿（整单替换行；已出库行存在则 30003） |
| DELETE | `/api/v1/base/spare-issues/{id}` | 删草稿（有行出库则 30003） |
| POST | `/api/v1/base/spare-issues/{id}/issue` | 出库：逐行调 ERP，返回 `SpareIssueOutcome` |

错误码复用现有分段：`10001` 参数（无行 / 数量≤0 / 物料不在缓存 / 任务不属于该设备）、
`10004` 不存在、`30003` 状态不允许（已出库、非草稿、并发改）、`10005` 未配置仓库/未接入 ERP。

---

## 6. 前端

新增 `/base/spare-issues`「备件领用」一页（权限码 `base:maint`，路由 + 侧栏数组两处同改，坑 49）：

- **列表**：单号 / 设备 / 关联任务 / 状态（草稿·已出库）/ 行数 / 金额 / 出库时间；筛选：设备、状态、关键词；
- **新建/编辑弹窗**：设备（必选，filterable）→ 任务（按设备过滤，选填，显示 `MT… 标题`）→ 行表
  （物料远程搜索下拉调 `/api/v1/base/materials?keyword=`、数量、单位只读显示、行可增删）；
- **出库**：确认框显示「共 N 行、合计 X 件，将从备件仓出库（不可撤销）」，成功后刷新；
  **部分失败**时用 `el-alert` 常驻展示 `SpareIssueOutcome.message`（含失败行号），列表行状态仍是「草稿」；
- **已出库行**在详情里灰底 + 显示金额与 ERP 流水号，行上不再出现删除按钮。

保养任务页（`MaintTask.vue`）加一列「备件成本」（`spareCost`，空显示 `—`），点数字跳 `/base/spare-issues?maintTaskId=` 不做——先只展示金额（跳转筛选进 §9）。

---

## 7. 测试计划（13 例，真实 PostgreSQL 18 + Testcontainers）

假端口用 `@TestConfiguration` + 记录型实现（AGENTS 坑 26：本机 Java 25 上 Mockito 会把 Spring 上下文弄挂）。

| # | 用例 | 断言要点 |
|---|------|---------|
| 1 | `createSnapshotsMaterialAndLines` | 行号 1..n、物料编码/名称/单位快照、状态 `DRAFT`、`SP` 单号 |
| 2 | `rejectEmptyOrNonPositiveLines` | 无行 / 数量 0 / 负数 → `10001` |
| 3 | `rejectMaterialNotCached` | 不存在的 `materialId` → `10001` 点名 |
| 4 | `rejectTaskOfOtherEquipment` | 任务属于别的设备 → `10001`；`CANCELED` 任务 → `10001` |
| 5 | `updateReplacesLines` | 改草稿整单替换行、行号重排；已有出库行时 `30003` |
| 6 | `issueWritesBackCostAndStatus` | 假端口返回 `unitCost/costAmount/bizNo`；行 `issued=true`、单头 `ISSUED`、`total_amount` = 各行之和 |
| 7 | `issueUsesPerLineIdempotencyKey` | 假端口记录到的 key 恰为 `SP:<docNo>:<lineNo>` |
| 8 | `partialFailureKeepsDraftAndMarksSuccess` | 第 2 行抛错 → 行 1/3 `issued=true`、单头 `DRAFT`、`outcome.message` 含行号与原因 |
| 9 | `retryOnlyCallsUnissuedLines` | 再点出库只调剩余行；全成功后转 `ISSUED` |
| 10 | `deleteOnlyWhenNothingIssued` | 无出库可删；有出库行 → `30003`；删除后同号可新建（含已删除取 max） |
| 11 | `issuedIssueIsImmutable` | `update` / `delete` 已出库单 → `30003` |
| 12 | `maintTaskSpareCostAggregatesIssuedOnly` | 两张单（一张 `ISSUED`、一张 `DRAFT`）挂同一任务 → `spareCost` 只等于已出库那张 |
| 13 | `missingPortFailsLoudly` | 无 `SpareStockPort` 实现时出库 → `10005`，单头仍 `DRAFT`、行未标记 |

---

## 8. 自审

**Q1 为什么不用 Outbox 异步推 ERP，像领料那样？**
领料是工单批量投料、允许分钟级最终一致；备件领用是「人站在备件柜前点一下」，要立刻知道库存够不够。
异步会把「ERP 出库失败」藏进运维页，用户以为领到了。代价是出库时 ERP 必须在线——可接受，
因为备份方案（纸单后补）本来就存在，而 MES 不用 ERP 也不成立（物料缓存都来自 ERP）。

**Q2 部分成功为什么不算失败、不整单回滚？**
整单回滚只能回滚本地，ERP 已经变动的库存回不来（D5）。所以把「部分成功」作为一等结局：
成功行立即落库、失败行留待重试，幂等键保证重试不会重复出库。

**Q3 单头置 `ISSUED` 失败（并发）会不会留下「行全出库、单头草稿」？**
会，但可收敛：这种单再点一次出库时没有未出库行，直接走「全部已出库 → 置 ISSUED」分支，不会重复调用 ERP（D12 条件更新）。

**Q4 为什么行表也要 `doc_no` / `status`？**
继承 `BaseEntity` 就必须有（AGENTS 坑 133，M39 刚踩过）。语义上无用，但缺了就是 `column "doc_no" does not exist`。

**Q5 为什么不做红冲/退库？**
退库要区分「退回备件仓」还是「退回原料仓」，还要考虑 ERP 的 `sourceBizNo` 与期间成本；
维修备件退库在中小厂基本以「放回柜子、单据不动」处理。先不做，列 §9，真需要时照 M7-D 的红冲范式补。

**Q6 成本为什么不用 `unitCost × quantity`？**
跨批出库时 ERP 给的是加权均价，乘出来和 `costAmount` 会差几厘；金额一律以 ERP 返回的 `costAmount` 为准（AGENTS 坑 42）。

**Q7 保养任务成本只在任务上展示，为什么不做设备维度？**
设备维修成本页要按时间窗、按任务类型汇总，还要区分计划/非计划，是报表活（§9）。
先把「每个任务的备件花了多少」做出来，是后面报表的数据基础。

**Q8 已有 `DONE` 任务还能补记料，会不会把成本记到已结账的月份？**
`issued_at` 记的是真实出库时刻，成本归集也按它；跨月补记是事实，不该被系统藏起来。
若财务要按月锁定，应在 ERP 侧按期间控制，而不是让 MES 拒绝录单。

**Q9 物料被停用/缓存消失后还能领吗？**
不能新建（`10001` 点名），但历史单不受影响（行内有快照）。

**Q10 权限为什么复用 `base:maint`？**
备件领用是设备维护域的动作，单独开权限码要动 `sys_permission` 号段 + 角色授权（坑 48），
而本里程碑的用户群体与保养任务完全重合。真要细分（仓管 vs 维修工）再拆。

**Q11 出库失败的消息怎么保证可读？**
`ErpSpareStockAdapter` 把 `ErpCallException` 的 message 原样带出（ERP 的「库存不足，可用 0」比 MES 自己编的话准），
并由 service 拼成「第 N 行 物料 原因」。

**Q12 为什么不允许一单挂多台设备？**
领用单是「一次从柜子里拿走的动作」，天然对应一台设备的一次维修；挂多台会让任务成本归属说不清。

---

## 9. 不做（本期明确排除）

- **设备备件清单 / Equipment BOM / 常备件与安全库存预警**（SAP 的 Equipment BOM）：先不做，领用不依赖它；
- **备件库存台账**：库存只有 ERP 一份，MES 不建表、不缓存结存；
- **库位选择、批次手工指定、FEFO 干预**：走 ERP 默认策略；
- **红冲 / 退库 / 换货**；
- **备件消耗报表、设备维修成本页、MTBF/MTTR 成本维度、按车间的备件费用分摊**；
- **与采购联动（备件请购、低于安全库存自动补货）**；
- **审批流**（备件领用不走 M30 审批，金额小、频次低）；
- **导入导出、条码扫描领用、PDA 端领用**；
- **按工单领备件**（那是生产领料，走 M7-B，不在此处开口子）；
- **备件领用与保养任务完成的前后置校验**（不强制「完成任务前必须先领料」）。

---

## 10. 交付记录

### 10.1 落地清单

| 层 | 文件 |
|----|------|
| 迁移 | `V51__equipment_spare_parts.sql`（`base_spare_issue` + `base_spare_issue_line`，含 `uk_spare_issue_doc_no` / `uk_spare_line_no` / `ck_spare_line_qty`） |
| 实体 | `base/entity/SpareIssue.java`（含派生 `equipmentCode/Name`、`lineCount`、`issuedCount`）、`SpareIssueLine.java`（明细也带 `doc_no/status` 两列以喂 `BaseEntity`，坑 133） |
| Mapper | `base/mapper/SpareIssueMapper.java`（`maxSeqIncludingDeleted`）、`SpareIssueLineMapper.java`（按任务汇总已出库成本） |
| DTO | `base/dto/SpareIssueOutcome.java`、`base/dto/MaintTaskSpareCost.java` |
| SPI | `base/service/SpareStockPort.java`（`SpareStockRequest` / `SpareStockResult` 两个 record） |
| 服务 | `base/service/SpareIssueService.java` + `impl/SpareIssueServiceImpl.java`（`page/detail/create/update/delete/issue`） |
| 控制器 | `base/controller/SpareIssueController.java` → `/api/v1/base/spare-issues`，含 `POST /{id}/issue` |
| ERP 出口 | `openapi/adapter/ErpSpareStockAdapter.java` + `ErpIntegrationProperties.defaultSpareWarehouseId`（回落 `defaultIssueWarehouseId`） |
| 任务成本 | `base/entity/MaintTask.java` 加 `spareCost`（`exist=false`）、`MaintTaskService.detail(Long)`、`MaintTaskServiceImpl.page/detail` 双出口回填 |
| 测试 | `yichen-mes-admin/src/test/java/com/yichen/mes/SpareIssueTest.java`（14 例） |
| 前端 | `views/base/SpareIssue.vue`、`api/base.ts`（`spareIssueApi`）、`router/index.ts`、`views/layout/Index.vue` 侧栏「备件领用」、`views/base/MaintTask.vue` 加「备件成本」列 |
| 回归脚本 | `yichen-drama/e2e/mes40-spare.mjs`（25 项断言） |

### 10.2 测试实跑（`SpareIssueTest`，真实 PostgreSQL 18）

14 例全绿：`createSnapshotsMaterialAndLines` / `rejectEmptyOrNonPositiveLines` / `rejectMaterialNotCached` /
`rejectTaskOfOtherEquipment` / `updateReplacesLines` / `issueWritesBackCostAndStatus` / `issueUsesPerLineIdempotencyKey` /
`partialFailureKeepsDraftAndMarksSuccess` / `retryOnlyCallsUnissuedLines` / `deleteOnlyWhenNothingIssued` /
`issuedIssueIsImmutable` / `maintTaskSpareCostAggregatesIssuedOnly` / `missingPortFailsLoudly` / `erpOutageRetryable`。
假端口用 `@TestConfiguration` + 记录型实现（不用 Mockito，坑 26）。

### 10.3 真机验收（MES 18081 + PG16 `yichen-mes-postgres`）

- Flyway 在真机库成功执行 V51（`now at version v51`），接口 `GET /api/v1/base/spare-issues` 返回 `code=0`。
- 用 EQ-M9A（`2133078840808919041`）挂任务 `MT202612230003` 建单 → `SP202612230001`，物料快照 `MES-MAT-1797213772336 / 个`、两行明细、`lineCount=2`。
- 点「出库」→ 真机未启用 ERP（`yichen.mes.erp.enabled=false`），返回 **`code=0` + `failedLines=2`**，`failures` 逐行点名「第 1 行 MES-MAT…：未启用 ERP 集成（yichen.mes.erp.enabled=false），无法出库备件」，单头仍 `DRAFT`、`totalAmount=null`、两行 `issued=false`。
  **这正是设计想要的**：出库是外部副作用，不能吞成异常也不能算成功（见 §8 Q-端口 / 坑 135）。
- 改单（数量 2 → 3、`remark` 置 null）后 `lines=[(1, 3.0)]`、`remark=null`（`updateById` 跳 null 的问题用 `lambdaUpdate` 显式 set 解决）。
- `GET /api/v1/base/maint-tasks/{id}` 返回 `equipmentCode=EQ-M9A`、`spareCost=null`（无已出库行）。

### 10.4 浏览器回归（`e2e/mes40-spare.mjs`）

**25 项断言全过、0 pageerror / 0 接口 `code≠0`**：侧栏「备件领用」入口 → 列表表头（已出库/成本/关联任务）与「库存权威在 ERP」说明 →
建设备 `E2E-SP-*` → 新增弹窗选设备与物料（远程搜索、自动带出单位「个」）→ 保存提示带 `SP` 单号 →
列表行 `行数 1 / 已出库 0/1 / 状态草稿 / 成本 —`（「已出库 N/M」取后端派生的 `issuedCount`，不让前端去数明细——列表根本不返回明细） → 明细抽屉（`未出库` 标签、`ERP 流水` 列、单价成本 `—`）→
出库二次确认文案（「库存立即变动、成功行不可撤销」）→ 失败弹窗「部分行出库失败」且点名行与物料 → 列表仍草稿 `0/1` →
编辑回填原明细 → 行数改 2、数量 5/1 → 保养任务页出现「备件成本」列 → 删除草稿确认带单号 → 删除后行消失。
截图：`mes40-00-sidebar.png` ~ `mes40-04-maint-task.png`。

### 10.5 全量回归

**77 类 598 例 0 失败**（基线 M39 后 76 类 584 例 + 本批 1 类 14 例），脚本 `/tmp/mes_m40_full.sh`（批 5 类、重试 3 次、每批只清 `label=org.testcontainers=true` + `ancestor=postgres:18-alpine` 的容器）。

### 10.6 回归中的修整

首轮浏览器回归后发现列表页「已出库」列恒为 `0/N`：列表接口不返回 `lines`，前端 `issuedCount(row.lines)` 永远数出 0。
改为后端派生 `SpareIssue.issuedCount`（与 `lineCount` 同一次查询算出，`page`/`detail` 都回填），前端直接读该字段；
`SpareIssueTest.partialFailureKeepsDraftAndMarksSuccess` 补断言「列表里 `issuedCount=1 / lineCount=2`」，防回归（见 AGENTS 坑 137）。

### 10.7 已知限制（有意不做，见 §9）

- 出库要不要真的发到 ERP，取决于 `yichen.mes.erp.enabled` 与 `default-spare-warehouse-id`；两者没配时**出库必然失败**（逐行报「未启用/未配置」），这是刻意选择的「响亮失败」而不是静默成功。
- 没有红冲/退库：备件退库需求出现时按「新建一张反向单据」设计，而不是给本单加状态。
- 备件清单（Equipment BOM）、安全库存、库位/批次、审批流、导入导出、PDA 扫码都不在本期。
