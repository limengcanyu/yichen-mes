# M39 设备点检（点检模板 + 点检单）设计

> 目标：给 MES 补上「设备日常点检」这条最短的现场闭环——把「每班看一眼设备」变成有模板、有记录、异常能转成维修任务的结构化数据。
> 对标：SAP PM 的 Inspection Checklist / Task List（点检标准 + 检查项）、Odoo Maintenance 的 Checklist、用友/金蝶的「设备点检标准 + 点检单/点检记录」。
> 只做中小离散制造需要的那一层：**不追点检路线、量具读数、SPC 判异、附件与审批**。

---

## 1. 现状与缺口

| 现状 | 缺口 |
|------|------|
| M38 已有「保养计划 / 保养任务」：按周期（天）算到期，开工把设备置 `MAINTENANCE` 并落 `PM` 计划停机区间 | 保养是**周期性**的；「每班开机前看一眼油位/气压/异响」这种**每班固定项**没有载体 |
| 全库 `grep 点检` 只有文档里的「留给 M39」 | 没有模板、没有检查项、没有点检记录表 |
| `wo_exception_event`（安灯）是**工单执行现场**的呼叫（物料短缺/设备故障/质量），`source` 只有 AUTO/MANUAL | 点检发现异常不属于「现场呼叫」，塞进去会污染安灯的 MTTA/MTTR 统计 |
| M38 `MaintTask` 已有 `CORRECTIVE`（临时维修）| 点检 NG 的下一步就是「修」，这条链路已经现成，不需要新造 |

**一句话**：M38 解决「多久保养一次」，M39 解决「每班该看哪几眼、看了没有、看出问题谁来修」。

---

## 2. 概念映射（对标主流）

| 本设计 | SAP PM | Oracle EAM | Odoo Maintenance | 用友/金蝶 |
|--------|--------|-----------|------------------|-----------|
| 点检模板 `check_template` | Task List（Inspection，含 Operations） | Inspection Template | Equipment Checklist（checklist 挂在 request/plan 上） | 设备点检标准 |
| 点检项目 `check_item` | Task List Operation / Inspection Characteristic | Check Item | Checklist Item（`maintenance.checklist`） | 点检项目 |
| 点检单 `check_sheet` | Inspection Lot（无 QM 时的简化版）/ Maintenance Order 的一次执行 | Inspection Round 记录 | Maintenance Request（一次执行） | 设备点检单 |
| 点检结果行 `check_result` | Inspection Result（OK/NG） | Check Result | Checklist Line（done/not done） | 点检记录明细 |
| NG → `MaintTask(CORRECTIVE)` | Malfunction Report → Maintenance Order | Work Request → Work Order | Corrective Maintenance Request | 维修申请/维修工单 |

**刻意不对齐的**：SAP 的 Inspection Characteristic（定量特性 + 上下限 + 采样）、Measuring Point/Counter、Inspection Method/Code Group。理由见 Q2。

---

## 3. 设计决策（D1–D13）

**D1 模板直接挂设备，不建「设备类型 → 模板」矩阵。**
与 M38 D1 一致：中小企业设备几十台，一台设备几个模板足够；设备类型主数据当前也不存在（`base_equipment` 只有 `model` 文本）。将来要「按类型批量套模板」，是在模板表加 `equipment_type` 并放宽 `equipment_id` 可空，不需要推翻结构。

**D2 检查项只有「文字判据」，结果三值枚举 `OK / NG / NA`，不做数值与上下限。**
`check_item` 存 `name / standard（判据文字）/ method（目视|手感|听音|量具）/ required`。做成「填数值 + 上下限自动判 NG」会立刻需要：量具与单位主数据、采样次数、SPC 判异规则——那已经是 `qua` 模块 SPC 的领域，两套并存必然给出两个「合格率」。**判 NG 由人，系统只负责留痕与闭环。**

**D3 点检单从模板「一键生成」，把项目快照进结果行（`item_name / standard / required / seq`）。**
模板后续改名、改判据、删项目都不影响历史单。这是与 M38「任务生成时快照 `due_date`/`plan_name`」同一条原则。

**D4 状态机只有 `DRAFT → SUBMITTED`，单向、不可回退；`DRAFT` 可删，`SUBMITTED` 不可改。**
点检是「一次现场记录」，不是可反复编辑的台账。要改就删草稿重开（仅 DRAFT），或下一班重做。不做 `CANCELED`/`VOID`（§9）。

**D5 同设备同日期同班次只允许一张在途点检单，靠部分唯一索引兜住。**
`UNIQUE (tenant_id, equipment_id, check_date, COALESCE(shift_code,'')) WHERE deleted = FALSE`。`shift_code` 可空（不排班的厂就一天一张），用 `COALESCE` 把 NULL 归并成空串，否则 PG 的唯一索引对 NULL 不生效、一天能开出无数张。

**D6 提交校验两条：必检项（`required=TRUE`）必须有结果；`NG` 项必须写备注。**
「有结果」指 `result` 非空（`OK`/`NG`/`NA` 都算填了）；`NA`（不适用）也要人明确点一下，不能留空——留空和「没看」无法区分。

**D7 NG 的闭环是「转维修任务」，复用 M38 的 `MaintTask(CORRECTIVE)`，不新开单据、不接安灯。**
一键生成临时维修任务（`title = 设备编码 + 项目名`、`remark` 里带点检单号与项目序号），回写结果行 `handled_task_id / handled_task_no`；已转过的不再重复生成（30003）。维修任务开工后由 M38 逻辑把设备置 `MAINTENANCE` 并落 `PM` 区间——「点检发现问题 → 修 → OEE 里体现为计划停机」整条链闭合，一行新代码都不用写状态机。
**这同时修正 M38 §8 Q10 里「NG 自动开 `wo_exception_event`」的设想**：base 模块不能依赖 execution（依赖方向 execution → base），而安灯的语义是「工单执行现场呼叫」，两者混用会让安灯看板出现一堆「点检 NG」把 MTTA/MTTR 拉花。

**D8 点检本身不写设备状态、不落停机区间。**
点检不中断生产。真要停机是维修任务开工之后的事（D7）。

**D9 点检单不接审批流。**
一张班前点检单要等审批，等于让现场编数据。留着将来按「NG 超过 N 项」再触发通知（§9）。

**D10 权限码复用 `base:maint`（设备维护域），不新增权限种子。**
保养与点检同属设备维护，一个权限码覆盖；顺带避开「迁移里写死权限 id / 动态取号插多行撞主键」（AGENTS 坑 48、56）。页面路由与侧栏仍要按坑 49 三处同改。

**D11 本期不做点检报表，但列表支持 `only=NG_UNHANDLED`。**
现场真正需要的不是「合格率」而是「哪些 NG 还没人管」。等点检数据积累起来再谈统计（§9）。

**D12 单号 `PC + yyyyMMdd + 4 位`，生成必须「含已逻辑删除」取 max。**
点检单 `DRAFT` 可删，而 M38 的 `count(likeRight) + 1` 在「删掉当天最后一张」后会把序号算回去 → `DuplicateKeyException`（AGENTS 坑 17 的原样复现）。本步用自定义 `@Select` 取 `MAX(CAST(SUBSTRING(doc_no, 11) AS INT))`（不加 `deleted` 条件，租户条件交给拦截器），并给 `base_check_sheet(tenant_id, doc_no)` 加唯一索引。**同批顺手修 M38 的 `MaintTask.nextDocNo`**（同样改成含已删除的 max）并补 `base_maint_task(tenant_id, doc_no)` 唯一索引——真机已核对现有 3 张任务单号无重复，加索引安全。

**D13 模板有 `ENABLED / DISABLED`；停用后不能再生成点检单，历史单照常可查。**
删模板不级联删历史单（`check_sheet.template_id` 只是引用位，展示用快照的 `template_name`）。

---

## 4. 迁移 `V50__equipment_pointcheck.sql`

```sql
-- 点检模板（一台设备可有多套，如「班前点检」「周末点检」）
CREATE TABLE base_check_template (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT       NOT NULL,
  doc_no        VARCHAR(32),
  status        VARCHAR(16)  NOT NULL DEFAULT 'ENABLED',
  version       INT          NOT NULL DEFAULT 0,
  created_by    BIGINT, created_time TIMESTAMP,
  updated_by    BIGINT, updated_time TIMESTAMP,
  deleted       BOOLEAN      NOT NULL DEFAULT FALSE,
  remark        VARCHAR(500),
  equipment_id  BIGINT       NOT NULL,
  name          VARCHAR(64)  NOT NULL,
  shift_code    VARCHAR(16),                    -- 默认班次（可为空：不排班的厂一天一张）
  CONSTRAINT ck_check_tpl_status CHECK (status IN ('ENABLED','DISABLED'))
);
CREATE UNIQUE INDEX uk_check_tpl_name ON base_check_template(tenant_id, equipment_id, name) WHERE deleted = FALSE;
CREATE INDEX idx_check_tpl_eq ON base_check_template(tenant_id, equipment_id);

-- 点检项目（模板下的清单，seq 决定展示顺序）
CREATE TABLE base_check_item (
  id          BIGINT PRIMARY KEY,
  tenant_id   BIGINT      NOT NULL,
  version     INT         NOT NULL DEFAULT 0,
  created_by  BIGINT, created_time TIMESTAMP,
  updated_by  BIGINT, updated_time TIMESTAMP,
  deleted     BOOLEAN     NOT NULL DEFAULT FALSE,
  remark      VARCHAR(500),
  template_id BIGINT      NOT NULL,
  seq         INT         NOT NULL,
  name        VARCHAR(64) NOT NULL,
  standard    VARCHAR(200),                     -- 判据文字，如「油位在上下刻线之间」
  method      VARCHAR(16),                      -- 目视 / 手感 / 听音 / 量具
  required    BOOLEAN     NOT NULL DEFAULT TRUE
);
CREATE UNIQUE INDEX uk_check_item_seq ON base_check_item(tenant_id, template_id, seq) WHERE deleted = FALSE;
CREATE INDEX idx_check_item_tpl ON base_check_item(tenant_id, template_id);

-- 点检单（一次现场执行）
CREATE TABLE base_check_sheet (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT      NOT NULL,
  doc_no        VARCHAR(32) NOT NULL,
  status        VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
  version       INT         NOT NULL DEFAULT 0,
  created_by    BIGINT, created_time TIMESTAMP,
  updated_by    BIGINT, updated_time TIMESTAMP,
  deleted       BOOLEAN     NOT NULL DEFAULT FALSE,
  remark        VARCHAR(500),
  equipment_id  BIGINT      NOT NULL,
  template_id   BIGINT,
  template_name VARCHAR(64),                    -- 快照
  check_date    DATE        NOT NULL,
  shift_code    VARCHAR(16),
  submitted_at  TIMESTAMP,
  ng_count      INT         NOT NULL DEFAULT 0, -- 提交时算好，列表筛选与「重点看板」直接用
  CONSTRAINT ck_check_sheet_status CHECK (status IN ('DRAFT','SUBMITTED'))
);
CREATE UNIQUE INDEX uk_check_sheet_doc_no ON base_check_sheet(tenant_id, doc_no);
CREATE UNIQUE INDEX uk_check_sheet_one_per_shift
  ON base_check_sheet(tenant_id, equipment_id, check_date, COALESCE(shift_code, ''))
  WHERE deleted = FALSE;
CREATE INDEX idx_check_sheet_eq ON base_check_sheet(tenant_id, equipment_id, check_date DESC);

-- 点检结果行（项目快照 + 结果 + NG 闭环位）
CREATE TABLE base_check_result (
  id               BIGINT PRIMARY KEY,
  tenant_id        BIGINT      NOT NULL,
  version          INT         NOT NULL DEFAULT 0,
  created_by  BIGINT, created_time TIMESTAMP,
  updated_by  BIGINT, updated_time TIMESTAMP,
  deleted          BOOLEAN     NOT NULL DEFAULT FALSE,
  remark           VARCHAR(500),
  sheet_id         BIGINT      NOT NULL,
  item_id          BIGINT,
  seq              INT         NOT NULL,
  item_name        VARCHAR(64) NOT NULL,        -- 快照
  standard         VARCHAR(200),
  required         BOOLEAN     NOT NULL DEFAULT TRUE,
  result           VARCHAR(8),                  -- OK / NG / NA，NULL = 未填
  handled_task_id  BIGINT,                      -- NG 转维修任务后回写
  handled_task_no  VARCHAR(32),
  CONSTRAINT ck_check_result_value CHECK (result IS NULL OR result IN ('OK','NG','NA'))
);
CREATE INDEX idx_check_result_sheet ON base_check_result(tenant_id, sheet_id, seq);

-- 同批修 M38 的单号隐患（见 D12）：唯一索引 + 生成逻辑改「含已删除取 max」
CREATE UNIQUE INDEX uk_maint_task_doc_no ON base_maint_task(tenant_id, doc_no);
```

无权限种子（D10 复用 `base:maint`）。**编号说明**：M38 用了 V49，本步 V50。

---

## 5. 后端清单与接口

**新增（`yichen-mes-base`）**

| 文件 | 职责 |
|------|------|
| `entity/CheckTemplate.java`、`CheckItem.java`、`CheckSheet.java`、`CheckResult.java` | 四张表实体（`BaseEntity`），`CheckTemplate` 带 `itemCount`、`equipmentCode/Name` 展示字段；`CheckSheet` 带 `equipmentCode/Name`、`ngUnhandled` 派生位 |
| `mapper/CheckTemplateMapper.java`、`CheckItemMapper.java`、`CheckSheetMapper.java`、`CheckResultMapper.java` | `CheckSheetMapper` 带 `@Select nextSeqIncludingDeleted(head)`；`MaintTaskMapper` 同样补一个（D12） |
| `service/(impl) CheckTemplateService` | `page / detail(id → 模板+项目) / create / update（整单替换项目）/ delete / enabledTemplates(equipmentId)`；校验：设备存在、名称非空、同设备同名拒绝、`seq` 不重复、`required` 默认 TRUE |
| `service/(impl) CheckSheetService` | `page(status, equipmentId, only) / detail / generate(templateId, checkDate, shiftCode) / saveResults(id, rows) / submit(id) / delete(id) / convertToTask(sheetId, resultId)` |
| `controller/CheckTemplateController.java` | `/api/v1/base/check-templates`：`GET`、`GET /{id}`、`POST`、`PUT /{id}`、`DELETE /{id}`、`GET /enabled?equipmentId=` |
| `controller/CheckSheetController.java` | `/api/v1/base/check-sheets`：`GET`（`only=NG_UNHANDLED`）、`GET /{id}`、`POST`（`{templateId, checkDate, shiftCode}`）、`PUT /{id}/results`、`POST /{id}/submit`、`DELETE /{id}`、`POST /{id}/results/{resultId}/task` |
| `service/impl/MaintTaskServiceImpl.java`（改） | `nextDocNo` 改含已删除取 max；`MaintTaskMapper` 加 `@Select` |
| `dto/CheckSheetDetail.java`、`dto/CheckResultRow.java` | 详情聚合（表头 + 行）；`CheckResultRow` 仅 `resultId / result / remark` 三个入参字段 |

**关键实现点**

- `generate`：`mustGet` 模板（含项目）→ 校验启用 → 建 `DRAFT` 单（`template_name` 快照、`shift_code` 取入参否则模板默认）→ 逐项目建 `CheckResult`（`item_name/standard/required/seq` 快照，`result=null`）→ 撞 `uk_check_sheet_one_per_shift` 抛 10001「该设备当天该班次已有在途点检单」。
- `saveResults`：只允许 `DRAFT`；按 `resultId` 更新（校验行属于该单）；`result` 只接受 `OK/NG/NA/null`。
- `submit`：`DRAFT` → 校验 D6 两条 → `ng_count = count(result='NG')` → 置 `SUBMITTED` + `submitted_at` → `baseMapper.updateById` 检查行数（0 行视为并发）。
- `convertToTask`：校验行属于该单、`result='NG'`、`handled_task_id` 为空 → `maintTaskService.createManual(CORRECTIVE, title=设备编码+项目名, remark="点检单 PC… 第 N 项")` → 回写 `handled_task_id / handled_task_no`；已处理过返回 30003。
- `only=NG_UNHANDLED`：`status='SUBMITTED' AND ng_count>0` 且存在 NG 行 `handled_task_id IS NULL`（用一条子查询 `EXISTS`）。
- 展示字段统一在 `page / detail / generate 返回` 三处回填（AGENTS 坑 58）。

---

## 6. 前端

| 页面 | 内容 |
|------|------|
| `/base/check-templates`「点检模板」 | 列表（设备、模板名、默认班次、项目数、状态）；新增/编辑弹窗：设备、名称、默认班次 + **项目表格（seq 自动递增、名称、判据、方法下拉、必检开关、删除行）**；停用/启用；删除 |
| `/base/check-sheets`「设备点检」 | 顶部「按模板生成点检单」（选设备 → 选该设备启用中的模板 → 日期 → 班次，日期默认今天）；筛选（设备、状态、`只看 NG 未处理`）；列表（单号、设备、日期、班次、状态、NG 数）；**详情抽屉**：逐项三态按钮（正常/异常/不适用）+ 备注输入，草稿「保存」/「提交」；NG 行显示「转维修」按钮（已转显示任务单号）；DRAFT 可删 |

路由两条（`meta.permission: 'base:maint'`）+ 侧栏「基础建模」两项（坑 49 三处同改）。API 追加到 `src/api/base.ts`：`checkTemplateApi`、`checkSheetApi`。

---

## 7. 测试（13 例，Testcontainers 真实 PG）

**`CheckTemplateTest`（5）**
1. `createWithItemsSorted`：建模板 + 3 项目，`detail` 按 `seq` 升序返回，`required` 默认 TRUE。
2. `duplicateNameRejected`：同设备同名 → 10001。
3. `itemSeqDuplicateRejected` / `itemNameRequired`：序号重复、项目名为空各 10001。
4. `updateReplacesItems`：改模板时整单替换项目，旧行逻辑删除、新行生效。
5. `disabledTemplateCannotGenerate`：停用后生成点检单 → 10001；模板仍可查。

**`CheckSheetTest`（8）**
1. `generateCopiesItemsAsResults`：生成后 3 行结果全 `null`，状态 `DRAFT`，`template_name` 已快照。
2. `onePerShift`：同设备同日期同班次再生成 → 10001；换班次可以。
3. `saveDraftResults`：保存 OK/NG 混合后 `detail` 一致，`DRAFT` 仍可改。
4. `submitRequiresRequiredResult`：必检项留空 → 10001。
5. `submitRequiresNgRemark`：NG 无备注 → 10001。
6. `submitComputesNgCount`：提交后 `ng_count=1`，`submitted_at` 非空，再 `saveResults` → 30003。
7. `ngConvertToTask`：转任务后生成 `CORRECTIVE` 任务（`planId=null`）、回写 `handled_task_no`；第二次转 → 30003；`OK` 行转 → 10001。
8. `onlyNgUnhandledFilter`：两张已提交单，一张 NG 已转任务、一张未转，`only=NG_UNHANDLED` 只返回后者；另验 `delete` 只对 DRAFT 生效（SUBMITTED 删 → 30003）。

**回归**：`MaintTaskTest`（单号生成改动）、`MaintPlanTest`、`EquipmentOeeTest`、`EquipmentLossCalculatorTest` 必跑；最后全量 74+2 类。

---

## 8. 自审（Q1–Q12）

**Q1 为什么模板不挂「设备类型 / 工位 / 产线」？**
`base_equipment` 没有类型主数据（只有 `model` 自由文本）。挂工位更不对——点检对象是设备本身。挂设备最直接，一台设备多套模板（班前/周末）已经能表达现实。

**Q2 不给项目加「数值 + 上下限」会不会太浅？**
会浅，但这是刻意的。数值化立刻要：单位/量具主数据、采样次数、判异规则（越界/趋势/连串），那是 SPC 的活，`qua` 模块已有单值控制图与 Cp/Cpk。两套「合格率」并存是 AGENTS 坑 62 的同款错误。等有人真的拿量具数值来要功能再说。

**Q3 结果为什么要有 `NA`？只有 OK/NG 不够吗？**
不够。「这台设备今天没装那个附件」这种行必须能表达，否则人只能选 OK（假数据）或留空（提交被拦）。`NA` 参与「已填」判定但不计入 `ng_count`。

**Q4 `shift_code` 为什么不做外键到 `base_calendar_shift`？**
点检单是现场留痕，历史意义大于配置一致性。日历改班次（比如把 08:00 班改成 07:30）不该让三个月前的点检单变成「非法班次」。存字符串快照，前端下拉从当前日历班次取候选即可。

**Q5 唯一索引为什么包 `COALESCE(shift_code,'')`，而不是干脆要求 `shift_code NOT NULL`？**
很多小厂不排班（一天一张），强制班次会逼人瞎填。`COALESCE` 让「无班次」也能幂等。代价：`shift_code=''` 与 `NULL` 视为同一班次——这正是想要的。

**Q6 提交后为什么连备注都不能改？**
点检的价值是「当时看到什么」。允许事后补备注，等于允许事后编记录。要补充信息走维修任务或下一班。

**Q7 NG 转任务为什么不是「自动」而是「人点一下」？**
`NG` 不代表要修（可能只是要清洁、要加油、要报备）。自动开任务会让维修队列里堆满「其实擦一下就好」的单子，反而掩盖真故障。人点一下是**责任确认**，与 M38「不预生成任务」同一取舍。

**Q8 转出来的维修任务为什么不用 `PREVENTIVE`？**
`PREVENTIVE` 专指「计划保养」（M38 里它同时表示「来自计划，完成要回写 `last_done_date`」）。点检 NG 是**非计划**的，用 `CORRECTIVE`（`planId=null`）才不会污染计划的完成日。

**Q9 一天同一班次只允许一张，现场想补录第二张怎么办？**
删掉草稿重开；已提交就说明这一班已经点过了，再点应记在备注或走维修任务。允许同班多张会让「这一班到底点没点」变得要数数才能回答。

**Q10 `ng_count` 冗余会不会不一致？**
它只在 `submit` 一次写入，此后单据不可改；`convertToTask` 不改 `ng_count`（NG 数不因转任务而变），所以不会漂移。列表筛选省一次 join，值这个冗余。

**Q11 顺手改 M38 的单号生成，会不会把已经跑绿的东西改坏？**
改动是「count→max 且含已删除」，语义上更严格（只会更大，不会更小），单号唯一索引在真机已核对无重复。`MaintTaskTest` 与 `MaintPlanTest` 必须重跑，这是这次改动的回归门槛。

**Q12 为什么不在点检单上加「点检人」字段？**
同 M38 的取舍：base 模块类路径上没有 framework，拿不到 `SecurityUtils`。执行人取审计字段 `updated_by`（`MetaObjectHandler` 自动填），表里不加列。

---

## 9. 本期不做（明确列出，避免下次反复讨论）

- 点检**路线**（一次跑多台设备、按产线成批开单）
- 检查项**数值 + 上下限 + SPC 判异**、量具/单位主数据
- 点检单**审批流**、NG 超阈值自动通知（邮件/企微/安灯）
- 点检**报表与合格率看板**（本期只给 `only=NG_UNHANDLED` 过滤）
- 附件/照片、语音录入、条码/NFC 打卡确认「真的到现场了」
- `SUBMITTED` 单的作废/红冲（要改就下一班重做）
- 从点检 NG 直接开 `wo_exception_event`（Q3/D7 已说明理由）
- 模板版本表（改模板不影响历史靠结果行快照，不需要版本号）

---

## 10. 交付记录

**落地清单（迁移 V50 + base 模块 + 前端两页）**

| 层 | 文件 | 说明 |
|----|------|------|
| 迁移 | `V50__equipment_pointcheck.sql` | 四张表 + `uk_check_tpl_name` / `uk_check_item_seq` / `uk_check_sheet_one_per_shift` / `uk_check_sheet_doc_no`；同批 `uk_maint_task_doc_no` |
| 实体 | `base/entity/CheckTemplate`、`CheckItem`、`CheckSheet`、`CheckResult` | 结果行存项目快照；模板/单据带展示字段（设备编码/名称/项目数/`ngUnhandled`） |
| Mapper | `CheckTemplateMapper`、`CheckItemMapper`、`CheckResultMapper`、`CheckSheetMapper` | 仅 `CheckSheetMapper` 有 `@Select maxSeqIncludingDeleted` |
| 服务 | `CheckTemplateService(+Impl)`、`CheckSheetService(+Impl)` | 模板整单替换项目、生成快照、提交校验、NG 转任务 |
| 控制器 | `CheckTemplateController`、`CheckSheetController` | 模板含 `GET /enabled`、`POST /{id}/sheets`；单据含 `PUT /{id}/results`、`POST /{id}/submit`、`DELETE /{id}`、`POST /{id}/results/{resultId}/task` |
| DTO | `base/dto/CheckResultInput` | `(id, result, remark)`，保存结果只改这两列 |
| 改既有 | `MaintTaskServiceImpl.nextDocNo`、`MaintTaskMapper` | 单号改「含已逻辑删除取 max」（`MT` 与 `PC` 同款），并把 `MaintTask` 计数式取号一起去掉 |
| 前端 | `views/base/CheckTemplate.vue`、`CheckSheet.vue`；`api/base.ts`（`checkTemplateApi` / `checkSheetApi`）；`router/index.ts` 两条路由；`layout/Index.vue` 侧栏两项 | 权限码沿用 `base:maint`，**不新增权限种子** |

**测试实跑（13 例，真实 PostgreSQL 18 / Testcontainers）**

`CheckTemplateTest`（5）：项目按 seq 升序 + `required` 默认 TRUE + 设备编码回填 / 同设备同名被拒、不同设备同名放行 / 项目名为空与模板内重名被拒 / 编辑整单替换（旧行逻辑删除、seq 从 1 重排、`shiftCode` 可清空）/ 模板停用后不能生成、历史单仍可查。
`CheckSheetTest`（8）：生成把项目名/判据/必检位快照进结果行且改模板不影响历史单 / 一天一班一张（换班次、换日期放行；草稿删掉后可重开且单号继续往下走）/ 草稿保存结果可反复改、非法结果值被拒 / 必检项留空被点名拦下、`NA` 算填了 / `NG` 无备注被拦 / 提交算 `ng_count` 且提交后保存、再提交、删除全被拒 / NG 转 `CORRECTIVE` 任务（`planId` 空、备注带点检单号）+ 重复转与 OK 行转均被拒 / `only=NG_UNHANDLED` 只返回「已提交 + 有 NG + 还有没转任务的行」，草稿 NG 不算。

**真机验收（18081 + PG16 容器 `yichen-mes-postgres`）**

EQ-PC-01 建模板「班前点检」（油位/气压/异响三项，默认班次 08:00）→ 生成 `PC202612230001`（DRAFT，3 条结果行全空）→ 填 OK / NG（备注「气压 0.3MPa，低于下限」）/ NA → 提交（`ngCount=1`、`ngUnhandled=true`、`submittedAt` 有值）→ NG 转出 `MT202612230004`（CORRECTIVE、`planId=null`、title「气压」）→ 重复转返回 `30003 该项已转过维修任务（MT202612230004）` → 同设备同日期同班次再生成返回 `10001 已有在途点检单` → `only=NG_UNHANDLED` 归零 → 保养任务页 `taskType=CORRECTIVE` 能看到 `MT202612230004`。

**浏览器回归**：`yichen-drama/e2e/mes39-pointcheck.mjs`，34 项断言全过（0 pageerror / 0 `code≠0`），截图 `mes39-00-sidebar` ~ `mes39-10-maint-task`。覆盖：侧栏两个入口 → 按编码过滤选中设备建模板（3 个项目行）→ 生成点检单自动跳列表 → 填写（必检项留空被拦、NG 无备注被拦）→ 提交二次确认 → 查看态只读（无下拉、无保存/提交按钮）→ NG 转维修并回写 `MT` 单号 → 「只看异常未处理」清零 → 保养任务页出现该 CORRECTIVE 任务（待执行、来源计划空）。

**全量回归**：76 类 584 例、0 失败 0 错误（新增 13 例全部在内；此前 M38 基线 74 类 571 例）。同机另有仓库在跑集成测试、其清理脚本会删全局 testcontainers 容器，batch 2/5/6/7/9 触发过 `postmaster exit` 类假失败，各重试一次后通过。

**已知限制（与本设计 §9 一致）**：不做点检路线/成批出单、数值上下限与 SPC 判异、量具与单位主数据、审批流、NG 超阈值通知、点检报表与合格率看板、附件/照片/扫码打卡、`SUBMITTED` 单作废红冲、模板版本表。点检单「提交后不可改」是刻意的：要改只能删草稿重开，已提交的异常靠维修任务闭环。
