# 易宸 MES（yichen-mes）

> 面向离散制造中小工厂的开源制造执行系统 · 工单执行 / 批次追溯 / 质量检验
> 技术栈：Java 17 / Spring Boot 3 / Vue 3 / PostgreSQL / Redis
> 许可证：Apache-2.0

## 名称寓意

宸，北极星之位、众星共之——寓意制造现场的执行中枢：计划从上贯达，现场数据从下汇聚于一点。与 `yichen-erp`、`yichen-pay` 为姊妹项目。

## 快速开始

### 1. 启动基础设施（PostgreSQL / Redis）

```bash
docker compose up -d
```

### 2. 启动后端

需要 JDK 17+：

```bash
mvn clean package -DskipTests
java -jar yichen-mes-admin/target/yichen-mes-admin-0.1.0-SNAPSHOT.jar
```

启动后验证：

- 健康检查：`http://localhost:18081/api/v1/health`
- 接口文档：`http://localhost:18081/doc.html`

### 3. 带 Demo 数据启动（推荐首次体验）

首次启动加一个参数，会自动播种一个完整机加工车间（工厂模型 / 工艺路线 / 工单 / 检验 / 批次谱系），三大闭环直接可见：

```bash
YICHEN_MES_ADMIN_PASSWORD='Your@Pass123' \
  java -jar yichen-mes-admin/target/yichen-mes-admin-0.1.0-SNAPSHOT.jar \
  --yichen.mes.demo.enabled=true
```

登录后在「批次追溯」查看成品批次的正反向谱系，或访问工位端 `http://localhost:5174/pda` 扫码/报工。

### 4. 跑测试（真实 PostgreSQL，需要 Docker Desktop）

```bash
mvn test        # Testcontainers 起 postgres:18-alpine + Flyway 建表，173 个测试全绿
```

完整部署说明（环境变量、PDA、生产提示、FAQ）见 [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md)。

## 当前进度（M6 报表看板）

- [x] 项目规划与领域设计文档（规划 / 领域模型 / 状态机 / ERP 对接契约）
- [x] Maven 多模块骨架（11 个模块）
- [x] 通用基础：Result / ErrorCode / BusinessException / BaseEntity
- [x] 框架底座：JWT、Security、多租户拦截、全局异常、MyBatis-Plus 配置
- [x] 启动模块：application.yml、Flyway V1~V13、健康检查接口
- [x] docker-compose（PG 15433 / Redis 16380）、CI
- [x] 平台底座：用户/角色/权限、JWT 登录、`/auth/me` 权限码
- [x] 工厂建模：厂区/车间/产线/工位/设备 CRUD
- [x] 工艺路线：路线/工序/作业步骤 CRUD、版本守卫（ACTIVE 不可改、需归档）
- [x] 前端工程：登录、主框架、工作台、角色/厂区/工艺路线页面（Vue 3 + TS）
- [x] **M2 工单执行闭环**：工单状态机、下达展开工序任务、派工/开工/报工/工序完工（数量级联）、
      异常挂起/恢复、工单完工 + Outbox 事件（Flyway V5）
- [x] 前端工单页面：列表/筛选/新建、状态操作、工序任务抽屉（派工/开工/报工/完工）、异常挂起与恢复
- [x] **M3 批次追溯闭环**：批次台账状态机与数量不变量、谱系 DAG、正反向追溯与谱系图、
      工单完工事件联动生成成品批次并闭合谱系链（Flyway V6/V7）
- [x] 前端批次追溯页面：台账、产出/消耗、正反向追溯与谱系图
- [x] **M4 质量检验闭环**：检验计划/检验单/检验项/NCR、判定规则、FAIL 自动生成 NCR、
      必检工序完工守卫、REWORK 复检与返工任务闭环（Flyway V8）
- [x] 前端检验管理页面：检验单全流程 + NCR 处置闭环
- [x] **M5 MVP**：Demo 数据播种器（真实 Service 跑通三大闭环、幂等、开关控制）、
      PDA 工位端（扫码追溯 + 待办任务 + 报工）、工作台真实统计、部署文档与快速开始
- [x] **M6 报表看板**：车间看板（今日/区间产量、良率、在制、计划达成率、检验合格率、未关 NCR）、
      产量趋势、OEE 三率（可用性/性能/质量）、SPC 单值控制图与 Cp/Cpk（Flyway V10）；
      前端深色大屏看板 + OEE/SPC 分析页（ECharts 按需引入）
- [x] Demo 数据扩展：7 天历史工单 + 停机事件 + 检验实测值序列，看板/OEE/SPC 开箱即有真实曲线
- [x] **M7-C 物料主数据缓存**：`md_material` 只读快照 + 增量水位同步（ERP `base/materials`）+ 领料页物料远程搜索下拉与「同步物料」入口
- [x] **M7-B 领料发料出库**：领料单（`MR` 单号，DRAFT→ISSUED）+ 发料确认扣批次写谱系 + `MATERIAL_ISSUED` 逐行推 ERP `inventory/outbound` + 「领料发料」页面
- [x] **M8-B1 制造 BOM 主数据**：`/base/bom` 头行同表单、DRAFT→ACTIVE→ARCHIVED、复制新版本、发布校验（自环/重复组件/用量/损耗率）+ 环检测 + 同产品 ACTIVE 唯一（30029）
- [x] **M8-B2 工单 ↔ BOM 联动**：工单创建自动带出 ACTIVE BOM（`bom_id`）、`GET /execution/orders/{id}/material-suggest` 按 BOM 算领料建议（`qtyPer×planQty÷baseQty×(1+lossRate)`）、领料页「按 BOM 生成明细」+ ERP 结存/缺口列（ERP 不可用时显示"库存未知"，不阻断）
- [x] **M8-B3 物料齐套校验**：`GET /execution/orders/{id}/shortage-check` 按 BOM 算需求、比对 ERP 结存返回 `ready/unknownCount/lines`（未知库存不算缺料）；`release` 非齐套抛 `30032`，`force=true` 生成 `MATERIAL_SHORTAGE` 异常事件后强制下达；工单页「齐套 / 下达」弹窗（缺料只给强制下达 + 二次确认）
- [x] **M8-C BOM 倒冲领料**：BOM 行「倒冲」开关，末工序报工后按产出自动扣料（复用领料单链路，生成 `MB` 单）；批次 FEFO 选批、库存不足部分扣并记 `BACKFLUSH_SHORTAGE` 异常；失败不阻塞报工，工单抽屉可查倒冲流水并补倒冲
- [x] **M8-A Outbox 运维页**：`/system/outbox`「事件投递」——按状态/主题/关键词查事件、看完整载荷、单条/批量重投（仅 FAILED/DEAD 可重置，SENT/NEW 拒绝 30028）
- [x] **M8-F 完工回写带质检状态**：`WO_COMPLETED` 载荷带 `qualityStatus/inspectionNo`（优先 FINAL 检验单），ERP 入库流水落 `quality_status/inspection_no`，库存台账流水抽屉可见「合格/让步接收/不合格/未检验」标签；不合格品照常入账、只做标记
- [x] **M8-D 倒冲差异补领**：缺料倒冲只扣到能扣的量，库存到位后按工单累计缺口补扣（`POST /execution/backflush/{id}/supplement`），生成新 `MB` 单、补齐置 `DONE`、累计不超 BOM 总需求
- [x] **M7-D 补全 按行部分退料**：`RT` 退料单一次过账，累计退量封顶实发、回补原批次并写 RETURN 谱系，ERP 按 `MATERIAL_RETURNED` 入库；已有退料的领料单禁止整单红冲（30035）
- [x] **M7-D 领料红冲**：`ISSUED → REVERSED`，同事务回补批次（写 RETURN 谱系边）+ `MATERIAL_RETURNED` 反向入库，幂等键 `MR:<单号>:<行号>:RET`
- [x] **M11-A 跨工单净需求与采购建议**：`GET /execution/requirements` 汇总未完工工单的采购件需求（只算成品下的直接采购件，半成品归它自己的工单），扣已发料与 ERP 结存得净需求与建议采购金额；支持状态/计划开工日筛选、只看缺料、导出 CSV；页面「需求汇总」
- [x] **M11-C 净需求一键生成请购单**：需求汇总页「生成请购单」把净需求 > 0 的行经 ERP 开放平台推成采购申请（`source_type=MES`、`external_no=RP` 批次号、幂等键=批次号），`req_purchase_push` 留批次与载荷快照，失败可同批次重试、成功批次再点不重复建单；库存未知的行不推
- [x] **M12-B 净需求扣采购在途**：建议采购量 = 未出库需求 − ERP 结存 − 采购在途（已审核 PO 未收货 + 未转单请购），页面加「在途（未到货）」列与「在途可补 / 在途未知」结论；在途查不到时宁可不下单，不重复采购
- [x] **M12-A 采购执行进度回查**：需求汇总页「最近的推送」加三列——ERP 状态（草稿/待审批/已审批/已转单/已关闭/查无此单）、采购订单号、入库进度（已入库 / 请购数量）；打开页面时按批次号一次批量回查 ERP，查询失败只显示「状态未知」不阻断列表，进度不落库（ERP 为权威）
- [x] **M11-D 重复推送防呆**：当天已成功推过**完全相同的明细快照**时直接复用批次（提示「今日已推送过相同明细…未重复建单」），库存或需求变动导致快照不同则照常新建；配合 ERP 侧放开的「作废」口径，误点不再产生无法回收的请购单
- [x] **M10-B 多级 BOM 展开 + 半成品子工单**：`GET /base/boms/{id}/explode` 按数量逐层算累计需求（损耗逐层累乘、自制/采购自动判定、成环拦截）；`POST /execution/orders/{id}/sub-orders` 递归为自制半成品生成子工单并落 `parent/root/bom_level` 父子树，同父同件幂等、`replan` 只重算未开工子单；BOM 页「多级展开」抽屉、工单页「展开子工单」结果弹窗与 `L0/L1` 层级列
- [x] **M10-A 组件投入工序 + 按工序倒冲**：BOM 行可指定「投入工序」（未引用路线不允许指定），倒冲从「末工序一次扣全部组件」改为**谁报工扣谁**——中间工序的组件在中间扣、没挂工序的仍归末工序，任何工序报工达标都触发；BOM 页行内下拉 + 详情工序列，中间工序报废不再让组件永不扣
- [x] **M9-B 设备实时 OEE（采集口径）**：采集 `STATE` 信号落 `dev_state_span` 区间（同状态不切碎片、状态变化首尾相接），报表新增 `/report/equipment-oee` 与 `/report/equipment-spans`——按 ISO 22400 用真实运行/停机时间算可用性，另有时间利用率暴露长期空转，OEE 页可切「工单口径 / 设备口径」对照
- [x] **M9-A 工位数据采集网关**：`/api/v1/openapi/collector/signals` 设备 HMAC 签名推 `COUNT/SCRAP/STATE` 信号 → 原始流水幂等落库 → 按设备/工位匹配在制任务聚合成桶 → 达批量或超时**自动生报工单**（超产拒绝不死循环）；`STATE=DOWN` 自动开停机异常、恢复自动关；「设备接入」页管理密钥（明文只显示一次）与信号流水
- [x] **M7-A ERP 完工回写**：HMAC 签名客户端 + Outbox 投递器（指数退避、不可恢复错误置 DEAD），
      工单完工自动入库 ERP（幂等键按工单号，重投不重复入库）；见 `docs/erp-integration.md` 第 8 章

## 项目结构

```
yichen-mes/
├── pom.xml                        # 父 POM
├── yichen-mes-common/             # 通用：统一响应、异常、基类
├── yichen-mes-framework/          # 框架：JWT、Security、多租户、全局异常
├── yichen-mes-system/             # 平台底座：用户、角色权限
├── yichen-mes-base/               # 工厂建模、工艺路线
├── yichen-mes-execution/          # 工单执行
├── yichen-mes-quality/            # 质量检验
├── yichen-mes-trace/              # 批次追溯
├── yichen-mes-report/             # 报表看板：车间看板、OEE、SPC
├── yichen-mes-collector/          # 工位数据采集网关：设备信号 → 自动报工
├── yichen-mes-openapi/            # ERP 集成（二期）
├── yichen-mes-admin/              # 启动模块
├── docker-compose.yml
└── docs/                          # 规划、领域模型、状态机、ERP 对接、ADR
```

## 端口规划

| 服务 | 端口 | 备注 |
|------|------|------|
| PostgreSQL | 15433 | ERP 用 15432 |
| Redis | 16380 | ERP 用 16379 |
| 后端 | 18081 | ERP 用 18080 |

## AI 开发指南

给 AI 编程助手（Claude / WorkBuddy / Trae / Cursor / Copilot）：开发前请先完整阅读 [`AGENTS.md`](AGENTS.md)。

## 开发规范

1. 模块化单体，不做微服务；
2. 金额一律 `BigDecimal` / `DECIMAL(18,4)`，禁用 `double`；
3. 业务表继承 `BaseEntity`（租户 + 审计 + 乐观锁 + 逻辑删除）；
4. 表结构变更只走 Flyway，禁止手工改库；
5. 提交遵循 Conventional Commits。

详细规划见 [`docs/开源MES系统规划.md`](docs/开源MES系统规划.md)。
