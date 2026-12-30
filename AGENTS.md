# AGENTS.md — 易宸 MES AI 开发指南

> 本文件面向 AI 编程助手（Claude/WorkBuddy/Trae/Cursor/Copilot 等）。
> 请在开始任何开发工作前**完整阅读本文件**，遵守其中的规范与约定。

## 1. 项目是什么

**易宸 MES（yichen-mes）**：面向离散制造中小工厂的开源制造执行系统，以「工单执行 + 批次追溯 + 质量检验」三大闭环为核心。
- 中文名：易宸 MES；仓库名 `yichen-mes`；Java 包名前缀 `com.yichen.mes`
- 与 `yichen-erp`、`yichen-pay` 为姊妹项目，共用品牌与开发约定
- 详细文档：`docs/开源MES系统规划.md`、`docs/domain-model.md`、`docs/state-machine.md`、`docs/erp-integration.md`、`docs/benchmark-alignment.md`（与 SAP/Oracle/用友/金蝶/Odoo 的概念映射，家族级）

### 核心原则（不可妥协）

1. **模块化单体，不做微服务**——模块间通过 Maven 依赖协作；
2. **多租户隔离**——所有业务表带 `tenant_id`，由 MyBatis-Plus 拦截器自动拼接，业务代码**不要**手写 tenant_id 条件；
3. **金额一律 `BigDecimal` / `DECIMAL(18,4)`，绝对禁止 `double`/`float`**；数量用 `DECIMAL(18,4)`；
4. **表结构变更只走 Flyway**（`yichen-mes-admin/src/main/resources/db/migration/`），禁止手动改库；测试跑同一套迁移（Testcontainers 起真实 PG），**不再有 schema.sql**；
5. **所有业务实体继承 `BaseEntity`**（雪花 ID、tenant_id、version 乐观锁、审计字段、deleted 逻辑删除）；
6. **状态迁移以代码白名单为准**，文档与代码不一致时以代码为准并修正文档；
7. **跨系统集成走 Outbox**，不在主事务内直接调用 ERP；
8. **设计对标主流**：对象/术语/单据语义对齐 SAP、Odoo 等（见 `docs/benchmark-alignment.md`），只对齐中小离散制造的核心流程，不追功能广度与配置化；新组件设计文档必写「对标基线」小节。

## 2. 技术栈

| 层 | 技术 | 版本 |
|----|------|------|
| 后端 | Spring Boot + Spring Security + JWT(jjwt) | 3.2.5 |
| ORM | MyBatis-Plus | 3.5.5（不要升级到 3.5.17+，见踩坑） |
| 数据库 | PostgreSQL | 16+ |
| 缓存 | Redis | 7 |
| 迁移 | Flyway | - |
| 接口文档 | knife4j | `http://localhost:18081/doc.html` |
| 前端 | Vue 3 + TypeScript + Element Plus + Pinia + Vite | PDA 扫码端 |
| 许可证 | Apache-2.0 | 待与家族统一确认 |

## 3. 工程结构

```
yichen-mes/
├── pom.xml                    # 父 POM（依赖管理、编译参数）
├── yichen-mes-common/         # Result/ErrorCode/BusinessException/BaseEntity
├── yichen-mes-framework/      # JWT、Security、MyBatis-Plus、多租户、全局异常
├── yichen-mes-system/         # 平台底座：用户、角色权限（已实现）
├── yichen-mes-base/           # 工厂建模、工艺路线、制造 BOM（已实现）
├── yichen-mes-execution/      # 工单、派工、报工、异常、Outbox（已实现）
├── yichen-mes-quality/        # 检验计划、检验单、NCR（已实现）
├── yichen-mes-trace/          # 批次、谱系、追溯（已实现）
├── yichen-mes-report/         # 车间看板、OEE、SPC（已实现）
├── yichen-mes-collector/      # 采集网关（空壳，二期独立部署）
├── yichen-mes-openapi/        # ERP 集成适配（ERP 主数据拉取 + 完工/领料回写）
└── yichen-mes-admin/          # 启动模块：配置、Flyway、健康检查
```

**依赖方向**：admin → 业务模块 → framework → common。业务模块之间不直接互相依赖，跨模块调用走接口/领域事件（如「完工」事件触发 trace 更新）。

## 4. 代码规范

### 后端
- 包结构（每个业务模块统一）：`entity / mapper / service / service.impl / controller / dto`
- Controller 只做参数校验与编排，业务逻辑在 Service；异常一律抛 `BusinessException(ErrorCode, "消息")`
- 统一响应：`Result<T>` = `{code, message, data, traceId}`，成功 code=0
- 错误码分段：10000-19999 通用 / 20000-29999 平台 / 30000-39999 业务 / 40000+ 集成
- 数据库命名：`snake_case`；表名前缀按模块：`sys_` / `base_` / `exe_` / `qua_` / `tra_` / `rpt_`
- 每张业务表必有：`id BIGINT PRIMARY KEY`（雪花）、`tenant_id`、`version`、审计字段、`deleted BOOLEAN`

### 前端
- 页面放 `src/views/<模块>/`，API 封装放 `src/api/`，统一走 `request.ts`（自动带 token、统一错误提示）
- 路由与侧边菜单：菜单项的 `meta.permission` 填权限码，渲染时与 `/auth/me` 返回的 `permissionCodes` 求交集
- 样式令牌、表格/弹窗口径、UI 自动化回归见 §22（2026-12-29 前端视觉体系化）

### 多租户细节
- 租户拦截器忽略清单在 `TenantLineHandlerImpl.IGNORE_TABLES`：目前 `sys_tenant`、`sys_permission`、`sys_user_role`、`sys_role_permission`
- **新增全局表（不带 tenant_id）必须加入忽略清单**，否则 SQL 会报"column tenant_id not exist"
- 启动期/跨租户操作用 `InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build())`，用完必须 `clearIgnoreStrategy()`

## 5. 如何运行

```bash
# 1. 基础设施（需要 Docker Desktop 已启动）
docker compose up -d postgres redis

# 2. 后端（端口 18081）
mvn spring-boot:run -pl yichen-mes-admin
# 健康检查：http://localhost:18081/api/v1/health
# 接口文档：http://localhost:18081/doc.html

# 3. 测试（跑真实 PostgreSQL 18，需要 Docker Desktop 已启动）
mvn test    # Testcontainers 起库 + Flyway 建表，跑完自动销毁
```

**一键部署（Docker 全栈）**：`cp .env.example .env` 改三个必填（`POSTGRES_PASSWORD`/`YICHEN_MES_JWT_SECRET`/`YICHEN_MES_ADMIN_PASSWORD`）→ `./deploy.sh up`；前端 8081、后端 18081。生产栈用 compose 项目名 `yichen-mes-prod` + 数据卷 `yichen-mes-pgdata-prod`（PG18），不动开发容器 `yichen-mes-postgres`。设计见 `docs/deploy-design.md`。

**端口规划（本机多项目共存，全部只绑 127.0.0.1）**：
| 服务 | 端口 |
|------|------|
| PostgreSQL | 15433（ERP 用 15432） |
| Redis | 16380（ERP 用 16379） |
| 后端 | 18081（ERP 用 18080） |
| 前端 | 5174（ERP 用 5173） |

## 6. 已知踩坑（重要，避免重复踩）

1. **本机 Java 25 编译**：Lombok 必须用 1.18.38+（父 POM 已覆盖，勿降级）
2. **父 POM 未继承 spring-boot-starter-parent**，compiler 插件显式开启了 `-parameters`（缺了它 `@RequestParam` 直接 500）——不要删
3. **MyBatis-Plus 3.5.5**：`DbType` 枚举是 `POSTGRE_SQL`（不是 POSTGRESQL）；跨租户用 `InterceptorIgnoreHelper`
4. **401 JSON 响应**必须设 `setCharacterEncoding("UTF-8")` + `APPLICATION_JSON_VALUE`，否则中文乱码
5. **密码安全**：创建用户密码必填 + BCrypt 加密；任何查询返回前把 password 置 null；更新接口禁止覆盖密码字段；**任何文档/代码不得提交明文密码**
6. **测试库与生产同源（M13-B 已解决）**：`schema.sql` 已删除，测试继承 `com.yichen.mes.support.PostgresIntegrationTest`（Testcontainers `postgres:18-alpine` + Flyway），加表只写迁移脚本；需要 MockMvc 的类自行声明 `@SpringBootTest`（MOCK）覆盖基类的 RANDOM_PORT；依赖 `@BeforeAll` 播种的类覆盖 `keepDataBetweenTests()` 返回 true
7. **业务错误码是五位数字，不能和 HTTP 状态码比大小**：`code >= 500` 会把 40001/30001 判成 5xx 可重试，导致幂等冲突/库存不足被反复重投；HTTP 5xx 用 `statusCode.is5xxServerError()` 判断，业务码只认白名单（40002、10005）
8. **定时任务没有租户上下文**：Outbox 投递器必须先用 `InterceptorIgnoreHelper` 跨租户扫描，再逐条 `TenantContext.setTenantId(event.tenantId)`，最后 `clear()`；否则查不到事件或写错租户
9. **新增迁移前必须 `ls | sort -V` 看最大版本**：`ls` 的字典序会把 V6 排在 V13 后面，肉眼容易误判；本轮 `V13__material_return.sql` 就和已存在的 `V13__material_cache.sql` 撞号（已改 V14）。Flyway 遇到同版本两个脚本会启动失败
10. **测试共用一个真实库（M13-B 起）**：基类每个用例前 `TRUNCATE` 全部业务表（保留 sys_* 种子），投递器/领料类用例不用再手工清表；但**不要依赖上一个用例留下的数据**，除非显式覆盖 `keepDataBetweenTests()`
11. **模块依赖方向固定为 trace → execution**：执行域要用批次台账时不能反向依赖，只能声明端口接口（`execution.trace.MaterialConsumePort`）由 trace 实现，否则 cyclic dependency 编译期就挂
12. **macOS 没有 `setsid`**：后台起服务用 `nohup ... &` 或工具的后台执行；`kill` 优雅停机可能拖很久，端口还在就用 `lsof -t` 拿 PID 后 `kill -9`
13. **雪花 ID 按值域决定是否转字符串**：`JacksonConfig` 只在 |值| > 2^53-1 时输出字符串，安全范围内仍是数字。**不要图省事全部转字符串**——`IPage.total`、`version` 会变成 `"3"`，Element Plus 的 `:total` 收到 string 直接告警且翻页算错。改这段配置必须同时跑 `HttpE2ETest`（断言 id 是字符串）
14. **前端 ID 一律用 `el-input`，不能用 `el-input-number`**：数字控件会把 19 位 ID 转成 JS Number，静默截断成 `9007199254740991`，后端报"物料/工单不存在"，现场极难定位。数量、优先级等真数值字段才用数字控件
15. **页面里的 `try` 必须有 `catch`**：只有 `try/finally` 时后端业务错误会冒成 `unhandledrejection`（控制台 `pageerror: Object`），浏览器回归会判为前端异常。统一写法 `catch { /* 请求拦截器已统一提示 */ }`
16. **继承 `BaseEntity` 的实体，DDL 必须逐列对齐**：`doc_no`、`status` 这类"看起来用不到"的基类字段如果没有建列，MyBatis-Plus 生成的 SELECT 会直接报 `Column "DOC_NO" not found`。`md_material` 就踩了这个坑（V13 补列 + 测试 schema 同步）
17. **测试库里清表不要用逻辑删除**：`mapper.delete(wrapper)` 只把 `deleted` 置 true，已删行再次置 true 会撞测试库的唯一索引（生产是 `WHERE deleted=FALSE` 的部分索引，所以只在测试里暴露）。统一用 `JdbcTemplate` 物理 `DELETE`
18. **`updateById` 跳过 null**：把 `next_retry_at` 置空（重投清退避）时 `updateById` 静默不写，必须再补一次 `lambdaUpdate().set(列, null)`。Outbox 重投首版就因此让事件干等到原退避时间
19. **容器时区是 UTC，psql 的 `now()` 比本地早 8 小时**：手工造"未来重试时间"要用 `now() + interval '10 hours'` 才等价本地 +2h；按本地直觉写 `+1 hour` 实际是过去时间，投递器会立刻把事件捡走，联调现象会看不懂
20. **PostgreSQL `LIKE` 区分大小写**：`like(Material::getCode, kw)` 生成的 `LIKE '%mes%'` 查不到 `MES-E2E-001`。现场习惯小写搜索，统一用 `LOWER(col) LIKE LOWER(?)`
21. **ERP 读接口要单独授 scope**：MES 开放应用默认只有 `inventory:write,base:read`，调 `/open/v1/inventory/stocks` 返回「无权限访问」。新增读能力时先补 `sys_open_app.scopes`（如 `inventory:read`），否则协议全对、业务全挂
22. **ERP 签名校验依赖 Redis（nonce）**：Redis 容器停机时所有开放接口 503「签名校验服务暂不可用」；且 ERP 进程若在 Redis 恢复前启动过，Lettuce 不会自愈，必须重启 ERP 进程。联调顺序：先起 `yc-redis`/`yichen-postgres`，再起 ERP，最后起 MES
23. **`pageNum` 这类 ref 不能直接塞进请求参数**：`api.list({ pageNum, pageSize })` 会把 ref 对象序列化成 `pageNum=[objectObject]`，后端 `Integer` 解析失败统一转 `10005 系统错误`，页面看起来"列表空 + 报系统错误"。写 `pageNum.value`。本仓一次扫出 5 处（工单、`CrudList`（厂区/工艺路线共用）、批次追溯、检验、角色），新增列表页时先搜 `pageNum,`
24. **`sys_role` 表漏 `doc_no` 是历史坑（V17 补）**：角色实体继承 `BaseEntity`，但 V1 建表时没建 `doc_no`，角色页一直 500 直到补齐。**新建继承 `BaseEntity` 的实体前，先 `information_schema.columns` 对一遍基类列**（id/tenant_id/doc_no/status/version/审计/deleted/remark）
25. **倒冲挂在报工事务的 `afterCommit` 上，测试方法不能加 `@Transactional`**：加了就永不提交，倒冲一条都不会跑，断言会看到「报工成功但没扣料」。清表仍用 `JdbcTemplate` 物理 DELETE，靠测试方法自身无事务保证提交
26. **ACTIVE BOM 只读，改倒冲开关必须走「复制新版本 → 改 → 归档旧版 → 发布」**：直接 PUT 生效 BOM 会被 30031 拒；发布新版本前也得先归档同产品旧 ACTIVE（否则 30029）。真机演倒冲时别指望改一下老 BOM 就生效

27. **`report()` 超产的异常会毒化外层事务**：采集冲账里若给 `flush` 加 `@Transactional`，超产抛出的 `QTY_OVERFLOW` 会把该事务标成 rollback-only，即使 `catch` 住，提交时仍抛 `UnexpectedRollbackException`。冲账方法**不要叠加事务**，让 `report()` 用自己的事务；桶清零失败靠 `clientRef` 幂等在下一轮重报时兜住
28. **清桶清零必须 `lambdaUpdate().set(字段, null)`**：`updateById` 跳过 null，`first_signal_time` 会留旧值，导致之后每条信号都判定「已超时」，一件一张报工单（本机实测把 1 张变成 2 张）
29. **采集过滤器不能被 Spring Boot 自动注册成全局 Filter**：`@Component` 的 `Filter` 会被 Boot 注册到所有请求上，连管理端 JWT 请求都要过 HMAC 校验。必须再声明一个 `FilterRegistrationBean.setEnabled(false)`，让它只在 `@Order(1)` 安全链里生效
30. **定时任务会在测试里抢数据**：`CollectorFlushJob` 每 30 秒捞「首信号超 60 秒」的桶，与用例手动构造的超时场景抢同一批数据。测试 profile 里把 `yichen.mes.collector.flush-interval-ms` 调到 3600000
31. **测试里自造检验单要清表 + 用不撞号的单号**：检验单号是「QI+日期+当日序号」按 count 取号，`FinishedGoodsQualityTest` 直接 JDBC 插入固定号后若不清理，后面的 `QualityFlowTest` 取号就会撞唯一索引（`uk_qa_inspection_order_doc_no`）。`@AfterEach` 必须 `DELETE FROM qa_inspection_order`，固定号也别落在 `0001..000n` 区间
32. **ERP 前端 dev 端口不是 5173**：本机 5173 被「易宸短剧」占用，ERP UI 实际跑在 **5176**；写浏览器回归脚本前先 `curl / | grep title` 确认端口，否则登录页选择器全对也会超时

32. **PG 不接受「参数为 NULL 的类型推断」**：`AND (:equipmentId IS NULL OR col = :equipmentId)` 在 H2 里跑得通，PG 会报 `could not determine data type of parameter $N`。可选筛选参数必须 `addValue("equipmentId", equipmentId, java.sql.Types.BIGINT)` 显式给类型——这类问题只在真机暴露，H2 测试永远绿
33. **开区间不要「顺延」**：`dev_state_span` 的 `end_time IS NULL` 本身就是开区间，同状态重复上报写 `end_time` 等于闭合，下一次同状态又会新开，切出碎片。同状态信号一律 no-op
34. **闲置不计入可用性是 ISO 口径，但要另给时间利用率**：`planned = 运行 + 停机`，设备一天只跑 8 分钟可用性仍是 100%，因此 `EquipmentOeeRow` 额外输出 `utilization = run / 窗口`，页面单独一列，否则报表会给出乐观假象
35. **测试夹具编号必须独占号段**：`BomOperationBackflushTest` 首版沿用 `8_940_001/8_950_001`，与 `BackflushSupplementTest`、`MaterialVarianceTest` 撞号——H2 是同一个库，`findOne` 命中别人那行，`run` 拿到 null 直接 NPE，全量跑才炸、单跑全绿。新测试类先 `grep -r "8_9[0-9]0_" src/test` 认领空段（当前 `9_900_*` 已归 M10-A），并在类注释写明归属
36. **BOM 行挂工序依赖路线，且倒冲是「谁报工扣谁」**：BOM 没有 `routingId` 时指定 `operationSeq` 会被 10001 拒（前端选择器也 disabled）；倒冲匹配按 `seq` 相等，未挂的组件只在末工序扣，已挂中间工序的组件**不会**在末工序被再扣一遍（靠 `matchesOperation` 的 equal 判断，不是「最后一道扣全部」）
37. **BOM 上绑定的路线可能已经删掉或归档**：展开/建子工单时直接取 `bom.routing_id` 会拿到一个不存在的路线，`create()` 抛「工艺路线版本不可用」。必须校验路线仍存在且非 ARCHIVED，失效就回退到产品的 ACTIVE 路线，仍没有才按 `NO_ROUTING` 跳过（BOM 展开与 `explodeSubOrders` 两处都要这么写）
38. **工单列表原来没有排序**：`service.page(new Page<>(...))` 无 orderBy，PG 返回物理顺序，新建的工单翻到最后一页才看得到，真机验收和现场都会误判「没建成功」。列表查询统一 `orderByDesc(createdTime).orderByDesc(id)`
39. **净需求只算 level-1 的采购件**：父单 BOM 展开出的 `L2 BUY` 是挂在自制半成品下的料，同一份需求会由半成品的子工单再算一遍，两边都算就是双算（真机实测：MAT-002 直接翻了一倍多）。判定用 `level == 1`，子件需求一律归属子工单
40. **工单引用的归档 BOM 照常展开**：`wo_order.bom_id` 是下单时的版本快照，主数据升版把旧版归档后，旧单的需求不能凭空消失（真机 16 张单因此漏算）。只有「工单没 BOM 且产品也没 ACTIVE BOM」才算 `NO_BOM`
41. **Docker Desktop 磁盘打满会伪装成「ERP 不可用」**：VM 盘 100% 时 PG 连接被掐断（容器内 `df` 100%、`psql` 报 `could not write init file: No space left on device`），MES 侧只看到「查询 ERP 结存失败 Read timed out」，净需求整行变 `库存未知`、`unknownCount` 跳 1。验收前先 `docker exec yichen-postgres df -h /`，再 `docker builder prune -f` 清构建缓存；别急着怀疑签名或网络
42. **MES 推送单据在 ERP 侧是 `SUBMITTED`**：M11-C 时 ERP 只允许 DRAFT 删、APPROVED 关，误点重复推送会留悬挂单据；M11-D 已两侧修掉——ERP `close` 放开到 `SUBMITTED/APPROVED/CONVERTED`、MES 当天同明细快照直接复用批次。若以后再出现「点了很多张单」，先看是不是快照真的变了（库存变了净需求就变，属于合法新单）
43. **开放平台 GET 的 query 值在签名串里要 URL 编码（逗号 → `%2C`）**：ERP `canonicalQuery` 与 MES `canonicalQuery` 都对 key/value 做 `URLEncoder.encode` 再排序拼接。手工用脚本调带逗号的接口（如 `docNos=A,B`）时若传裸逗号，服务端按 `%2C` 计算，必然 401「签名不匹配」，容易被误判成密钥失效。用 `curl --data-urlencode` 或脚本里预编码，Java 客户端无需关心
44. **`quality` 模块发 outbox 事件不能 import `openapi`**：`InspectionServiceImpl` 里 topic 用私有常量 `"INSPECTION_DECIDED"` + 注释指向 `OutboxDispatcher`，反向依赖会造成模块环。事件写入与检验确认在**同一事务**：写事件抛异常就让确认回滚（宁可用户重试，也不要「判定落定但 ERP 不知道」）
45. **`OutboxDispatcher.dispatch()` 的 `finally { TenantContext.clear() }` 会清掉测试线程租户**：测试里 `dispatch()` 之后直接查 `sys_outbox` 会被租户拦截器过滤成 `tenant_id=0`、查出 0 条，必须先 `TenantContext.setTenantId(1L)` 再断言
46. **outbox 的投递状态列叫 `send_status`（`sys_outbox`），不是 `status`**：手工查库核对时 `select status` 拿到的是另一列，会误判成「投递成功了状态还是 NEW」
47. **判定放行「跳过」按成功记 SENT**：ERP 返回 `skipped=true`（已在非限制库存 / 无入库流水）属于正常终态，若当失败会重试到 DEAD；`retryableCode` 里 30001（库存不足）可重试，40001（幂等冲突）不可重试
48. **`confirm` 的审核人不能等于检验人**：单账号环境（只有 admin）跑真机验收会撞 `30021 审核人不可与检验人相同`，要么再建一个用户，要么把该检验单 `inspector_id` 置空（仅验收造数可这么做）
49. **`-Dtest` 跑多个测试类要用逗号**：`-Dtest=A,B`；`A+B` 会静默跑 0 个用例
50. **「派生字段没人填」要先查它的输入由谁提供**：ERP M16-C 做完批次档案，`production_date / expiry_date` 仍然全空 —— 不是档案做得不对，是没有入口提供保质期与生产日期。M17 的做法是「物料主数据给保质期 + 完工回写给生产日期 + ERP 推算失效日期」，规则集中一处，三个调用方都不碰
51. **跨仓同名字段少一个就是静默丢数据**：MES `StockWriteRequest` 与 ERP 同名类必须逐字段对齐（M16 的 `batchNo`、M17 的 `productionDate` 都是同一个坑）。Jackson 默认忽略未知字段，接口返回 200、日志无异常，只有真机查库才发现字段没落
52. **一次 `mvn clean package` 跑全量时容器可能被 Docker 杀掉，报错是 `Connection to localhost:xxxxx refused`**：本机同时跑着多个项目容器（Docker 内存 15.6G），Testcontainers 的 PG 偶发被清理，表现为「前面几个类全绿，之后所有类 `Failed to load ApplicationContext`」。判定方式：单独重跑失败类，全绿就是环境问题，不是代码缺陷；别急着改代码
53. **「已发料量」必须统一为净额（已领 − 已退），退料要释放额度**：M7-D 曾刻意让退料只减净耗用、不重开倒冲缺口（`listByWorkOrder` 原注释与 `MaterialVarianceTest.partialReturnKeepsGapClosed` 一起锁死了这个行为）。但工单未完时料已退回库房、剩余产量仍要投料，缺口不重开就补不回来 —— 系统不提示而线边没料 = 隐形缺料。M18 起 `BackflushGapCalculator` 单点算净额，倒冲封顶 / 手工领料额度 / 完工缺口校验三处复用；对应用例改名 `partialReturnReopensGapByNetQty`
54. **缺口计算不能塞进 `BackflushServiceImpl`**：它已注入 `WorkOrderService`，而完工校验在 `WorkOrderServiceImpl` 里要算缺口，反向注入就是构造器循环依赖（Boot 2.6+ 直接启动失败）。抽独立 `BackflushGapCalculator`（只依赖 mapper + `BomService`）两边共用
55. **`service.lambdaQuery()` 是 chain wrapper，不能传给分页插件**：`service.page(new Page<>(...), service.lambdaQuery())` 会在 `MybatisPlusInterceptor` 求值 `ew.sqlFirst` 时抛 `can not use this method for "getSqlFirst"`，接口 500 且只有真调用才暴露（`GET /base/operations` 就这样躺了一整个版本，前端 BOM 页的下拉一直是空的）。分页一律 `Wrappers.<T>lambdaQuery()`
56. **自定义配置项的环境变量要带完整前缀**：`@ConfigurationProperties(prefix = "yichen.mes.erp")` 只认 `YICHEN_MES_ERP_DEFAULT_WAREHOUSE_ID`；写成 `DEFAULT_WAREHOUSE_ID` 绑不上（`application.yml` 里刻意没写死默认值），表现为完工回写投递失败「未配置 yichen.mes.erp.default-warehouse-id」
57. **退料原因落行不落头，也不参与净额/成本**：一次退料里不同物料原因不同是常态，原因只在 `wo_material_return_line.return_reason`；它只用于报表拆分，不改变数量、库存、成本口径（硬塞进 ERP `inv_transaction` 只能靠 remark，是倒退）。码表只在后端 `ReturnReasons` 维护一份，前端 `GET /execution/return-reasons` 拉取，别在前端复制
58. **`wo_material_issue_line.returned_qty` 的「没退过」是 `0.0000` 不是 NULL**：V19 DDL 给了 `DEFAULT 0`，断言「被拒的退料没动过这个数」要写 `compareTo(BigDecimal.ZERO) == 0`，写 `assertNull` 必红
59. **报废别扣批次，别推 ERP**：料在发料那一刻已从批次与 ERP 原料仓扣过，报废再扣一次是双扣；且 `BatchService.consume()` 会把批次扣到 0 变 `CONSUMED`，之后真要再用就报「批次已消耗」——「料废了却报不出废」。报废只写 `SCRAP` / `SCRAP_REVERSE` 谱系边 + 累加行 `scrapped_qty`，批次余量、批次状态、ERP 库存三者都不碰（验收断言就查这三样没变）
60. **`States.assertTransition` 对 `from == to` 是幂等放行**：直接靠状态机挡「重复冲销/重复红冲」是挡不住的（`REVERSED → REVERSED` 不报错），二次冲销会把 `scrapped_qty` 再减一遍。凡是「不可重复的终态动作」，都要在进状态机之前显式判 `已冲销` 并抛 `ILLEGAL_TRANSITION`
61. **同一测试类里两个 `Line` DTO 的私有构造辅助方法不能用同一个名字**：`scrapLine(...)` 与 `returnLine(...)` 参数完全同型（`Long, String, String`），同名即编译期 duplicate method；报废与退料同测时一定撞
62. **本机 Java 25 下 `Mockito.mock` 直接用不了**：Boot 3.2.5 带的 Byte Buddy 1.14 不认 class file 69，`mock(ErpOpenApiClient.class)` 抛 `Java 25 (69) is not supported`。MES 侧的替身范式是**真实类匿名子类覆写**（`new ErpOpenApiClient(props, mapper) { @Override outbound/inbound { return HandlerStub.outbound; } }`），用静态字段控制返回值，别去升 Byte Buddy（会连带影响别的测试）
63. **成本列「覆盖 / 累加」按业务唯一性决定，不能统一用 `+`**：一行只出库一次 → 覆盖写（重投/重放必须同值）；一行可分次退 → 累加写。写反了测不出来，但金额会翻倍或永远只记第一笔
64. **`el-table` 的 `show-summary` 默认会合计所有数值列**：明细表里夹着行号、需求量、已退量时，表尾会出现「合计 42」这种噪音；用 `summary-method` 按列 label 白名单只合计成本两列，其余返回空串

65. **改已应用过的迁移文件会直接卡住启动**：`Migration checksum mismatch for migration version N`（`Applied to database` 与 `Resolved locally` 不同），Spring 起不来且报错藏在 `UnsatisfiedDependencyException` 的深层 cause 里。改动了已执行脚本就要么 `flyway repair`、要么按脚本反做回滚（drop 新表/列 + 删权限种子 + 删 `flyway_schema_history` 行）后再启动重跑；**后续补的数据修正一律新开一个版本**（M23-APS1 的交期回填因此落 V33，没再动 V32）
66. **Controller 的列表接口返回裸 `List`，前端 `CrudList` 会显示「暂无数据 / 共 NaN 条」**：`CrudList` 按 `{records,total}` 渲染，裸数组取不到 `records`。日历页曾因此永远空白（接口有数据、页面空），浏览器回归才看出来。除确需全量下拉的接口外，列表一律 `pageNum/pageSize` 分页返回
67. **「按某个日期字段排序/比较」先问它会不会被自己写**：APS 初版用 `plan_end_time` 当交期，而应用方案又会回写 `plan_end_time`，第二次排程等于拿自己上次的结果当交期，「是否延期」永远 0。凡是「承诺/要求」类时间（交期、要求完工日）必须单独落字段，与「计划/预计」类解耦；无交期就老实返回 null（界面「—」），别拿别的字段顶替
68. **MES 前端路由不是 `execution/orders` 而是 `execution/wo`**：浏览器回归照 ERP 的命名写路径会 404 成白屏（`[Vue Router warn]: No match found`），页面无任何可见报错。新脚本先 `grep "path:" src/router/index.ts` 对一遍路径
69. **`el-message-box` 二次确认要在脚本里点「确定」**：`ElMessageBox.confirm` 的按钮不在页面表单里，只点业务按钮不会发请求，断言会停在「操作前后状态一样」
70. **dev 模式不跑 `vue-tsc`，对象简写引用未声明变量只在运行时炸**：`Schedule.vue` 的 `loadPlans(page)` 写成 `{ pageNum, pageSize }`，dev 下点「刷新」历史方案只是列表不动（ReferenceError 被 catch 吞掉），`npm run build` 才报 `TS18004`。改完前端一律跑一次 `npm run build`
71. **「理想基线」不能用来判断「被别人挤」**：`latestStart` / `earliestEnd` 是每单单独排（busy 传空）算出来的无限产能基线，用它判 `SCHEDULE_LATE` 永远不会成立——第二单单独排总能排在交期前。判断「本次方案排不进去」必须用**本次方案的实际结果**（正排计划完工、倒排计划开工 vs 基准），基线只负责回答「产能本身够不够」（`CAPACITY_LATE`）
72. **倒排「最晚开工」早于基准时不要截断**：把结果拉到 `now` 等于伪造一个做不到的计划，还看不出差多少。原样返回 + `SCHEDULE_LATE` 标红才是事实；代价是界面「计划完工」可能早于交期、按时间比显示「按期」，所以**可行性 tag 要优先于时间比较**（`Schedule.vue` 的「交期达成」列先判 LATE）
73. **无交期工单在倒排下要在建需求前就拦下**：交给算法返回 `scheduled=false` 会落成 `UNSCHEDULED`（「排不下」的语义），而「压根不该参与」应是 `SKIPPED`。整单级跳过统一走服务层的 `skipReasons`（状态不可排 / 倒排无交期），一条原因一条明细
74. **record 的访问器没有 `get` 前缀**：`ApsScheduler.ScheduledOperation.workOrderId()` 写成 `getWorkOrderId()` 编译不过；`@Data` 的普通类才有 getter
75. **测试类里不能用 `var`**：本项目 `maven-compiler-plugin` 的 source 级别低于 10，`private var item(...)` 直接报「此处不允许使用 'var'」，改成具体 DTO 类型（`ApsItemView`）
76. **`updateById` 跳 null 的另一个面：外键「解绑」在页面上永远做不到**：M36-A 给工位认日历后，验收要把工位还原成「不绑」，`PUT /base/stations/{id}` 传 `calendarId=null` 返回 success，再查还是旧日历（坑 16 的复现，但这次是外键清零）。修法是 `StationService.updateStation` 里 `updateById` 之后再 `lambdaUpdate().set(Station::getCalendarId, null)`。**同一个实体的两种 null 语义必须写注释分开**：`capacity` 是「null = 不修改」，`calendarId` 是「null = 解绑」，前端工位页的下拉是 `clearable`，人一清空就期望真的解绑。
77. **`dayMinutes` 是模式日兜底、`minutesOn(date)` 才含例外，两者不能互相替代**：RCCP 名义产能一直用 `dayMinutes()`（周模式：一周哪几天上班 × 每天多少分钟）；`minutesOn(date)` 是「这一天真实有多少分钟」（含 OFF/ON 例外）。`RoughCutServiceImpl.poolCapacity` 原来写 `isWorkingDay(date) ? dayMinutes() : 0`，在「周六加班」例外下把产能算成 0。改了 `minutesOn` 之后 `dayMinutes` 仍要保留给模式查询与列表展示——**不是「一个口径两种存法」，是两个不同的问题**。
78. **给一个既有引擎类加能力时，先保住老构造器**：`ApsCalendar` 从「一周模式 + 单班」升级成「班次列表 + 例外」，三参构造（workDays/dayStart/dayMinutes）保留成「等价于一个连续班次」，既有 4 个排程测试类零改动。若改成只认 `List<ShiftDef>`，所有排程测试都要造 ShiftDef，「单班」与「一班次列表」还会长期共存两套区间算法。
79. **跨夜班的区间要按 `d-1 / d / d+1` 三天合并取**：只算当天 `intervalsOf(d)` 时，22:00–06:00 的夜班在 06:00 之后的部分被当成「当天不存在」，`advance` 会跳过它、`minutesOn(d)` 少算几百分钟。合并三天后按**班次起始日**归属（跨夜后半段归起始日），才能同时满足「区间可见」与 `Σslices == advance`。
80. **`base` 不能依赖 `execution`：跨模块要「纯数据 + 工厂 + SPI」三件套**：`CalendarService` 在 base、`ApsCalendar` 在 execution，想让它直接返回 `ApsCalendar` 就是反向依赖。落地是 `CalendarSpec`（base 纯 DTO）+ `CalendarFactory`（execution 转 `ApsCalendar`）+ `CalendarSlotPort`（base 定义、execution 实现），三处调用点统一 `resolveForStation` + `CalendarFactory.of`。**凡是想让「下层模块返回上层模块的对象」的地方，都按这个形状拆**。
81. **`el-tabs` 未激活的 pane 仍在 DOM 里，Playwright 的 `.el-table` `.first()` 会永远拿到第一个页签的表**：M36-A 抽屉三页签，切到「14 天预览」后断言「14 行」拿到 3（班次表）、切到「日期例外」后断言「2026-12-26」拿不到——看起来像功能没生效。定位一律 `.el-tab-pane:visible .el-table`。同批还有一条：**窄表格里别用 `el-time-picker`**，110px 列里滚轮面板比列宽、必然盖住相邻列，脚本 `fill('13:00')` 后按 Enter 会被面板吞掉，三行班次全成默认 08:00，后端回「班次时间重叠：S1 与 S4」——**报错看着像业务 bug，实际是 UI 填不进去**；改成 `el-input` + `HH:mm` 正则校验。
82. **回归脚本要把「刻意制造的拒绝」显式排除，否则最后那条「0 接口失败」永远不绿**：班次重叠用例必然收到 `code=10001`，`/api/` 响应监听把它记进 errors。要么监听里排除该码并写明原因（M36-A 的做法），要么开「预期失败窗口」。

- **拆行后 `materialId` 不再唯一，`el-table` 必须给 `:row-key`**：`(物料, 交期)` 拆行后同一物料出现多行，Element Plus 默认按 index 复用，筛选/翻页时会把上一行的数据渲染到下一行。键用 `${materialId}@${earliestDate}`，空交期也要占位（`@` 后面留空），否则多行无交期时又撞在一起
- **落单出来的工单进「有日期供给」靠 `due_time`，不是 `plan_end_time`**：`MrpReleaseServiceImpl` 建单只写 `due_time = 需求日`（未排程，`plan_end_time` 必然空），`queryBuckets` 的取值顺序 `plan_end_time → due_time → 空` 让落单工单自然落到需求日那一档。**别为了「让分档生效」去回填 `plan_end_time`**——那等于假报完工日；排程后 `plan_end_time` 有真值会优先，语义自动从「按需求日」变成「按预计完工日」
- **验收前先确认后端跑的是新 jar**：M24-E 改了 `MrpResult`/`MrpLine`/供给分档，但 18081 上还是上一段的进程，`net-demand` 安静地返回旧结构（少字段、不拆行），看页面会误判「功能没生效」。`lsof -ti:18081` 拿 pid 对 `target/*.jar` 修改时间与进程启动时间，不一致就重打包重启
- **失败/跳过行的 `materialCode` 要保持纯值**：M24-E 首版把需求日拼进 `MrpSkip.materialCode`（`MR-FG-A @ 2026-12-27`）方便前端显示，回归测试立刻断言失败——编码是给机器匹配用的（跨系统按编码对齐），上下文只能进原因文案。凡是想「顺手带上上下文」的字段，先问它会不会被当成键

## 7. 当前进度（2026-12-23，M42 完成）

**已完成（按里程碑）：**
- **M0 骨架**：Maven 11 模块、父 POM、框架底座（JWT/Security/多租户/全局异常）、Flyway V1/V2、健康检查、docker-compose、CI
- **M1 平台与建模**：用户/角色/权限、厂区/车间/产线/工位/设备 CRUD（V3）、工艺路线与作业步骤 + 版本守卫（V4）
- **M2 工单执行闭环（V5）**：状态机白名单、下达按工艺路线展开工序任务、派工顺序守卫、报工数量不变量（合格+报废≤计划）、工序完工数量级联、异常挂起/恢复、完工写 Outbox
- **M3 批次追溯闭环（V6/V7）**：批次状态机与数量不变量、谱系 DAG、正反向 BFS 追溯与谱系图、工单完工事件联动生成成品批次并闭合谱系链
- **M4 质量检验闭环（V8）**：检验计划/检验单/检验项/NCR、NG→FAIL、审核人≠检验人、FAIL 自动生成 NCR、必检工序完工守卫（依赖倒置接口避免循环依赖）、REWORK 复检与返工任务
- **M5 MVP（V9）**：Demo 播种器（走真实 Service、幂等、开关控制）、PDA 工位端（扫码追溯 + 待办 + 报工）、工作台真实统计、部署文档
- **M6 报表看板（V10）**：车间看板（产量/良率/在制/达成率/检验合格率/未关 NCR）、产量趋势、OEE 三率、SPC 单值控制图与 Cp/Cpk、深色大屏
- **M7-A ERP 完工回写（V11）**：`yichen-mes-openapi` 落地 HMAC 签名客户端 + Outbox 投递器；工单完工自动入库 ERP（`POST /api/v1/open/v1/inventory/inbound`），幂等键 `WO:<单号>:FIN`，失败按指数退避重试、不可恢复错误置 DEAD
- **M7-B 领料发料出库（V12）**：`wo_material_issue` 头行单据（`MR` 单号、DRAFT→ISSUED/CANCELED）、发料确认同事务扣批次+写谱系+写 Outbox、`MATERIAL_ISSUED` 逐行推 ERP `inventory/outbound`（幂等键 `MR:<单号>:<行号>`）、前端「领料发料」页
- **M7-C 物料主数据缓存（V13）**：`md_material` 只读快照（`erp_material_id` 业务唯一键）、带签名的 GET 拉 ERP `base/materials`、`updatedTimeAfter` 水位增量 + 分页合并 + 逻辑删除同步、定时 10 分钟与手动 `POST /base/materials/sync`、领料页物料列改远程搜索下拉并自动回填编码
- **M7-D 补全 部分退料（V19）**：新增 `wo_material_return`/`wo_material_return_line` + 行表 `returned_qty`，`POST /execution/issues/{id}/returns` 一次过账（无草稿/审核）：校验「行属于该单 + 本单累计退 ≤ 实发」→ 建 `RT` 单头行 → `restoreForIssue` 回补原批次（写 `RETURN` 谱系边）→ 累加 `returned_qty`、行状态 `ISSUED → PARTIAL_RETURNED/RETURNED` → 推 `MATERIAL_RETURNED`（`issueDocNo` 填 **RT 单号**，幂等键 `MR:<RT单号>:<行号>:RET`，与整单红冲不撞键）。**与整单红冲互斥**：已有退料记录再 `reverse` 直接 30035（30034 超退），避免同一批料回补两次。前端详情抽屉加「已退/可退」列、退料对话框（按行填量）、退料记录表与明细弹窗。设计见 `docs/partial-return-design.md`
- **M7-D 领料红冲/退料（V14）**：`wo_material_issue` 增 `reverse_time/reversed_by`，`ISSUED → REVERSED`；红冲同事务回补批次（`CONSUMED → AVAILABLE`，`EXPIRED` 只补数量不改状态）+ 写 `RETURN` 谱系边 + 写 Outbox `MATERIAL_RETURNED`，`MaterialReturnHandler` 逐行推 ERP `inventory/inbound`（幂等键 `MR:<单号>:<行号>:RET`，不传 price）；前端 `ISSUED` 行「红冲」按钮；整单红冲，部分退料留到 BOM 之后
- **M8-A Outbox 运维页（V15）**：`/system/outbox`「事件投递」——按状态/主题/关键词查失败事件、看完整载荷、单条与批量重投（仅 FAILED/DEAD 可重置为 NEW，SENT/NEW 返回 30028）；运维只改状态，投递仍只走 `OutboxDispatcher`
- **M8-B1 制造 BOM 主数据（V16）**：`/base/bom`「制造 BOM」——头行同表单编辑、DRAFT→ACTIVE→ARCHIVED 版本状态机、复制新版本（末位 +1）、发布校验（组件非自身/不重复/用量>0/损耗率 0≤x<1）、**环检测按通用递归写**（一期单层，为多级留口）、同产品 ACTIVE 唯一（库层部分唯一索引 + 30029）、Active 只读只能归档（30031）、成环 30030
- **M8-B2 工单 ↔ BOM 联动 + 领料建议**：工单创建自动带出 ACTIVE BOM 的 `bom_id`（空则按产品回退，前端不改）；`GET /api/v1/execution/orders/{id}/material-suggest` 按 BOM 算建议行（`qtyPer×planQty÷baseQty×(1+lossRate)`，4 位），ERP 结存走 `execution.stock.MaterialStockPort` ← openapi 适配器（失败一律 null＝库存未知，不阻断）；领料抽屉「按 BOM 生成明细」由人确认，附带结存/缺口列；BOM 归档后不给行
- **M8-B3 物料齐套校验（V17）**：`GET /api/v1/execution/orders/{id}/shortage-check` 按 BOM 算需求（复用 `MaterialSuggestService`，与领料建议同源）、结存走 `MaterialStockPort`，返回 `ready/unknownCount/message/lines`；`ready=true` 当且仅当无 `shortage>0` 行，**结存未知（null）不算缺料**只计 `unknownCount`，无 BOM 直接 ready 不拦；下达改为 `release(id, force)`：非齐套抛 `30032 MATERIAL_SHORTAGE`（消息列前 3 条缺料），`force=true` 则生成 `MATERIAL_SHORTAGE/OPEN` 异常事件留痕后放行；工单页 `SCHEDULED` 行「齐套 / 下达」弹窗展示结论 + 明细，缺料只给「强制下达」二次确认
- **M9-A 工位数据采集网关（V21，collector 模块转正）**：`yichen-mes-collector` 从空壳变成真模块，独立 `@Order(1)` 安全链 `securityMatcher("/api/v1/openapi/collector/**")` + HMAC 过滤器（`X-Collector-Key/Timestamp/Nonce/Sign`，签名串 `timestamp\nnonce\nbody`，±5 分钟窗，nonce 一次性）。设备推 `COUNT/SCRAP/STATE` 信号 → `dev_signal` 原始流水（`(tenant,device,signal_id)` 唯一做幂等）→ 按设备优先/工位兜底匹配 `IN_PROGRESS` 任务 → 累加 `dev_counter` → 达 `batch_size` 或首信号超 `flush_seconds` 直接调 `OperationTaskService.report()` **自动生效报工**（不经人工复核，`clientRef=COL:<taskId>:<maxSignalId>`），超产 `QTY_OVERFLOW` 清桶标 `REJECTED`；`STATE` 信号改 `base_equipment.status`，`DOWN` 自动开 `DOWNTIME` 异常、恢复自动关。密钥 AES-GCM 加密落库（主密钥 `YICHEN_MES_COLLECTOR_MASTER_SECRET`），明文只在新建/重置时返回一次；`md_collector_device` 进租户忽略清单。兜底 `CollectorFlushJob`（30s 跨租户扫超时桶）。设计见 `docs/collector-design.md`
- **M8-D 倒冲差异补领（V20）**：`wo_backflush` 加 `supplemented_qty/last_supplement_time`，`POST /execution/backflush/{id}/supplement` 对 `PARTIAL/FAILED` 流水按**工单累计缺口**（`BomQty` 总需求 − 已倒冲量）补扣：FEFO 分配、复用 `issueBackflush` 建新 `MB` 单（remark 指向 BF 单号）、缺口补齐置 `DONE`、仍缺留 `PARTIAL` 并写 message；`issue_id` 语义为**最近一张**领料单。已 `DONE` 再补 → 30036；完全无批次 → 30032 且不落任何单据。补到一部分不再堆缺料事件（只有一件没补到才新开），避免运维页刷屏。前端工单抽屉 `PARTIAL` 行「补领」按钮 + 「补领量」列
- **M8-C BOM 倒冲领料（V18）**：BOM 行 `backflush` 开关（默认关）+ 末工序报工按产出自动扣料——报工事务 `afterCommit` 触发，独立事务建 `MB` 领料单并立即发料（复用 M7-B 扣批次/谱系/Outbox），失败只落 `wo_backflush`（DONE/PARTIAL/FAILED）与 `BACKFLUSH_SHORTAGE`/`BACKFLUSH_FAILED` 异常，**绝不阻塞报工**；批次 FEFO 自动选批、不足部分扣；累计按「BACKFLUSH 且 ISSUED 的领料行」封顶防超领；用量公式统一收敛到 `base.support.BomQty`（领料建议/齐套/倒冲同一份）；前端 BOM 页倒冲开关+标签、工单抽屉倒冲记录（FAILED 可补倒冲）、领料页来源列与筛选
- **M7-D 退料成本口径（对齐 SAP 261/262，跨两仓）**：`MATERIAL_RETURNED` 载荷新增 `sourceIssueDocNo`（被退/被冲的原领料单号，红冲时=本单号、退料时=被退 MR 单号），`issueDocNo` 语义与幂等键不动；`MaterialReturnHandler` 请求带 `sourceBizNo`，由 ERP 按原出库单价入账，不再用「当前结存成本」，期间入库造成的价差不再灌进存货金额；旧载荷无该字段时回落到 `issueDocNo`。设计见 ERP `docs/material-return-cost-design.md`
- **M8-F 完工回写带质检状态**：`WO_COMPLETED` 载荷新增 `qualityStatus/inspectionNo`（`QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED`），`WorkOrderCompletedHandler` 透传给 ERP 入库请求，落 `inv_transaction.quality_status / inspection_no`。取值规则：execution 定义 `FinishedGoodsQualityPort`（`NoopFinishedGoodsQualityPort` 兜底返回 `UNINSPECTED`），quality 用 `QualityFinishedGoodsPort` 实现——**优先 `inspectionType=FINAL` 的最新 `CONFIRMED` 检验单，没有终检取任一类型最新一张**；`PASS→QUALIFIED / CONCESSION→CONCESSION / FAIL→UNQUALIFIED`。不合格品**照常入库**（实物已产出，账先对上），结论只做流水标记；`UNQUALIFIED` 自 ERP M14（V28）起会直接落进质检库存（`inv_stock.qc_qty`），放行需在 ERP 做库存状态转移。顺带修复 `InspectionServiceImpl.create` 从不写 `inspectionType`（终检优先永远不生效），改为从检验计划继承并校验计划存在。设计见 ERP `docs/finished-goods-quality-design.md`
- **M8-E 倒冲负差异与工单用料差异**：`GET /execution/orders/{id}/material-variance` 按 **ACTIVE BOM** 逐行对比「标准需求（`BomQty.demand`，与领料建议/齐套/倒冲同源）vs 实耗（已发 − 已退）」，返回 `demandQty/issuedQty/returnedQty/netQty/variance/verdict`（`OVER/UNDER/MATCH`）+ `extraLines`（BOM 外领料）；`wo_backflush` 不新增列，`BackflushRecord` 加 `issuedQty/returnedQty/netQty` 三个非库字段由 `listByWorkOrder` 汇总领料行回填。**关键口径**：部分退料只减净耗用、**不减少已倒冲量**，所以退料不会重新打开补领缺口（否则补领会把刚退的料补回去）；整单红冲才作废累计。领料侧已有「累计发料 ≤ 需求」封顶（30026），故差异方向只会 ≤ 0，`OVER` 只作异常暴露。前端工单抽屉加「用料差异」表（差异标签：超耗红/少耗绿/相符灰）+ 倒冲记录「已扣/已退/净耗」列，倒冲单退料弹窗加负差异提示。设计见 `docs/material-variance-design.md`
- **前端 17 个页面**：登录、主框架、工作台、角色、事件投递、厂区、工艺路线、制造 BOM、设备接入、工单、领料发料、需求汇总、批次追溯、检验、PDA、看板、分析

- **M9-B 设备实时 OEE（V22，采集口径）**：新增 `dev_state_span`（状态变化关旧开新，`end_time IS NULL` = 进行中；同状态信号 no-op 不切碎片；PG 部分唯一索引保证「一设备一开区间」）。`STATE` 信号在 `handleState` 写完设备状态后落区间。报表新增 `GET /api/v1/report/equipment-oee`（`summary` + `rows` + `note`）与 `GET /api/v1/report/equipment-spans`（明细抽屉），口径按 ISO 22400：`planned = run + down`、`A = run/planned`、`ideal = Σ(合格数 × 工序标准工时)`、`P = min(1, ideal/run)`（另给 `performanceRaw`）、`Q = 合格/(合格+报废)`、`OEE = A×P×Q`（任一为 null 则 null）；无采集覆盖的时间计 IDLE；另给 `utilization = run/窗口` 暴露长期空转；`dataSource` 区分 `COLLECTOR` / `REPORT_ONLY`。纯函数 `EquipmentOeeCalculator` 单测 6 例。前端 `/report/oee` 加「工单口径 / 设备口径（采集）」切换 + 设备表 + 明细抽屉，复用 `rpt:oee` 权限。设计见 `docs/equipment-oee-design.md`
- **M10-A 组件投入工序 + 按工序倒冲（V23）**：`base_bom_line` 增 `operation_seq`（空＝末工序投入）。保存规则：未引用路线不允许指定工序（10001）；指定工序必须属于该路线的工序集合；同一 BOM 同一工序只能挂一次；换路线由前端清空各行。倒冲从「末工序一次性扣全部组件」改为**按报工工序匹配**：`BackflushServiceImpl.matchesOperation(operationSeq, taskSeq, lastOperation)` —— 空挂到末工序、非空只扣 `seq` 相等的行，匹配集合为空直接返回（不建空单、不落流水）；`triggerBackflush` 去掉末工序限定，任何工序报工合格数 > 0 都触发。这样中间工序的组件在中间扣、工序成本不再全压末道，中间工序报废也不会让组件永不扣。BOM 编辑页行内「投入工序」下拉（未选路线 disabled + 提示「先选路线」、换路线清空并重载选项）、详情列显示工序名（空显「末工序」）。设计见 `docs/bom-operation-backflush-design.md`
- **M10-B 多级 BOM 展开 + 半成品子工单（V24）**：`GET /base/boms/{id}/explode?qty=N` 按 `qty` 个产出**逐层**算累计需求（每层都走 `BomQty.demand`，损耗逐层累乘），返回扁平带 `level/path/demandQty/makeOrBuy`，自制件（有 ACTIVE BOM）继续下探、采购件为叶子，成环或超 20 层抛 30030。`POST /execution/orders/{id}/sub-orders` 对根工单 BOM 里所有自制件**递归建子工单**（`planQty`=累计需求、自动带自己的 ACTIVE BOM 与路线），`wo_order` 新增 `parent_order_id/root_order_id/bom_level` 形成父子树；同父同件幂等（重复调用返回 `reused`），`replan=true` 只重算 `CREATED/SCHEDULED` 子单数量、已开工的落 `skipped(ORDER_STARTED)`；自制件无可用路线 → `skipped(NO_ROUTING)` 且该分支不再下探。BOM 页「多级展开」抽屉（层级缩进 + 自制/采购标签 + 改数量重算），工单页「展开子工单」按钮 + 结果弹窗（新建/复用/更新/跳过）+ 列表 `L0/L1` 层级列；工单列表改为按创建时间倒序（原默认无序，新单翻不到）。设计见 `docs/multi-level-bom-design.md`
- **M11-A 跨工单净需求与采购建议（不建表）**：`GET /execution/requirements` 把未完工工单（`CREATED/SCHEDULED/RELEASED/IN_PROGRESS/ON_HOLD`，可按计划开工日收窄）逐张按**自己的 BOM**（空则产品的 ACTIVE BOM；引用的版本即使归档也照用，因为它是下单时的快照）调 `BomService.explode` 展开，只累加 `level = 1` 的 `BUY` 行——半成品下的采购件归它的子工单，否则父子双算；半成品在池里没有工单 → `skipped(MAKE_NO_ORDER)` 提示去展开子工单。供给侧扣两样：已发料净额（`wo_material_issue` 与行都 `ISSUED` 的 `issue − returned`）和 ERP 领料仓结存；`openDemand = demand − issued`、`net = openDemand − onHand`，库存未知给 `null + unknown`（不算缺料）。输出 `demand/issued/onHand/open/net/采购价/建议金额/涉及工单数`，页面「需求汇总」带 4 个统计、只看缺料、状态多选、计划开工日区间与 CSV 导出（裸数字 + BOM + RFC 4180）。20 张单实测 0.97s。设计见 `docs/requirement-plan-design.md`
- **M11-C 净需求一键生成请购单（V25，MES → ERP 写接口）**：`POST /execution/requirements/push` 复用 M11-A 的 `RequirementPlanService.plan(onlyShortage=true)`，只把 `netQty > 0` 且 `unknown != true` 的行推成 ERP 采购申请（数量取净需求、单价取 `purchasePrice` 可空、批次号 `RP<yyyyMMdd>-<3位>`、幂等键=批次号）；分层端口 `PurchaseRequisitionPort`（execution 定接口、openapi 实现 `ErpPurchaseRequisitionAdapter`，未配凭据注入 Noop 直接报 ERP 不可用）；`req_purchase_push` 记批次（PENDING/SUCCESS/FAILED + `erp_biz_no`/`erp_status`/`payload_json`/`error_msg`），失败可同 `pushNo` 重推、成功批次再点直接回原结果不再打 ERP；页面「需求汇总」加「生成请购单」（二次确认显示行数与金额）+「最近的推送」表（失败可重试）。设计见 `docs/purchase-requisition-push-design.md`
- **M12-B 净需求扣采购在途（无迁移）**：建议采购量 = 未出库需求 − 结存 − 在途；在途 = 已审核未收货 PO 差额 + 未转单 PR 量（ERP `GET /open/v1/purchase/in-transit`，scope `purchase:read`）。**「没返回」不等于 0**：端口异常时行标 `inTransitUnknown`、`netQty` 置 null、`push` 跳过该行，宁可少推不可重复买；已到货的已进结存，绝不重复加（齐套校验仍只按结存）
- **M12-G 推送历史加「下单进度」（无迁移，只读字段）**：ERP M12-F 支持请购部分转单后，「已审批但有余量没下采购」成为常态，MES 只看入库进度看不出缺口。`RequisitionProgress` record 与 `ErpRequisitionProgress` DTO 同步加 `convertedQty` / `remainingQty`（口径在 ERP 算，MES 只展示），页面「最近的推送」加「下单进度」列：`已下单 / 请购`，`remainingQty > 0` 加橙色「还剩 N」（tooltip 提示可在 ERP 继续转单），`= 0` 加绿色「已下完」，未转单仍显示 `—`（没有采购单时 `0 / N` 只是噪音）
- **M12-A 采购执行进度回查（无迁移）**：推送历史加三列（ERP 状态 / 采购订单 / 入库进度），`GET /execution/requirements/pushes?withErp=true` 一次批量查 ERP `GET /open/v1/purchase/requisitions/status`（scope `purchase:read`）。只读可降级：端口异常只写 `progressError`（页面「状态未知」+ tooltip），列表照常返回；不落库，状态以 ERP 为权威。`receivedQty` 只算 PO 中**同物料**行，避免未来部分转单错配
- **M11-D 重复推送防呆（无迁移）**：`push` 在 `pushNo` 为空时先按「当天 + SUCCESS + `payload_json` 完全相同」探测，命中直接回原批次并 `idempotent=true`（不新建记录、不打 ERP），明细或库存变化则照常新建；前端提示改成「今日已推送过相同明细，复用批次 RP…（ERP 请购单 PR…），未重复建单」。ERP 侧同时放开请购单作废口径（见 ERP `docs/requisition-void-and-dup-guard-design.md`）
- **M17 完工回写带生产日期（无迁移）**：`StockWriteRequest` 补齐 `supplierBatchNo / productionDate / expiryDate / shelfLifeDays / strategy`（与 ERP 同名类一一对应，缺字段就是「签名通过、接口 200、数据静默丢失」）；`WorkOrderCompletedPayload` 加 `completedDate`，`writeOutbox` 取 `actualEndTime` 的日期（**不用 `planEndTime`**：批次效期是事实记录，按计划日期算会把货架寿命算早），缺失时当天兜底；`WorkOrderCompletedHandler` 透传为 `productionDate`。**MES 不维护保质期也不算失效日期** —— 那是 ERP 物料主数据（SAP MHDHB）的责任，MES 只报「哪天生产的」
- **M18 用量口径净额化与倒冲收尾（无迁移）**：新增 `BackflushGapCalculator`（`netBackflushIssued` / `gaps` / `describe`）作为唯一净额口径，倒冲封顶、手工领料额度（`assertCumulative`）、完工缺口校验全部按 Σ(已领 − 已退)；`supplement` 加状态守卫（仅 `RELEASED/IN_PROGRESS/ON_HOLD`）并把「DONE 就拒绝」改为按净额算 gap（`planned == 0` 且真冲满才抛 30036）；`POST /orders/{id}/complete` 增 `force`（默认校验缺口抛新码 `30039`，`force=true` 写 `BACKFLUSH_GAP_ON_COMPLETE` 异常事件 + 工单备注留痕）；新增 `GET /orders/{id}/backflush/gap` 让前端直接展示缺口（损耗率公式复刻必走偏、不同物料量纲不可加，不能放前端自己汇总）。顺带修 `GET /base/operations` 的 500（chain wrapper 进分页插件）
- **M19 退料原因分类（V26）**：`wo_material_return_line` 加 `return_reason VARCHAR(32) DEFAULT 'OTHER'`，四个码 `MATERIAL_DEFECT 料废` / `PROCESS_CHANGE 工艺变更` / `OVER_ISSUE 超领退回` / `OTHER 其他`（对标 SAP 261/262 的 reason for movement、Oracle reason code）。**原因落行不落头**：一次退料里不同物料原因不同是常态；不传默认 `OTHER`、非法码抛 10001 并点名物料与可选范围（整单不落库）。码表只在后端 `ReturnReasons` 维护一份，前端用 `GET /api/v1/execution/return-reasons` 拉取。`GET /orders/{id}/material-variance` 增整单 `returnedByReason` 与行级同名数组（`reason/reasonLabel/qty`，按 料废→工艺变更→超领退回→其他 顺序，数量 0 不出现）。**原因只用于报表拆分，不参与净额/成本/库存**：不设「质量不合格」（与料废库存语义重复）、不做原因量级校验、不按原因走审批流、不做科目映射、不推给 ERP（`inv_transaction` 无原因维度）。前端：退料弹窗「退料原因」下拉（默认其他）、退料单明细原因列、工单差异区「退料按原因」摘要 + 「已退」列 tooltip。设计见 `docs/material-return-reason-design.md`
- **M20 生产报废单（V27）**：料在线上坏了要有「废掉」的结局，而不是只能退回库房（`wo_material_scrap` / `wo_material_scrap_line`，单号 `SC`，一次过账无草稿）。**报废不动库存**：只写 `SCRAP` 谱系边 + 累加 `wo_material_issue_line.scrapped_qty`，不改 `tr_batch.remaining_qty`/状态、不推 ERP 入库或出库、不生成凭证 —— 料在发料那一刻已经扣过批次与 ERP 原料仓，再算一次就是双扣（`consume()` 还会把批次扣到 0 变 `CONSUMED`，下次真要用就报「批次已消耗」）。**报废不减净耗**：净耗仍是 已发 − 已退，把损失扣进净耗等于把报废美化成「少耗」；差异视图因此单列 `scrappedQty` / `scrappedByReason`（整单 + 行级 + 计划外行）。退料与报废**共用可处理池** `已发 − 已退 − 已报废`，退料校验同步减 scrapped。原因码独立 `ScrapReasons` 四码 `MATERIAL_DEFECT 来料不良` / `PROCESS_DEFECT 加工损坏` / `TEST_CONSUME 试验消耗` / `OTHER 其他`（不复用 `ReturnReasons`：退料的「料废」是退回库房，报废的「来料不良」是不能再用），不传默认 `OTHER`、非法码抛 10001 点名物料与可选范围。冲销（对标 SAP 552）写 `SCRAP_REVERSE` 边并减回数量，**重复冲销显式拒绝**（`States.assertTransition` 对 from==to 幂等放行，二次减回会把额度改错）。不做：工序报废（报工 `scrapQty` 已覆盖）、报废回用/报废入库、审批流、金额与凭证、独立报废列表页。设计见 `docs/material-scrap-design.md`
- **M21-A 成本回读（ERP 侧，本仓只消费）**：ERP 开放平台出库/入库响应新增 `unitCost` / `costAmount`，并新增 `GET /open/v1/inventory/costs?bizNos=`（≤50，缺失单号不补空行）。MES 侧 `StockWriteResponse` 与本仓 DTO **逐字段对齐**（`batchNos/unitCost/costAmount`），`ErpOpenApiClient` 加 `fetchCosts`。金额一律「正数量 + 正金额 + direction」，出库按 `IssueResult.totalCostAmount`、跨批是加权均价
- **M21-B 领料成本落库与金额视图（V28）**：`wo_material_issue_line` 加 `issued_cost_amount` / `returned_cost_amount`（`DECIMAL(18,4)`）。**金额只有一个来源**——ERP 过账回传，MES 不自建标准价、不自己乘。三条口径不可混：① 已发成本**覆盖写**（一行只出库一次，重投回放同值，累加必翻倍）；② 已退成本**按原领料行累加**（同一行可分次退，累加才等于总退回额）；③ **成本缺失 ≠ 0**（`costed=false` 前端显示「未回填」，M21 之前的历史单不能显示成 ¥0.00）。净耗成本 = 已发 − 已退；单位成本 = 已发成本 / 实发量（数量 0 给 null）；差异金额与报废损失是「行单位成本 × 数量」的**估算**（报废只记账、退料按原单价回补，真实过账金额以 ERP 为准），UI 必须标「估算」。回写链路：`MATERIAL_ISSUED` 载荷加 `issueLineId` → `MaterialIssueHandler` 每行出库后调 `MaterialCostRecorder.recordIssuedCost`（try/catch 只 WARN，回写失败不能把已成功的出库判成失败）；`MATERIAL_RETURNED` 加 `issueLineId`（退料归到**原领料行**）→ 仅 `!response.isIdempotent()` 时 `addReturnedCost`（幂等命中说明是重放，再加一次就翻倍）。历史数据用 `POST /execution/issues/backfill-cost`（≤50 单号，领料按「物料|批次」聚合覆盖、退料按 `issueLineId` 累加且该行已 >0 跳过）从 ERP `inventory/costs` 补。前端：领料详情「成本（已发 / 已退）」两行一列 + `show-summary` 表尾只合计成本列、工单差异区「净耗成本 / 差异金额（估算）/ 报废损失（估算）」汇总条 + 行级净耗成本与差异金额（负数写 `-¥6.40` 不写 `¥-6.40`）。不做（M21-C 暂缓）：领料凭证与差异分摊、标准成本对比、工序级成本

- **M22-A 完工带工单材料成本（无迁移）**：完工入库不再按配置项 `default-inbound-price` 盲价（真机 10），改为把**本工单净耗金额**传给 ERP 定价。净额 = Σ(`issued_cost_amount` − `returned_cost_amount`)，一条 `sumNetCostByWorkOrder` 汇总（JOIN 头表 `h.status='ISSUED'`；整单红冲才改头状态，退料/报废只改行状态，所以这个过滤不会漏单）。三条不可混的口径：① **报废不冲减**（料已消耗，冲减等于把损失抹平）；② **只传总额 `materialCostAmount` 不传单价**（单价由 ERP `amount / producedQty` 折，两边各折一次必然尾差且无法归因）；③ **完整性门槛**——任一行「`issue_qty>0` 且金额 0」，或净额 ≤ 0，→ `costPending=true`，**不传金额**、回退默认价 + WARN。传 0 或半截金额会把成品成本打低，比暂用默认价更糟（M22-B 重估时可整体纠正）。幂等键 `WO:{工单号}` 不变，成本后补不改历史入库金额。新增 `WorkOrderMaterialCostCalculator`（record `Result(netAmount, complete, unfilledLines, note)`）；`WorkOrderCompletedPayload` 与 `StockWriteRequest` 同名字段逐字段对齐（历史坑：少一个字段就是签名通过、接口 200、数据静默丢失）。不做：人工与制造费用（M22-C）、成本重估（M22-B）、差异分摊（M21-C）

- **M22-B 产成品成本重估（V29）**：M22-A 的降级路径（成本没算出来 → 默认价暂估）只解决了「不把成本打成 0」，暂估价本身仍是错的。补上纠正链路：`wo_order` 加 `finished_cost_amount`（NULL = 仍是暂估，天然表达「成本没算准」）与 `finished_inbound_no`（ERP `MI…` 单号）；`FinishedCostRevaluator` 三条条件才发请求——**已完工 + `finished_cost_amount` 为空 + 净额完整**，金额取 `WorkOrderMaterialCostCalculator` 的净额（传总额，单价由 ERP 折）；成功后回写金额。触发点两处：领料投递成功后 `tryAutoRevalue`（**只 WARN，失败不能反向拖累领料投递**）、管理端 `POST /execution/orders/{id}/revalue-cost`（条件不满足直接抛 30001 并说清原因，且**不发 HTTP**）。MES 侧不算差额：入库量、在手量全在 ERP，`POST /open/v1/inventory/cost-adjust` 让 ERP 按自家数据算（幂等 `CA:{工单号}:{金额}`）。前端工单抽屉显示「成品成本已归集 ¥X（MI…）」或「按默认价暂估入库 + 按材料成本重估」按钮

- **M22-C-2 制造费用（V31）**：费用 = 人工 × `yichen.mes.cost.overhead-rate`（默认 0 = 不分摊，行为与 C-1 一致）。`wo_order.overhead_cost_amount` 单独落列（重估要「材料 + 人工 + 费用」重新合计，只存总额算不回来）；`WorkOrderOverheadCalculator.evaluate(laborAmount)` 只吃人工基数——按材料分摊会让贵料工单摊走无关费用；完工载荷 `overheadCostAmount` **为 0 时不传**（传 0 是「有费用但 0 元」，不传才是「没摊」）；`FinishedCostRevaluator.totalOf` 把三项一起做目标金额，手工与自动两条路径共用。**ERP 侧零改动**——`StockWriteRequest.overheadCostAmount` 与三项合价在 C-1 就已落地。前端工单抽屉「其中制造费用 ¥X」，字段为 null 时不显示
- **M22-C-1 人工成本（V30）**：成本从「只有材料」扩成「材料 + 人工」。`base_operation.labor_rate`（元/小时，空 = 取 `yichen.mes.cost.default-labor-rate`，两处都 0 → 该工序不计人工，**不建工作中心**——中小企业费率直接挂工序，对标 SAP 的工时费率但砍掉 KP26 期间费率）、`wo_order.labor_cost_amount` / `labor_minutes`；`WorkOrderLaborCostCalculator` 用一条 `aggregateLabor` SQL 汇总 `CONFIRMED` 报工（`work_minutes/60 × COALESCE(o.labor_rate, 默认)`，逐行不 ROUND，Java 侧四位）。三条硬口径：① **材料未归集（`costPending`）时人工也不单独入账**，整单按 `default-inbound-price` 暂估——分项缺失在 ERP 是按 0 相加的，「材料 0 + 人工 60」会把成品成本系统性打低，与 M22-A 同一条原则；② 重估目标 = 材料 + 人工（`targetAmount`），否则人工会被冲掉；③ 手工重估的守卫从「已归集就拒绝」改成「已归集**且金额与目标一致**才拒绝」，补报工会改变目标金额，必须允许再调一次。前端补 `/base/operations` 页（此前工序只有只读 api、没有维护入口，费率没地方填）：按路线筛选（`?routingId=` 带参直达）+ 人工费率列 + 表单「元/小时」`precision=4`；工艺路线行加「工序」跳转；工单抽屉显示「其中人工 ¥X（N 分钟）」

- **M22-C-3 重估分项化**：`FinishedCostRevaluator` 用私有 record `Amounts(material, labor, overhead)` 承载三项，`total()` 就是目标总额；`doRevalue(order, amounts)` 发 `targetAmount` + 三个分项给 ERP。分项只是让 ERP 单据能说清「147.2 是 3.2 + 120 + 24 来的」，差额仍按总额算。ERP 侧 `materialCostAmount` 在 M22-B 里是总额的同义词，**只有同时给了 `targetAmount` 或人工 / 费用时才当材料明细**，老调用方落空

- **M23-APS1 规则排程（V32 + V33）**：`POST /execution/orders/{id}/schedule` 只改状态、不算日期，排产另起「方案单」`wo_schedule_plan` + `wo_schedule_plan_item`（`PREVIEW` / `APPLIED` / `SUPERSEDED`），**不写任务表**（任务要到下达才存在）。算法 = EDD（交期近先排）→ 优先级升序 → id 升序；工单内按 `seq` 串行、同工位串行找最早空隙；时长 = 计划数量 × `base_operation.std_minutes` 向上取整，未填用 `yichen.mes.aps.default-operation-minutes`；日历 `base_calendar`（7 位 `work_days` + `day_start` + `day_minutes`，工位 `calendar_id` 可绑，没绑用默认日历、再没有用内置兜底）。三条自我约束：**重排排除本次工单自己的占用**（否则自己的旧计划把自己挤走）、**应用新方案把同批旧 `APPLIED` 置 `SUPERSEDED`**、**应用前再校验工单状态**（已下达/已完工的降级 `SKIPPED` 并在明细留痕）。`WorkOrderServiceImpl.release` 按 `(工单, seq)` 取最近 `APPLIED` 明细回填任务计划时间与工位（工位只在为空时填）。**交期只认 `due_time`**：`plan_end_time` 会被应用方案回写，拿它当交期就是自我参照（交期永远「按期」）；建单时若只填了 `plan_end_time` 就固化进 `due_time`，历史数据由 V33 回填，方案明细存交期快照。前端 `/execution/aps`（多选工单 + 锚点 + 预览/应用 + 汇总表含交期达成 + 明细表含交期）、`/base/calendars`（工作日历维护）、工单列表「计划时间」两行列。设计见 `docs/aps-scheduling-design.md`（§8 验收记录）
- **M23-APS2 倒排排程与交期可行性（V34）**：同一套约束正向/反向跑——`direction=FORWARD`（默认，从基准往后，答「最早何时完工」）/ `BACKWARD`（从交期往前，答「最晚何时必须开工」）。倒排排序是**交期远的先排**（先占住交期前那段，近的再往前挪）、工序按 `seq` 逆序推进、挑工位时比「结束更晚」（正排比「开始更早」）；`ApsCalendar` 新增 `previousWorkingMoment`（在班中→自身、已下班→当日下班、非工作日→上一工作日下班）与 `rewind(to, minutes)`（`[start,to)` 恰好 N 分钟），与 `advance` 同构。**无交期工单在倒排下直接不参与**（服务层在建需求前拦下，明细落 `SKIPPED` + 「工单无交期，无法倒排」，不是 `UNSCHEDULED`）。三个分析列落在该工单**每一行同值**：`earliest_end`（无限产能理论最早完工：只排这一单、busy 传空、且**忽略 `notBefore`**）、`latest_start`（无限产能最晚开工）、`feasibility`。三态分工是硬口径：`CAPACITY_LATE` = 理论最早完工晚于交期（改顺序救不了，只能改承诺或加产能）；`SCHEDULE_LATE` = 理论来得及但**本次方案**排不进去（正排看计划完工超交期、倒排看计划开工早于基准）；其余 `FEASIBLE`；无交期或没排出时间 → `null`（不猜）。倒排结果早于基准**不裁剪**（截到 now 等于伪造做不到的计划）。`summarize` 只读明细列不重算，避免预览与详情两份算法漂移；`apply` 不分方向（首工序开始 → 末工序结束），下达回填与 `SUPERSEDED` 规则不变。前端 `/execution/aps` 加方向单选、方案头方向标签、汇总表三列（最早完工/最晚开工/可行性三态 tag + tooltip）、历史方案方向列；**「交期达成」列可行性优先**（LATE 直接「来不及」，否则倒排会把工序排到基准之前、按时间比反而显示「按期」，自相矛盾）。设计见 `docs/aps-backward-scheduling-design.md`（§8 验收记录）
- **M23-APS3A 产能负荷图（无迁移）**：`GET /api/v1/aps/load?from=&to=&stationId=`（权限沿用 `exe:aps`），按「工位 × 日期」给出「已排分钟 / 日可用分钟 / 利用率 / 是否排满」。**负荷来源必须与排程占用同源**：所有 `APPLIED` 方案的 `SCHEDULED` 明细，排除 `COMPLETED`/`CANCELED` 工单——**`PREVIEW` 不占产能**（否则「图上满了、排程还能排进去」两套账）。跨天工序按**工位自己的日历**摊到天（`ApsCalendar.splitByDay`），只取 `[dayStart, dayEnd)` 的交集：夜里空档与周末都不算负荷，合计等于该工序的工作分钟（**不等于墙钟 Duration**，跨周末差 20 倍）。因为按班次裁，`已排 ≤ 可用` 是恒等——**没有「超载 >100%」这回事**，只有 `full`（= 这天的余量用光了），「排不进去」交给 APS 预览的三态去答。区间默认今天起 14 天、上限 62 天（超了抛 10001，格数会平方膨胀）；非工作日不出行。前端 `/execution/aps` 改成两个页签（方案排程 / 产能负荷），负荷表用进度条 + 显式百分比 + 空闲/正常/排满 tag。设计见 `docs/aps-capacity-load-design.md`（§3.4 记录「越班」口径为何被删掉）

- **M23-APS3B 工位并行产能（V35）**：`base_station.capacity`（一台同时做 N 件，`NOT NULL DEFAULT 1` + `CHECK >= 1`，上线后所有老工位仍是串行、行为与 APS-1/2 一致）。占用 = **⌈工作分钟 ÷ 并行度⌉，最少 1 分钟**；并行度只缩短**单段工序**的墙钟时长，**不放开「同工位两工序重叠」**，也不做工序拆分/人力/模具/准备时间。**折算必须发生在选定工位之后**：同一道工序的候选工位并行度可能不同，`ApsScheduler.OperationDemand` 因此从「一个 minutes」扩成「工作分钟 + `Map<stationId, minutes>`」，正排/倒排都用 `minutesOn(stationId)` 各自评估；先取一个数（最大/平均）都会让计划偏乐观或两头不对。**负荷图不再折算一次**（计划起止已是墙钟），格子只多透出 `capacity` 给界面标 `×N`，否则就是两套账。顺带修掉候选工位比较规则：原来只比开工时刻、同刻按工位号，导致高并行度工位永远轮不到，改成「开工最早 → 完工最早 → 工位号」（倒排对称）。改并行度只影响之后的排程，已 `APPLIED` 的方案不回算。**同时修掉 APS-1 遗留缺陷：应用方案会抹掉别的工单的占用**——原来 `supersedeOldPlans` 把旧方案整张退休，只重排一张单时同方案里其他工单的预约凭空消失（真机 `12-21` 从 `200` 掉成 `0`）。现在应用 = 「接管本次工单 + 继承其余工单的既有计划」：`carryOverOtherOrders` 原样拷未被重排的明细（时间不动、按工单去重、只拷一次），`message` 记「沿用 `<旧方案单号>` 的计划：<原说明>」（`originMessage` 剥掉上一次的前缀，避免叠成「沿用 A 的计划：沿用 B 的计划：」），方案头 `itemCount`/`orderCount` 同步累加。前端新增 `/base/stations`「工位产能」页（列表 `×N` / 「串行」+ 编辑弹窗并行产能 1–99、单位「件 / 同时」，权限沿用 `base:factory` 不新增种子），排程页负荷表工位列加 `×N 并行`、明细表加 `×N`、页脚注明「工作分钟 ÷ N」口径。设计见 `docs/aps-parallel-capacity-design.md`（§8 验收记录）

- **M25 预测与独立需求（V40，MRP 第二需求源）**：MRP 原来只有「ERP 已审核销售订单的待交行」一个需求源，备货型（MTS）业务等订单下来再排必然迟到。本段加 `mrp_demand` 表（`demand_type = FORECAST / INDEPENDENT`，单号 `FC` / `IR` + 日期 + 3 位流水，状态 `DRAFT → ACTIVE → CANCELLED`），`expand()` 在销售需求之后并入「生效且需求日落在窗口内」的本地需求，并按 `(物料, 需求日)` 与销售行合并（`orderNos` 同时保留 `SO` / `FC` / `IR`）。**核心取舍：冲销每次计算实时做、结果不落库**——落库要维护「冲销记录 + 解冲 + 预测被改小到低于已冲销量」三套状态，而每次算 MRP 本来就要全量扫需求；实时算的附带好处是销售退单/改交期刷新即恢复。冲销算法 `ForecastConsumeCalculator`（纯静态，**MRP 与预览接口共用同一段代码**，否则两个页面迟早对不上）：按物料分组，销售行按需求日排序，候选预测取「`|预测日 − 销售日| ≤ consumeDays`（默认 7，`yichen.mes.mrp.forecast-consume-days`，0–90 越界启动即失败）」，排序「日期差升序 → 同差更早的预测优先 → id」贪婪匹配，单张预测可被多张销售单合冲、单张销售单也可吃多张预测，`forecastRemainingQty` 只把「冲销后剩余」并进需求（冲光的预测不产生空行）。**独立需求不参与冲销**（它是计划员拍板的，不做审批流也不做多级会签）。三条硬口径：① `material_id` 存 **ERP 物料 id**（仓库既有约定「业务单据一律引用 erpMaterialId」，与 BOM/工单同一口径，页面 option 直接用 `erpMaterialId`）；② **ERP 不可用时预测也不进需求**（库存/在途/销售全未知，只算预测给出的是一个必然被推翻的数字，整页 `erpMissing` 明示）；冲销预览同样返回 `erpMissing=true` 而不是显示成「未被冲销」；③ 权限**沿用 `exe:workorder` 不新增种子**（与 `MrpController` 同批计划数据）。`MrpResult` 增 4 个字段：`forecastLineCount` / `independentLineCount` / `forecastConsumedQty` / `forecastRemainingQty`（`demandLineCount` / `orderCount` 保持旧语义只算销售）。前端新页 `/execution/demands`（类型/状态/关键字/日期区间 + 新建编辑弹窗 + 按状态渲染的生效/作废/删除 + `冲销明细` 抽屉逐单看来源与窗口），MRP 页加「预测（行）」「独立需求（行）」统计卡与「预测已被销售订单冲销 X，剩余 Y 进入需求」提示条。设计见 `docs/mrp-forecast-demand-design.md`（§13 验收记录）

- **M26 粗能力（RCCP，无迁移）**：回答「按现在这份计划，未来两周哪组会爆」。三个页面分工互斥、口径不能混：**MRP 净需求 = 要什么；粗能力 = 还没开工的活干不干得完；APS 产能负荷图 = 已排程的活每台还剩多少**。需求源两个：A = `MrpPlanService.netDemand` 的 `makeLines`（**直接调，不重算 BOM/供给**，重写一遍必然与 MRP 页对不上）；B = 未结工单里「没被 APPLIED 方案覆盖的工序」（B1 未下达按交期倒推、B2 已下达按 `wo_operation_task` 余量从今天正排）。**互斥按工序差集判，不按工单**——按工单判会让「排程跳过的工序」两页都不认。工时口径与排程同式 `ceil(数量 × std_minutes)`，工时未维护回退 `yichen.mes.aps.default-operation-minutes`（默认 60），至少 1 分钟；产能 = Σ(工位当日日历分钟 × `capacity`)，停用/故障/维修中的工位不进池，无 `station_type` 的工位不构成资源组。`RcpPlanner` 纯静态（`placeBackward`/`placeForward`/`fill`，`MAX_SEARCH_DAYS=365` 防死循环），**同一单当日已占用要扣减**（否则一道 3 工序的产品会自相矛盾地超自己），**跨需求叠加允许 >100%**（真机 3945/480 = 822%，这正是 RCCP 的核心输出，压成 100% 等于抹掉结论）。`overdueMinutes`（倒推穿过今天）与 `outOfWindowMinutes`（片段落到窗口外）保证「表格负荷之和 + 窗口外 = 真实工作量」；无法定位资源的分钟必须逐条点名（`NO_STATION_TYPE` / `NO_AVAILABLE_STATION` / `NO_CAPACITY`），静默丢弃会让人误以为还有余量。权限沿用 `exe:workorder`、无新表、ERP 零改动。设计见 `docs/mrp-rough-cut-capacity-design.md`（§12 验收记录）

- **M27 交期承诺 ATP/CTP（无迁移，ERP 零改动）**：`POST /api/v1/execution/atp/check`（权限沿用 `exe:workorder`，结果不落库，最多 20 行且**各行独立评估、批量内互不占量**）。**ATP** = 逐日余额投影：`现有 + 有日期在途 + 未结工单余量 − 已审核销售待交(往前兜 365 天) − 本次承诺`，承诺日取 **最后一个负余额日的次日**；**「第一个 `projected ≥ 0` 的日期」是错的**——只保护到那天，会把之后已承诺的 30 件当不存在，承诺今天的 40 会「今天余额 60」通过而第 3 天缺 10（SAP/Odoo 的可用量曲线都不允许为负）。**CTP** = 单层 BOM 材料齐套日 → 有限产能正排，产能基线**只取 B 源**（已落单未排程，与 RCCP 共用抽出的 `poolCapacity` 公式）；子件自己用同一套 ATP 投影算到位日，**算不出就整单判不可行且 `materialReadyDate=null`**（「今天齐套只是排不出来」是误读）。`binding` 五档 `DUE_DATE_OK / STOCK / MATERIAL / CAPACITY / BEYOND_HORIZON`；**`CTP_ONLY` 跳过 ATP 提前返回**，否则现有量够时用户选了「强制按产能推」却看不到任何产能结论。三条边界：无日期供给（历史 PO/PR、无交期工单）单列 `undatedSupply` 绝不参与承诺；安全库存与预测**都不参与承诺**（只做提示）；材料当天齐的文案是「材料齐备，产能按 X 剩余能力排到 …」而不是「材料齐套日 X」。前端 `/execution/atp-check`「交期承诺」：三档模式 + 可编辑行表 + 结果表（承诺日/按期·延期·不可行/卡在哪/依据）+ 展开看 ATP 投影、CTP 材料与工序片段、未定位工序 + CSV 导出。踩坑：① 判断「现有量够」必须用 `minBalance ≥ 0`，不能看「曲线第一个点是否无供给无需求」——第一个点的 demand 往往就是本次承诺量本身，真机因此写出「现有 264，靠新增供给补齐」的假话；② 与 RCCP 交叉验证要断言「CTP 只占用 RCCP **未超载**的空天」，不能断言「占用日都有负荷」——超载格的含义是「那天装不下」，不代表之后也满（真机 CTP 排在 12-29/30，RCCP 那两天负荷 0、12-28 才是最后超载日）。设计见 `docs/atp-ctp-design.md`（§12 验收记录、§12.2 实现期修正 Q9–Q12）

- **M31 采购申请审批回执（无 MES 迁移，ERP 无迁移）**：MES 推出去的请购单在 ERP 被驳回后，「看得见原因、能重推」。ERP 侧只给 `requisitions/status` 的 `RequisitionProgressView` 加 5 字段（`approvalStatus / ruleName / currentStep / totalSteps / rejectReason`），审批进度走 `common.spi.ApprovalTracePort` + `ObjectProvider`（openapi 不反向依赖 workflow，缺失时 `NONE` 且不 500）；MES 侧 `RequisitionProgress` record +5 参数、`Requirement.vue`「ERP 状态」列加三类提示（`REJECTED` 红「驳回原因」tooltip 含「点上方生成请购单」/ `RUNNING`「审批中 x/y」/ `NONE`+`SUBMITTED`「未走审批」）。**本段真正修的是一个缺陷**：`findSameSnapshotToday` 命中「今天同快照已推成功」就复用，而 ERP 在途只认 `SUBMITTED/APPROVED`——单被驳回后不进在途 → 净需求回升到原值 → 快照与驳回前**完全一致** → 必然复用。用户点「生成请购单」看到「复用批次 RP-…」，ERP 里那张单却是 `REJECTED`，等于什么都没重新买。修法是复用前先判「ERP 侧仍存活」：`ALIVE_ERP_STATUSES = {SUBMITTED, APPROVED, CONVERTED}`，无 `erpBizNo` 视为存活，回查异常/查不到一律**不复用并照常新推**（错复用 = 静默丢需求，多建单至少可作废）。三条口径：① **审批状态与单据状态分两个字段**（无规则停 `SUBMITTED` 与「审批中」在单据状态上相同）；② **`NONE` 不等于通过**（从未起流程 / 流程被取消 / 未装审批模块）；③ 驳回原因取 Flowable `DELETE_REASON_` 去「驳回：」前缀，与 ERP `ApprovalStateView` 同源。真机验收：`RP20261221-001 → PR20261221-001` 驳回后 MES 显示「已驳回 + 原因」，再点生成 → 新单 `RP20261221-002 → PR20261221-002`（`idempotent=false`）；历史已审批单显示 `NONE`（不会被误当通过）。设计见 `docs/requisition-approval-feedback-design.md`（§9 交付记录）
- **M32 安灯呼叫（V41）**：把「只由系统写、无人可见」的 `wo_exception_event` 变成工人能按、超时有人管的安灯。V41 放开 `work_order_id`、加 `source`/`station_id`/`responded_at`/`responded_by`/`escalated_at`；`source` 区分 AUTO（倒冲缺料、强行下达等自动事件）与 MANUAL（人工按按钮），**看板与升级任务只认 MANUAL**——AUTO 30 条历史事件留在台账但不进安灯口径，否则大屏长期刷红、安灯失去「有人在等」的含义。人工呼叫限 5 类（缺料/设备故障/质量问题/换型/其他），SLA 按类型配（10/5/15/20/30 分钟）60s 扫一次超时置 `ESCALATED`；`OPEN` 允许直接关闭（结果必填）、`process` 二次调用幂等不动首次响应人；看板给 7 个统计（未响应/处理中/已升级/实时超时/今日关闭/MTTA/MTTR）+ 未关闭明细 + 按类型/按工位分组；人工呼叫不写 `dev_state_span`、不自动挂起工单（避免与采集停机双计污染 OEE）。前端 PDA「呼叫」tab（5 个大按钮 + 未关闭列表）、管理页「安灯看板」、大屏安灯面板、路由与侧栏（三处同批）。测试 `AndonCallTest` 14 例 + 回归 17 例全绿，浏览器回归 28 项断言全绿。设计见 `docs/andon-call-design.md`（§10 交付记录）
- **M33 采集通道与点位（V42）**：把「MES 只能被动收设备推送」补成「MES 也能主动读 PLC」。一条通道 = 一个物理从站（`host+port+unit_id`），点位挂通道下（`semantic` 只用既有的 COUNT/SCRAP/STATE，不新造 RUN）；轮询读到值后组装 `SignalItem` 直接调**既有** `CollectorSignalService.ingest`——状态区间、聚合冲账、停机异常、自动报工、幂等五条链路一行没改。协议层是 `CollectorProtocolClient` SPI，本轮实现 `MODBUS_TCP`（**自写，不引第三方库**：只 200 行，本地仓库没有 j2mod 且长期离线构建）与 `SIM`（演示/验收用）。三条不变量：**读不到的点跳过、绝不写 0**（0 件产出会让报工悄悄少掉）；**DELTA 首轮只记基线**（PLC 里已有的累计值不是本班产量，`cur<last` 视为清零按 `cur` 计）；**状态连续两次读到同一新值才落信号**（Modbus 单次读抖动很常见，发出去再撤回要改区间和异常）。健康度 `ACTIVE/PAUSED/FAULT`：失败累加 `fail_count`、到阈值置 FAULT 但**继续尝试**、成功自愈，`PAUSED` 不被读写偷偷改回 ACTIVE。前端「设备接入」页改双 tab（设备推送 HMAC / 采集通道 PLC 直采）。**顺手补了 `CollectorDeviceController` 缺失的 `@PreAuthorize`**（同模块鉴权一次补齐）。测试 `CollectorPollTest` 11 例（含自写最小 Modbus TCP 从站验真实帧）全绿，浏览器回归 20 项全绿；真机 SIM 通道与真实 Modbus 从站各跑通一遍全链路。设计见 `docs/collector-adapter-design.md`（§9 交付记录）
- **M34 OPC-UA 适配（V43/V44）**：同一套 `CollectorProtocolClient` SPI 加第三个实现 `OPC_UA`——引 Eclipse Milo `0.6.14`（不自写协议栈），连接**按通道复用**（`channelId → OpcUaClient`，配置变/失败即重建、空闲 10 分钟回收），一次 `Read` 批量读整条通道，首个失败在**本 poll 内**重建重试一次（会话被踢/交换机抖动无需等下一轮）。四条口径：**类型以 Variant 为准**（`dataType` 在 OPC-UA 下只作登记，Boolean→1/0 供 `stateMap`）；**质量位不是 Good 就当没读到**（与 Modbus 一致：缺席 ≠ 0）；**单点坏地址只坏自己**，升通道故障只看整体失败；**地址是 NodeId 且不做大写化**（M33 的 `toUpperCase` 会破坏大小写敏感的 tag 名，按协议分支）。迁移两处：`dev_point.address` 64→255（NodeId 装不下）、`dev_channel.unit_id` 去掉 `DEFAULT 1`（否则服务层写的 NULL 被列默认值改成 1）。前端「采集通道」按协议切端口默认值（502/4840）、隐藏站号、None 策略提示、NodeId 地址提示、凭据「已配置 → 清空」。测试 `OpcUaPollTest` 12 例（含嵌入式真 Milo Server 验真实帧）全绿；真机用独立 Milo Server 跑 32 项断言（含停机进 FAULT、重启自愈、计数器归零语义）、浏览器回归 26 项全绿。设计见 `docs/opcua-adapter-design.md`（§9 交付记录）
- **M28 销售承诺日回写（无 MES 迁移，ERP V39）**：把 M27 算出的承诺日落到 ERP 销售订单行——MES 侧 `GET /api/v1/execution/atp/open-items`（ERP 已审核待交行 + 已有承诺日 + `mapped`）、`POST /api/v1/execution/atp/promises`（最多 50 行、全成功或全失败，幂等键 `MES-PROMISE-<yyyyMMddHHmm>-<内容 SHA256 前 8 位>`，同分钟同内容自动复用同键）；ERP 侧 `POST /api/v1/open/v1/sales/promises`（`SCOPE_sales:write`）+ `sales_order_item.promised_date`（V39），只接受 `APPROVED` 单、拒过去日期、已交完行拒；写回走「只带 id+version+promisedDate 的 patch + `updateById`」由乐观锁兜并发，更新 0 行报「已被他人修改」。四条口径：① **承诺日与客户要求日并存**（`promised_date` 可晚可早，改承诺绝不改 `delivery_date`）；② **承诺日绝不参与 MRP 需求日**——否则承诺一次就把需求往后推一次，缺口被自己的承诺抹平，越算越松；③ **算不出日期时不写 `null`**（`promised_date IS NULL` 固定表示「还没承诺过」），撤回承诺不做；④ 算交期必须带本行 `excludeSalesItemId`，否则这行会把自己算成已占用、承诺日系统性偏晚。**踩坑（真机才暴露）**：`SalesOpenItemView.materialId` 一度填的是 `md_material.id`（本地雪花 id），页面把它喂回 `/atp/check` → ATP 按错 id 查 ERP 库存 → 明明有 264 件现货，结论却是「窗口内给不出」。**MES 全域的 `materialId` 就是 ERP 物料 id（`md_material.erp_material_id`）**，`mapped` 只表示「md_material 有没有这条记录」，`id` 域不许在某个 DTO 里偷偷换成本地 id。页面 `/execution/atp-check` 改双页签（「手工试算」= M27 原内容、「销售待交」= 待交行表 + 算交期/写回 + 4 张统计卡 + 「算全部未承诺」逐行串行算，**不合并成一批**否则各行互相占量）。ERP 销售订单页加「承诺日」列（拖延标「晚 N」）、详情明细承诺日、CSV 列，`SalesOrderService.page` 用一次 `in` 查询回填 `latestPromiseDate` / `promiseLateCount`（不做 N+1）。验收：MES 8 例、ERP 13 例、MES 浏览器 23/23、ERP 浏览器 10/10；真机 `SO20261220-003` 承诺 12-27 写回后读得回，同键重放同一结果，过去日期/不存在行分别 10001 / 10004。设计见 `docs/sales-promise-writeback-design.md`

- **M24-A 销售订单驱动 MRP 毛需求（无 MES 迁移）**：**MRP 引擎放 MES**——BOM、工艺路线、工单都在 MES，ERP 是进销存 + 财务、没有 BOM 实体，硬在 ERP 建一套 BOM 等于造第二份真值。ERP 侧只补两件：`sales_order_item.delivery_date` / `sales_order.delivery_date`（V36，头级只做冗余、真值在行，改单一律走 service 由 `earliestDelivery` 重算）和 `GET /api/v1/open/v1/sales/open-items`（`SCOPE_sales:read`，只回 `APPROVED` 且 `delivered_qty < quantity` 的行，`from`/`to` 按交期过滤，`pageSize` 上限 200）。MES 侧 `SalesDemandPort`（**ERP 不可用返回 null，空列表 = 确实没需求**，两者混同会让计划员以为订单都交完了）→ 顶层**按物料合并**（数量相加、交期取最早、订单号全留）→ 逐个走 `BomService.explode` → 展开行再按 `materialId` 合并（层级取最浅、路径至多 3 条）→ 分自制件 / 采购件两张清单。**毛需求 ≠ 净需求**：本分段不减库存/在途/在制，页面必须显式写明否则会被照单重复采购。MAKE/BUY 判定与 `explode` 一致（有 ACTIVE BOM = MAKE），无 BOM 的顶层物料按采购处理并在 `notes` 点名（MES 没有 make/buy 主数据字段）。BOM 展开失败（成环等）**整支不进清单**并落 `skipped=BOM_ERROR`，只出成品不出料比报错更糟。设计见 `docs/mrp-sales-demand-design.md`（§8 验收记录）

- **M24-B MRP 净需求抵减（无迁移）**：净需求 = `max(0, 毛需求 − 供给)`，供给三源各自只在自己的适用范围内生效——**现库存**（ERP `inv_stock.quantity` 跨仓跨批汇总，只算非限制状态、**不扣 `locked_qty`**，与库存台账「可用量」同口径）、**采购在途**（ERP `/purchase/in-transit`，**只抵 BUY 行**）、**在制余量**（MES `wo_order` 的 `plan_qty − produced_qty − scrap_qty` 下限 0，**只抵 MAKE 行**且**只算 RELEASED / IN_PROGRESS / ON_HOLD**）。MAKE 不看在途、BUY 不看在制：同一种料的在途与在制不会同时存在，交叉抵减等于把「还没下采购单的料」算成已有。**未知必须留空不能当 0**：`netQty = null` 表达「算不出来」，写成 0 会被读成「库存为零、赶紧采购」，写成毛需求又会被当成「供给全无」。两类未知分开标记（`stockUnknown` 库存未知 → 全部行 null；`inTransitUnknown` 在途未知 → 仅 BUY 行 null）。**供给不分时间桶**（在途接口没有交期、在制也没有承诺日），远期货会抵近期缺口，页面必须显式写「未按时间分桶」并把人工复核交给计划员。ERP 新增 `GET /api/v1/open/v1/inventory/stock-summary?materialIds=`（`SCOPE_inventory:read`，上限 50、超限抛 10001；**只回有台账行的物料**——没返回即结存 0，调用方不能把它读成「查不到」；QC / 冻结量单独透出但不进可用）。MES 端口 `MaterialStockSummaryPort` 的契约与在途**故意不同**：未知返回 `null`、在途未知抛异常（适配器里 `ObjectProvider` 缺省也要返回 null，不能抛）。页面 `/execution/mrp` 加口径切换（**默认净需求**）、「只看缺口」默认开（未知行必须留下）、两类未知的 error alert、统计四项（有缺口 / 已满足 / 未知）、CSV 分毛/净两套表头；菜单与路由标题由「MRP 毛需求」改为「MRP 需求」。设计见 `docs/mrp-net-demand-design.md`（§9 验收记录）

- **M24-C MRP 落单（V37）**：把净需求变成「真实单据」——MAKE 行生成工单（到 `CREATED` 为止，不自动下达）、BUY 行经 M11-C 链路推 ERP 请购单。三条硬口径：① **已计划量也是供给**：`plannedQty` = `wo_order` 里 `CREATED / SCHEDULED` 的计划数量（与在制的 `RELEASED / IN_PROGRESS / ON_HOLD` **状态集互斥，两个字段分开统计**，对标 SAP 计划订单 vs 生产订单），因此「落单后再算净需求」自动归零，**重复点落单只会得到 `10001 没有可落单的净需求`**；② **一物料一单 + 批次留痕**：一次落单生成一个 `MR + yyyyMMdd + 4 位` 批次（`mrp_release` 表），每物料至多一张工单，`sourceType='MRP'`、`sourceOrderNo=<MR 单号>`、`dueTime` = 该物料需求日 23:59:59、`planStart/EndTime` 留空（排程归 APS）；③ **快照只追溯、不参与控制流**：`snapshot_hash` 记录本批需求指纹但**命中也不回放**——回放会让「工单被取消/删除、缺口恢复」后再也落不了单（功能锁死），防重复只靠 `plannedQty` 一道闸。失败边界：未知行（`unknownReason != null`）禁落；已满足行静默略过；缺 BOM/工艺路线/需求日 → `SKIPPED` 并点名（该行 `skipped` 里给原因，批次 `PARTIAL`），**只有一行的数据不全不能让整批失败**；ERP 推送失败则**整批回滚并在独立事务写 `FAILED`**，重试传 `releaseNo` 复用单号与幂等键（`MES-<MR单号>`）并沿用批次 from/to（否则会按新窗口重算成另一批需求）。接口 `POST /execution/mrp/release`、`GET /execution/mrp/releases?limit=`；页面加「已计划」列、「可落单」统计卡、`落单（N）`按钮 + 二次确认（数量为 0 时禁用）、落单结果弹窗（工单表 / 请购单号 / 跳过原因）、落单记录弹窗（最近 10 批 + `FAILED` 行「重试」）。设计见 `docs/mrp-release-design.md`（§11 验收记录）

- **M24-E MRP 按需求日拆行与供给时间分档（无迁移）**：M24-D 的遗留不只是显示问题——`plannedQty` 按物料汇总、需求按交期分布，落单 12-22 的 100 件后该工单会抵减该物料**全部**需求，12-30 的 300 件显示成 200，计划员照 200 补料就缺 100。所以两件事一起做：① 需求按 `(物料, 交期)` 拆行（行键 `LineKey`，BOM 展开出的子件继承**该组**交期）；② 供给按时间分档——按需求日升序逐行消耗供给池，**有日期的供给只抵它之后的需求**，每笔只消耗用掉的部分。核心 `net_i = max(0, demand_i + safety_i − (pool + Σ_{date_j ≤ date_i} dated_j))`，保证不重复抵减、不跨期乐观，且 `Σ净需求 = max(0, Σ需求 + Σ安全 − Σ供给)` 守恒。六项取舍：拆行粒度 `(物料,交期)`；**安全库存只在最早一行加一次**（独立虚拟行会造无来源工单，每行都加会放大 N 倍）；无日期的在制/已计划归 `pool` 抵所有行（当无限远等于让人重复下单）；**在途分档不做**（ERP 接口只回数量汇总，留 M24-F 与交期字段一起改）；批量策略不做；`materialCount` 修正为真正 distinct 物料数并新增 `lineCount`。**落单生成的工单按 `due_time`（= 需求日）进有日期桶**，所以落早期行不会抵减晚期行的净需求——这是本段的核心行为（`queryBuckets` 取值 `plan_end_time → due_time → 空`，排程后自动切换成「按预计完工日」）。`MrpMakeOrder` 增 `dueDate`，同物料两张工单能在落单弹窗里区分。前端：两张表加 `:row-key`（`物料@需求日`，拆行后 materialId 会重复）、需求日列提到物料名称之后、四列改名「可用库存/可用在制/可用已计划/可用在途」、统计卡改行口径、口径提示与 hint 全部重写（原「未按交期分桶 / 交期取最早」已失效）。设计见 `docs/mrp-demand-split-design.md`（§11.1 实现差异、§11.2 验收记录）

- **M24-G 采购提前期偏移与建议下单日（V39）**：MRP 补「最晚什么时候必须下单」——`md_material.lead_time_days`（V39 镜像 ERP `base_material.lead_time_days`，V24），采购件 `建议下单日 = 需求日 − 提前期`，三态 `OVERDUE` / `SOON`（今天 ~ 今天+3，沿用 M12-D 的阈值）/ `NORMAL`。四条硬口径：① **0 = 未维护，不是当天到货**（ERP 字段注释就这么写的），0 / 空 / 负数一律算不出、回 `null`，页面「—」并计入 `leadTimeMissingCount`+黄色提示条——否则功能上线第一天整列「—」会被当成没生效；② **三态只在净需求 > 0 时判定**，已满足行日期照显示但不标色（不买就没有「该动手」的意义，标红会出现「红了一片但都不用管」，统计卡与红行数也对不上）；③ **自制件不给开工日**：APS-2 倒排已输出 `latest_start` / `feasibility`，MRP 再做一次减法必然与它矛盾（APS 考虑产能/并行/日历），ERP 那个 `lead_time_days` 语义就是采购提前期；④ **实时算不落库**，落单仍推 `deliveryDate=需求日`，不改 PR、不加筛选、不在落单时校验。列定义**不用可空**：`MaterialSyncService` 走 `updateById`（跳过 null），ERP 清空提前期时旧值会残留继续算，故 `NOT NULL DEFAULT 0` + 同步 `null → 0`（专门用例锁住）。ERP 零改动（开放物料接口直出实体，字段自动透出）。前端 MRP 采购件表加「提前期」「建议下单日」两列（日期 + 「已过/临近」标签同行，列宽 140 否则标签换行行高不齐）、统计卡「已过下单日（行）」、未维护提示条、口径与 tooltip 说明来源。设计见 `docs/mrp-lead-time-offset-design.md`（§13 验收记录）

- **M24-F 采购在途按交期分档（无 MES 迁移，ERP V38）**：M24-E 把自制件的在制/已计划分到了「无日期池 + 有日期桶」，采购在途当时只能汇总（ERP 的 PO/PR 没有交期字段）。本段两端一起补：ERP 给 `pur_requisition_item` 加 `delivery_date`（V38，手工建单与开放平台推送两入口、转 PO 按行继承）、新增 `GET /api/v1/open/v1/purchase/in-transit/dated`（`物料 × 到货日（含 null=无交期）` 的桶，与汇总接口共用 `loadInTransit`，**`Σ dated.qty` 恒等于汇总值**，上限 500 桶）；MES 按 `MaterialInTransitDatedPort`（**新端口，不改被 `RequirementPlanServiceImpl` 共用的 `MaterialInTransitPort`**）取分档，`SupplyKind` 三态（WIP/PLANNED/TRANSIT）各自带 `Snapshot.datedTransit`，采购件的「有日期在途只抵它之后的需求」。**晚到的量只展示不抵减**：`MrpLine.laterSupplyQty` 汇总「交期晚于本行需求日」的在途，页面单列「后续到货」——不显示会让人以为没买、重复下单；抵减则会用还没到的货掩盖缺口。**降级三级且必须显式**：分档可用 → 正常；分档不可用（抛）→ 回落汇总并 `inTransitDated=false`（页面黄色提示「已回落汇总口径」）；汇总也失败 → `inTransitUnknown=true`、采购件净需求 null。前端 MRP 页加「后续到货」列（非零黄色斜体）+ 口径提示改写（按到货日分档、晚到的只提示不抵减），落单时每行把 `earliestDate` 作为 `deliveryDate` 推给 ERP。设计见 `docs/mrp-dated-intransit-design.md`（§13 验收记录）

- **M24-D MRP 安全库存与时间围栏（V38）**：两条口径一起补——① **安全库存并入需求侧**：`净需求 = max(0, 毛需求 + 安全库存 − 供给)`，不是「可用量 = 库存 − 安全库存」（数学等价但页面无法核对，还会让人以为库存被改小）。真值在 ERP `base_material.safety_stock`（V37，`NOT NULL DEFAULT 0`），MES 走既有物料增量同步落镜像 `md_material.safety_stock`（**两仓 `ErpMaterialDto` 同名同字段**），所以页面读的是上次同步的快照，提示条要说明来源；对 MAKE / BUY 都生效、**只加一次**，`supplyQty` 明确不含它（防重复扣）；**不设 `safetyStockUnknown`**——物料没同步过来时 BOM 都展不开，轮不到算这一项，加标志只会让前端多一个分支。② **时间围栏只作用于落单入口**：`净需求` 是事实（缺多少就是多少），`围栏` 是决策（什么时候动手），把围栏写进净需求公式会让远期缺口显示成 0，人反而漏单。请求 `fenceDays`（0 = 不限，默认 0 保证向后兼容），判定「需求日 ≤ 今天 + N 且落在 from/to 窗口」，围栏外行 `reasonCode=FENCED` 跳过、批次 `PARTIAL`；**全部被挡时 `10001` 文案带「N 行在时间围栏外」且不写 `mrp_release`**（真的没缺口与「有缺口被挡住」必须能区分）。围栏值落 `mrp_release.fence_days`，**重试不带参数则沿用**（否则同一幂等键前后落出不同的行，ERP 侧追溯断裂）；失败批次在 `markFailed` 里也要带上围栏。`GET /mrp/net-demand` 接收 `fenceDays` 但**只算 `fencedCount`**、不影响任何数量；`releaseableCount` 改为「有缺口 + 供给已知 + 在围栏内」，与落单按钮的实际结果一致。前端：围栏输入（0–365，进 URL query）、安全库存列（0 显示 `—`）、统计卡「围栏外」、落单确认文案带围栏终点与围栏外行数、结果弹窗按 `reasonCode` 配色（FENCED warning / 其余 danger）、落单记录加「围栏」列。设计见 `docs/mrp-safety-stock-fence-design.md`（§11.1 验收记录）

- **M23-APS3C 车间资源池（V36）**：`base_operation.workshop_id`（可空，空 = 不限车间，保持旧行为）。**工序可绑车间**，指定车间的工序**只在本车间内挑工位**，本车间没有类型匹配的可用工位时**不排（`UNSCHEDULED`）且不跨车间兜底**——兜底等于伪造现场做不到的计划。工位归属哪个车间**不新增列**，由 `station.line_id → base_production_line.workshop_id` 推导（避免双份真值）；派生关系算不出时按「不限」处理。三条硬口径：① 首选工位与车间冲突时**以车间为准**（车间是物理约束，首选只是偏好）；② 先按车间筛候选、再按每台工位并行度折算（与 3B 正交，不重复折算）；③ 改车间只影响之后的排程，已 `APPLIED` 的方案不回算。未排原因的文案优先用排程服务自己拼的 `blockedNotes`（`工序「X」未排程：车间「Y」内没有类型为 T 的可用工位`），调度器的通用「无可用工位」只作兜底。`PUT /base/operations/{id}` 传不存在的车间抛 `10001 车间不存在：X`，传 `null` 走显式 `lambdaUpdate().set(workshopId, null)`（`updateById` 跳 null，否则清不掉）。前端工序页加「车间」列（空显示「不限」）+ 表单「归属车间」下拉（clearable，占位「空 = 不限，全厂按类型挑工位」），`CrudList` 的 select 字段新增 `clearable` / `placeholder` 配置位；排程页脚注补「不跨车间兜底」。设计见 `docs/aps-workshop-pool-design.md`（§8 验收记录）

**测试**：61 个测试类、446 个用例（真实 PostgreSQL 全量跑通，0 失败 0 跳过；以 surefire 实跑数计，不用注解数估）——**销售承诺 8（M28）**、**交期承诺 26（M27：算法 8 + 流程 18）**、**粗能力 20（M26：算法 9 + 流程 11）**、**MRP 预测与独立需求 19（M25：流程 12 + 冲销算法 7）**、**MRP 提前期偏移与建议下单日 9（M24-G）**、**MRP 在途按交期分档 11（M24-F）**、**MRP 需求拆行与供给分档 11（M24-E）**、**MRP 安全库存与围栏 9（M24-D）**、**MRP 落单流程 10（M24-C）**、**MRP 净需求流程 8（M24-B）**、**MRP 毛需求流程 8（M24-A）**、**车间资源池流程 8（M23-APS3C）**、**工位并行产能算法 8（M23-APS3B）**、**工位并行产能流程 6（M23-APS3B）**、产能负荷算法 7（M23-APS3A）、产能负荷流程 9（M23-APS3A）、倒排算法 10（M23-APS2）、倒排流程 11（M23-APS2）、排程算法 10（M23-APS1）、排程流程 15（M23-APS1，含 APS-3B 的接管 2）、制造费用 5（M22-C-2）、人工成本 6（M22-C-1）、产成品成本重估 3（M22-B）、产成品材料成本 4（M22-A）、倒冲净额 6、净需求推送 13（含 M12-A 进度合并/降级 2、M31 驳回不复用 3）、净需求汇总 11（含 M12-B 扣在途/在途未知 2）、多级 BOM 展开 8、BOM 投入工序倒冲 6、采集信号 11（含状态区间 3）、设备 OEE 6、采集认证 5、报表计算 12、领料发料 11（含红冲 3）、HTTP 端到端 8、Outbox 投递 9（含红冲投递 1、M17 生产日期透传 1）、物料同步 8（含 M24-G 提前期 1）、制造 BOM 7、Outbox 运维 5、报表接口 5、倒冲 5、领料建议 4、退料 5、质量流程 5、完工质检载荷 6（含 M17 生产日期 1）、倒冲差异补领 5、退料原因 4（M19）、生产报废 6（M20）、用料成本 5（M21-B）、齐套校验 4、Demo 4、签名 3、工单流程 3、追溯流程 3、用料差异 3、M1 集成 2、冒烟 2。

**前端质量**：19 个页面；ID 传参全链路字符串（后端按值域序列化 + 前端文本输入）；业务错误由拦截器统一提示，页面只用 `catch` 复位状态；`public/favicon.svg` 消掉 404 噪声。

**真实浏览器回归（M7-B + M7-C）**：Playwright + 系统 Edge 逐页点，覆盖登录→菜单→新建→三级校验→物料下拉搜索→自动回填编码→保存→详情→发料→状态流转→筛选共 26 条断言，全绿。脚本 `/tmp/pw/browser-m7b.cjs`（临时文件，未入库）。

**真机验收（M8-B1 BOM）**：V16 迁移成功；curl 建 2 行 BOM（关键件 + 5% 损耗）→ 发布 → 同产品再发布 30029 → 复制得 1.1 DRAFT → 组件填自身 30030；浏览器 19 条断言全绿（菜单、列表、远程选物料自动带名称/单位、保存、详情、发布、ACTIVE 只读、复制、重复发布提示、归档、草稿筛选、无 pageerror），脚本 `/tmp/pw/browser-m14.cjs`。过程中修掉页面 `await` 未包 `catch` 导致重复发布时冒 `pageerror: Object`（踩坑 14 的同类问题）。

**真机验收（M8-B2 领料建议）**：老工单（`bom_id` 为空）按产品回退命中 `BOM-MES-E2E 1.0`，`MAT-001` 建议 105；原料仓造 100 结存后返回 `结存 100 / 缺口 5`（`MAT-002` 无库存 → null 不报缺料）；新建工单自动带出 `bomId`，产品无 BOM 的工单 `bomId=null`；浏览器 13 条断言全绿（按钮、2 行明细、105 建议量、结存缺口、BOM 提示、保存回列表、无 BOM 警告不灌行、无 pageerror），脚本 `/tmp/pw/browser-m15.cjs`。

**真机验收（M8-B3 齐套校验）**：V17 迁移成功（`sys_role` 补 `doc_no`）；探针工单（计划 50）`shortage-check` 返回 `ready=false`、`MAT-001` 需求 105 / 结存 100 / 缺口 5、`unknownCount=1`；直接下达返回 `30032 物料不齐套：MAT-001 缺 5` 且状态仍 `SCHEDULED` 无任务；`force=true` 下达成功、生成 1 个任务并落 `wo_exception_event`（`MATERIAL_SHORTAGE / OPEN / 强制下达（缺料）：MAT-001 缺 5`）；计划 20 的工单 `ready=true` 正常下达。浏览器 14 条断言全绿（缺料标记、明细缺口、库存未知提示、仅强制下达、二次确认含异常提示、强制下达后已下达、齐套正常下达、0 pageerror），脚本 `/tmp/pw/browser-m16.cjs`；6 路由冒烟 `/tmp/pw/smoke-pages.cjs` 全 PASS。回归中顺带修掉 5 个页面「ref 直接塞进请求参数」导致列表 500（踩坑 23）。

**真机验收（M8-D 倒冲差异补领）**：V20 迁移成功。历史 `BF202612160002`（`WO202612160012`，需 84 实扣 79 差 5）补领 → 新单 `MB202612160003`（`BACKFLUSH/ISSUED`，remark「倒冲差异补领：BF202612160002」）、批次 49→44、累计倒冲 84 = 需求、流水 `DONE`/`supplementedQty=5`；ERP `MES_OUT -5`。再演一轮完整缺料：`WO202612160014`（计划 40，需求 84）报工 → `BF202612160003 PARTIAL`（实扣 44 差 40），补批次 50 后**浏览器点「补领」** → `MB202612160005` 扣 40、状态变「已扣料」、补领量 40、累计仍 84；ERP 侧因结存只有 2 被拒成 `DEAD`，用 ERP 盘点（`CK20261216-001` 调到 200）+ MES Outbox 重投把 `MB...004/005` 补投成功，ERP 台账余额链 200→192→148→108 自洽。浏览器 12 条断言全绿（列表定位、部分扣料标签、补领按钮、确认框口径、成功提示、状态转已扣料、补领量 40、DONE 无补领按钮、0 pageerror），脚本 `/tmp/pw/browser-m19.cjs`

**真机验收（M20 生产报废）**：V27 迁移成功。`GET /execution/scrap-reasons` 返回 4 项（来料不良/加工损坏/试验消耗/其他）；对 `MB202612170004` 传 `reason=BAD_CODE` → `10001 物料 MAT-002 的报废原因 BAD_CODE 不在可选范围（…）` 且不落单；报废 2 件 `MATERIAL_DEFECT` → `SC202612170001`，**批次 `MAT-002-20261216-9001` 余量 8.0000 / 状态 AVAILABLE 前后完全一致**，`tr_genealogy_edge` 只多一条 `SCRAP 2.0000 报废 SC202612170001 来料不良`；再报 8 → `30040 物料 MAT-002 可报废 5，本次报 8`；不传原因报 1 → `SC202612170002 / OTHER / 其他`；此时退 5 → `30034 物料 MAT-002 可退 4，本次退 5`（共用池生效）；`material-variance` 整单 `scrappedByReason = 来料不良 2 / 其他 1`、行级 `已报废 3`、净耗仍 7、差异 −3；冲销 `SC202612170001` → `REVERSED`、`scrapped_qty` 由 3 回 1、写 `SCRAP_REVERSE 2.0000` 且原 `SCRAP` 边保留；重复冲销 → `30003 报废单 SC202612170001 已冲销，不能重复冲销`。浏览器 23 条断言全绿（报废弹窗说明/可报废列/原因默认其他/四选项、报废记录与状态 tag、明细中文原因、工单差异区「报废按原因」+「已报废」列且净耗不变、冲销二次确认与「已冲销」、0 pageerror），脚本 `/tmp/pw/browser-m20.cjs`

**真机验收（M23-APS3A 产能负荷）**：`GET /api/v1/aps/load?from=2026-12-17&to=2026-12-23` 回 `totalLoadMinutes 310 / fullCells 0`，逐日 12-18 `40/240`（17%）、12-21 `200/240`（83%）、12-22 `70/240`（29%），12-19/20 周末无格子，合计 310 = 五天明细之和；手工核对最硬的一条：`SC20261218014` 里 `WO202612180008` 的 OP20 计划 `12-18 11:20 → 12-21 09:00`（跨周末 100 分钟），负荷图落成 12-18 `40` + 12-21 `60`，**没有整笔 100 记在一天**。边界：91 天区间 → `10001 查询区间最长 62 天，当前 91 天`；未知工位 → `10004 工位不存在：999`；不传区间默认 `2026-12-18 → 12-31`（10 个工作日、310 分钟）。浏览器 30 断言全绿、零 pageerror 零 4xx（页签切换、七列、`ST-M9A / CAL-4H`、200 与 240、83%、切回方案排程工具栏仍在），脚本 `/tmp/pw/browser-aps3.cjs`，截图 `/tmp/aps3-load.png`

**真机验收（M23-APS3B 并行产能）**：V35 迁移成功（`Migrating schema "public" to version "35 - station capacity"`）。工单 `WO202612180008`（50 件、两序 5 / 2 分钟）在 `ST-M9A` capacity=1 时 OP10 `12-22 10:30 → 12-23 10:40`、OP20 收在 `12-24 08:20`；改成 2 后 OP10 `12-22 10:30 → 12-23 08:35`、OP20 `08:35 → 09:25`（单段墙钟正好减半），`ApsItemView.capacity` 回显 2；负荷 `/aps/load` 落在 `12-21 70/240`、`12-22 160/240`、`12-23 85/240`，格子 `capacity=2`，换算回工作分钟与改动前一致（没折两次）。接管缺陷复验：`SC20261218024`（2 工单 4 工序）应用后再只重排 `WO202612180008` 得 `SC20261218025`，`itemCount=4 / orderCount=2`，两条 `WO202612160002` 明细带「沿用 SC20261218024 的计划：…」且无二次嵌套，负荷仍为 70 / 160 / 85（合计 315）。浏览器 26 断言全绿（工位页 `×2`→改 1 变「串行」→改回 `×2`、方案头「工单 2 张 · 工序 4 道」、明细 `×2` 与沿用说明、负荷 `×2 并行` 与 ÷ N 脚注、零 pageerror / 零 4xx），脚本 `/tmp/pw/browser-aps3b.cjs`，截图 `/tmp/aps3b-station-capacity.png`

**真机验收（M24-A MRP 毛需求）**：ERP 重启触发 V36（`Migrating schema "public" to version "36 - sales order delivery date"`），`sales_order(_item).delivery_date` 与两个索引进库；给 MES 应用补 `sales:read` 后签名 GET `/api/v1/open/v1/sales/open-items` 回 2 行（交期 12-25 / 12-22，`dateFallback=false`，`total` 是字符串）。经 API 建 `SO20261219-001`（`MES-E2E-001` 10 @12-25、`MAT-001` 5 @12-22）→ 提交 → 审核，**头冗余交期自动落 12-22**。MES `GET /execution/mrp/sales-demand` 得 `1 单 / 2 行 / 3 物料（自制 2 + 采购 1）`：`MAT-001 25`（顶层 5 + 展开 20）、`MES-E2E-001 10`、`MAT-002 35`（成品 10 + MAT-001 25），`MAT-002` 三条路径含 `MES-E2E-001 > MAT-001 > MAT-002`，与手算一致。浏览器 27 断言全绿（菜单、路由、毛需求口径三条提示、统计四项、两表列头/数值/路径/来源订单、页脚口径、零 pageerror 零 4xx），脚本 `/tmp/pw/browser-m24a.cjs`，截图 `/tmp/m24a-mrp.png`

**真机验收（M24-B MRP 净需求）**：先发现 MES 应用 scopes 缺 `purchase:read` → `/purchase/in-transit` 回「无权限访问」，接口按设计降级成 `inTransitUnknown=true`、BUY 行 `netQty=null`（**配置缺失的表现是「净需求未知」，不是报错**）；补齐后造验收单 `SO20261219-002`（`MES-E2E-001` 500 件，提交→审核，头交期落 12-28）。净需求逐行与手算一致：`MES-E2E-001 510 = 112 库存 + 311 在制 → 净 87`（不算在制应为 398，差 311 即在制）、`MAT-001 1025 − 264 → 761`（自制 `inTransitQty=null`）、`MAT-002 1535 − (244 + 327) → 964`（采购 `wipQty=null`），统计 `shortageCount=3 / satisfiedCount=0 / unknownCount=0`。在途 327 = PO 未收 270 + PR 未转 57；**首轮真机暴露出 ERP 在途把已转单的请购量重复计入**（`MAT-002` 报 364，虚高 37），修 `OpenApiQueryService.purchaseInTransit` 按 `quantity − converted_qty` 计剩余量后归位。浏览器 21 断言全绿（默认净需求、只看缺口默认开、未按时间分桶提示、三行 87/761/964、统计「有缺口 3 / 未知 0」、毛需求列头出现「展开路径」且「净需求」列消失、菜单与标题改「MRP 需求」、零 pageerror 零 4xx），脚本 `/tmp/pw/browser-m24b.cjs`，截图 `/tmp/m24b-mrp.png`

**真机验收（M24-E 拆行与供给分档）**：ERP 造第三张已审核销售订单 `SO20261219-004`（`MES-E2E-001` 1000 件 @ 2026-12-24），与既有 `SO20261219-001`（10 件 @ 12-25）、`SO20261219-002`（500 件 @ 12-28）构成同物料三交期。**第一次查只有一行**——因为 18081 上跑的还是 M24-D 的 jar，`net-demand` 返回的是旧结构（`lineCount` 缺失、三行被合并）；重打包 + `kill -9` + 重启后立刻变 12 行（`lineCount=12 / materialCount=4`）。落单前 `MES-E2E-001` 三行毛 1000/10/500、净 **395/10/500**（库存 112 + 在制 311 + 已计划 182 共 605 先抵最近一行）。围栏 5 天落单得 `MR202612190004 / PARTIAL / fence_days=5`：工单 `WO202612190004` 395（需求日 12-24）、`WO202612190005` 1030（MAT-001）、请购 `PR20261219-002` 1470，7 行围栏外跳过且原因文案带需求日。**落单后重查：12-24 净 0、12-25 仍 10、12-28 仍 500**——晚期行一个数都没变，这正是本段要证明的点；`MAT-001` 同构。`MAT-002` 12-24 因 PR 进 ERP 在途（1291→2761）变 0，说明采购件「已落单」状态活在 ERP 而不是 MES。浏览器 17 断言全绿（三行可区分、需求日列紧跟物料名称、列名「可用库存/可用在途」、统计卡行口径、落单记录「工单 2 / 围栏 5 天 / PR20261219-002」、零 pageerror），脚本 `/tmp/pw/browser-m24e.cjs`，截图 `docs/images/m24e-mrp.png`；`npm run build` 通过
**真机验收（M24-D 安全库存与时间围栏）**：ERP 重启触发 V37（`Migrating schema "public" to version "37 - material safety stock"`），`MAT-001` 经物料页 PUT 设安全库存 50（`base_material.safety_stock=50.0000`、`updated_time` 前移）；MES 重启触发 V38（`38 - mrp safety stock fence`），`POST /base/materials/sync` 拉到 1 条更新 → `md_material.safety_stock=50.0000`。**净需求核对**：`MAT-001` 需求 1025 + 安全 50 − 供给 1025（库存 264 + 已计划 761）= **净 50**（M24-C 落单后缺口本已为 0，安全库存把它重新抬起来，正是「供给已满足需求但低于安全库存」那一类），`MAT-002`/`MES-E2E-001` 安全库存 0 行为完全不变。**围栏核对**：新建 `MAT-FAR-001` + 销售订单行 20 @ 2026-12-30 → `fenceDays=7` 时 `fencedCount=1 / releaseableCount=1`（`MAT-001` 12-22 在围栏内、`MAT-FAR-001` 12-30 出界），落单得 `MR202612190003 / PARTIAL / fence_days=7`：工单 `WO202612190003`（MAT-001 50 件）、跳过行 `MAT-FAR-001 FENCED「需求日 2026-12-30 超出落单围栏（7 天，今天起至 2026-12-26）」`、不推请购单。再以 `fenceDays=2`（终点 12-21，两行都出界）落单得 **`10001 没有可落单的净需求（1 行在时间围栏外）`**，`mrp_release` 计数 3 → 3 未增加。浏览器 23 断言全绿（接口 7 条 + 页面：围栏输入默认 0、表头「安全库存」、MAT-001 行 50、围栏 7 进 URL、统计「可落单 1 / 围栏外 1」、确认文案含「围栏 7 天」与终点 2026-12-26、取消后无新批次、落单记录显示「7 天 / 部分成功」、零 pageerror），脚本 `/tmp/pw/browser-m24d.cjs`，截图 `/tmp/m24d-mrp.png`

**真机验收（M24-C MRP 落单）**：MES 后端重启触发 V37（`Migrating schema "public" to version "37 - mrp release"`）。落单前净需求：`MAT-001` 需求 1025 / 库存 264 / **已计划 20**（库里原有 SCHEDULED 工单）/ 净 741，`MES-E2E-001` 510 / 112 / 在制 311 / 已计划 182 / 净 0，`MAT-002` 1535 / 244 / 在途 327 / 净 964。`POST /execution/mrp/release`（from 12-19 to 12-31）→ `MR202612190001 / SUCCESS / make 1 + buy 1`：自制 `WO202612190001`（MAT-001 741 件，`sourceType=MRP`、`sourceOrderNo=MR202612190001`、**`dueTime=2026-12-22 23:59:59` 即需求日**、`planStart/EndTime` 空、状态 `CREATED`），采购生成 ERP 请购单 `PR20261219-001`（`external_no=MR202612190001`、`remark=MRP 落单 MR202612190001`、行 `MAT-002 964`、`sys_open_idempotency.idem_key=MES-MR202612190001` 状态 SUCCESS）。**落单后立刻重算**：缺口 0 / 已满足 3 / 可落单 0，`MAT-001 planned 761`、`MAT-002 在途 1291`（新 PR 未转单量自动计入在途），**再点落单得到 `10001 没有可落单的净需求`**。再验「不回放」：把 `WO202612190001` 改 `CANCELED`，`MAT-001` 缺口恢复 741、`releaseableCount=1`，再落单得 **新批次 `MR202612190002` + 新工单 `WO202612190002`**（buy 0，采购已被在途覆盖），证明指纹不拦截、缺口回来就能重落。浏览器 20 断言全绿（接口读数 9 条 + 页面「已满足 3 / 可落单 0」、落单按钮可落单 0 时禁用、关掉只看缺口 3 行、表头「已计划」、MAT-001 行 761、落单记录弹窗两批 + 请购单号 + 「全部成功」、零 pageerror），脚本 `/tmp/pw/browser-m24c.cjs`，截图 `/tmp/m24c-mrp.png`

**真机验收（M23-APS3C 车间资源池）**：V36 迁移成功（`Migrating schema "public" to version "36 - operation workshop"`）。开发库造 `WS-ASM 装配车间 / LN-ASM 装配一线 / ST-ASM 装配工位（ASSEMBLE, IDLE）`，原 `ST-M9A` 补 `station_type=ASSEMBLY`。`PUT /base/operations/{id}` 传 `workshopId=999999` → `10001 车间不存在：999999`；`OP10` 绑采集验收车间、`OP20` 绑装配车间后预览 `WO202612180008` 得 `SC20261218026`：`OP10` 落 `ST-M9A`，`OP20` **未排程**并写明 `工序「包装入库」未排程：车间「装配车间」内没有类型为 ASSEMBLY 的可用工位`，**没有**跨车间兜到 `ST-M9A`；把 `OP20` 车间传 `null` 后库里真为 `NULL`，重排 `SC20261218027` 两道工序都回 `ST-M9A`。浏览器 21 断言全绿（工序页「车间」列与「不限」、弹窗「归属车间」选「装配车间」保存后行变、清空保存后回「不限」且接口复核 `null`、排程明细未排说明点名车间与类型、全表只有一处 `ST-M9A`、零 pageerror / 零 4xx），脚本 `/tmp/pw/browser-aps3c.cjs`，截图 `/tmp/aps3c-operation-workshop.png`

**真机验收（M22-C-2 制造费用）**：启动参数加 `--yichen.mes.cost.overhead-rate=0.2` → 工单 `WO202612180006`（1 件）全倒冲完工，费率 40、报工 120 分钟 → 人工 80、费用 16 → ERP `MI20261218-006` 单价 **99.2000**（3.2 + 80 + 16），`remark` =「工单成本归集 材料 3.2 + 人工 80 + 费用 16」→ 费率改 50 → 重估目标 123.2 → `CA20261218-003` 差额 **+24**、台账 439.0008（21 件、均价 20.9048）。浏览器 14 断言全 PASS、零 pageerror（脚本 `/tmp/pw/browser-m22c2.cjs`）

**真机验收（M22-C-1 人工成本）**：工序 `OP10` 费率置 30 → 工单 `WO202612180005`（1 件）全倒冲完工，报工 120 分钟 → `labor_cost_amount=60.0000`、`labor_minutes=120`；ERP `MI20261218-006` 单价 **63.2000**（材料 3.2 + 人工 60），`inv_transaction.remark` = 「工单成本归集 材料 3.2 + 人工 60」；费率改 40 → 重估目标 83.2 → `CA20261218-002` 本单 1 件、63.2 → 83.2、差额 **+20**，台账 235.8 → 315.8（均价 15.79），**不再整批覆盖**。对照 `WO202612180003`（材料 pending、人工 60）按默认价 10 暂估、人工不单独入账。浏览器 13 断言全 PASS、零 pageerror（脚本 `/tmp/pw/browser-m22c1.cjs`）

**真机验收（M22-B 成本重估）**：`WO202612180002`（计划 1、批次 `M22B-TEST-001`）下达 → 手工领料 `MR202612180002` 发 `MAT-002` 1 件（ERP 出库成本 3.20）→ **把领料行 `issued_cost_amount` 清零**（模拟成本回写未到位）→ 报工 1 件 → 工序完工 → 工单完工 `force=true`；ERP `MI20261218-002` 按默认价 **10.0000** 暂估入账（批次独立，不影响既有 17 件），MES 工单 `finished_inbound_no=MI20261218-002`、`finished_cost_amount` 为空 → 补回 3.20 → `POST /execution/orders/{id}/revalue-cost`：ERP `CA20261218-001`，`10.0000 → 3.2000`、差额 `-6.8000`、台账金额 3.2000、`inv_transaction` 多一条 `COST_ADJ / quantity 0 / cost_amount -6.8000`；MES 工单 `finished_cost_amount=3.2000` → 再调返回 `30001 已按材料成本归集（3.2）`。浏览器 11 条断言全绿（ERP 成本重估单列表/详情、MES 抽屉「成品成本已归集 / 入库成本 ¥3.20 / MI20261218-002」，零 pageerror 零 4xx），脚本 `/tmp/pw/browser-m22b.cjs`

**真机验收（M22-A 完工带材料成本）**：新建 `WO202612180001`（计划 1）下达 → 手工领料 `MR202612180001` 发 `MAT-002` 1 件 → ERP `MES_OUT -1.0000 / 3.2000 / 余额 6` → 领料行 `issued_cost_amount 3.2000` → 派工/开工/报工 1 件/工序完工 → 工单完工（`force=true` 跳过 `MAT-001` 的倒冲缺口，倒冲单 `MB202612180001` 留在草稿）→ ERP 入库 `MI20261218-001`：`quantity 1 / cost_amount 3.2000 / 余额 17`，流水 `remark = 材料成本归集 3.2`（**不再是默认价 10**）。`material-variance` 整单 `totalNetCost 3.20`。浏览器 9 条断言全绿（工单首行、差异区净耗成本 ¥3.20、说明文案「净耗成本即完工入库成本」、按单号筛出 MR 单、领料详情成本列 3.20、合计行、0 pageerror），脚本 `/tmp/pw/browser-m22a.cjs`

**真机验收（M21-B 领料成本）**：V28 迁移成功。新建工单 `WO202612170005`（计划 2）下达后手工领料 `MR202612170001` 发 2 件 `MAT-002` → Outbox `MATERIAL_ISSUED` 投递 ERP 出库（`-2.0000 / 6.4000 / 余额 5`）→ **MES 领料行 `issued_cost_amount = 6.4000` 自动回写**（响应回传 + 回写双通道）；两次退料各 1 件（`RT202612170003/004`）后 `returned_cost_amount` 由 `3.2000` 累加到 `6.4000`（累计而非覆盖）；`material-variance` 整单 `costed=true / totalNetCost 3.20 / totalVarianceCost -6.40 / totalScrappedCost 0.00`、`MAT-002` 行 `unitCost 3.20`、`MAT-001`（未发）`unitCost=null`。回填接口三种场景：已回填 → `skipped=1`；ERP 无流水的历史单 → `missing=[MB202612170004,MB202612170003]`；51 个单号 → `10001 单号最多 50 个`。手工把该行金额清零后回填 → `priced=1` 且金额回 `6.4000`（验证的是真补数，不是只改状态）。浏览器 15 条断言全绿（成本列两行、合计行 6.40、老单「未回填」、差异区三个金额标签、`-¥6.40` 会计符号、0 pageerror），脚本 `/tmp/pw/browser-m21b.cjs`

**真机验收（M12-B 净需求扣在途）**：`PO20261216-002` 订 414 已收 100 → 签名 GET `in-transit` 回 `purchaseOrderQty=314`；MES 需求汇总页 MAT-002 行显示「需求 514 / 已发 10 / 结存 90 / 在途 314 / 未出库 504 / 建议采购量 100 / 金额 320」并标「缺料」。临时摘掉 `purchase:read` 后该行变「在途未知」、建议采购量为空、`inTransitUnknownCount=1`，恢复 scope 立即回到 `100`。浏览器 10 条断言全绿、0 pageerror，脚本 `/tmp/pw/browser-m32.cjs`

**真机验收（M12-G 推送历史下单进度）**：MES 推 `RP20261216-005`（MAT-002 净需求 84 → `PR20261216-016`），ERP 审批后部分转 30 得 `PO20261216-018`，MES `pushes?withErp=true` 回 `APPROVED / 下单 30 / 请购 84 / 剩余 54`，页面行显示「30 / 84 还剩 54」；老批次 `RP20261216-004`（`PR20261216-006` 已转满）显示「414 / 414 已下完」，未转单批次仍是 `—`。浏览器 7 条断言全绿、0 pageerror，脚本 `/tmp/pw/browser-m37.cjs`。踩坑：手工 `java -jar` 启 MES 会丢 `YICHEN_MES_ERP_*` 环境变量 → 结存/在途全部「未知」、需求页建议采购量为空，必须用 `/tmp/start-mes-m7b.sh`

**真机验收（M12-A 采购执行进度回查）**：MES 应用补 `purchase:read` 后，签名 GET `docNos=PR20261216-006` 返回 `SUBMITTED / 0 / 414`；ERP 审核并转单得 `PO20261216-002`，真实部分收货 100 件（`RK20261216-001`）后再查变 `CONVERTED / PO20261216-002 / 100.0000`。MES `pushes?withErp=true` 透传 `progress`，页面行显示「已转单 / PO20261216-002 / 100 / 414」，作废批次显示「已关闭 / — / —」；浏览器 9 条断言全绿、0 pageerror，脚本 `/tmp/pw/browser-m31.cjs`。手工联调踩到「GET 逗号要编码成 %2C 否则 401」（见踩坑 43）

**真机验收（M11-D 重复推送防呆）**：MES 重启加载新 jar 后连点两次「生成请购单」→ 两次都返回 `RP20261216-004 / PR20261216-006 / idempotent=true`，ERP 单据数仍 6、MES 批次仍 4；浏览器 14 条断言全绿（ERP 已关闭单无作废/转单按钮、待审批单可作废且确认框说明不可再转单、MES 两次点击都提示复用且历史条数不变、0 pageerror），脚本 `/tmp/pw/browser-m30.cjs`

**真机验收（M11-C 生成请购单）**：V25 迁移成功（`req_purchase_push` + 权限 `exe:requirement:push` id=65 绑 ADMIN）。页面点「生成请购单」→ ERP 生成 `PR20261216-003`（`source_type=MES`、`external_no=RP20261216-001`、414×3.2=1324.80、remark「MES 净需求自动推送（1 行）」），MES `req_purchase_push` 1 条 SUCCESS 带 ERP 单号与载荷快照；同 `pushNo` 重推返回同一单号且 `idempotent=true`、ERP 未新增单据。浏览器 17 条断言全绿（按钮、二次确认行数/金额、取消不落批次、成功提示带单号、历史新增、无重试按钮、0 pageerror），脚本 `/tmp/pw/browser-m29.cjs`。过程中撞到 Docker VM 盘满导致 ERP 读接口超时、净需求全变「库存未知」（见踩坑 41）；重复点击会留下 `SUBMITTED` 悬挂单据（见踩坑 42，转 M11-D）

**真机验收（M11-A 净需求汇总）**：ERP 后端（18080）起起来后 MES 重启，`GET /execution/requirements` 返回 20 张未完工工单、`MAT-002` 需求 514（独立 SQL 核算：464 来自显式 BOM + 50 来自 bom_id 为空、由产品 ACTIVE BOM 兜底的工单，两边一致）、已发料 10（M10-A 倒冲单 `MB…0008`）→ `openDemand 504`；ERP 用 `POST /inventory/stocks/adjust` 给 `MAT-002` 在领料仓补 90 后 `onHandQty=90`、`net=414`、`amount=1324.8`（采购价 3.2）。筛选验证：`statuses=SCHEDULED` → 2 张单需求 20、净需求 0；`CREATED,SCHEDULED + onlyShortage` → 8 张单需求 160、净需求 70。20 张单耗时 0.97s。浏览器 17 条断言全绿（菜单、统计 20、净需求 414、结存 90、只看缺料、状态筛选、CSV 的 BOM 与 12 列、0 pageerror），脚本 `/tmp/pw/browser-m27.cjs`

**真机验收（M10-B 多级展开与子工单）**：V24 迁移成功（`wo_order` 三列 + `idx_wo_parent`）。把 `MAT-001` 造成自制半成品：新建 `RT-MAT001`（ACTIVE，seq 10）+ `BOM-MAT001`（组件 `MAT-002`×1，发布）。`GET /base/boms/{BOM-MES-E2E 1.2}/explode?qty=10` 返回 `L1 MAT-001 需求 20 MAKE（挂工序 10）`、`L2 MAT-002 需求 20 BUY`（半成品需求）、`L1 MAT-002 需求 10 BUY`，`maxLevel=2`；`qty=20` 时需求翻倍（40/20）。根工单 `WO202612160019`（10 台）展开子工单 → 新建 1 张 `WO202612160020`（L1、`BOM_EXPLODE`、计划 20、`parent=root=根工单`、带 `BOM-MAT001` 与 `RT-MAT001`），再展开返回「复用 1」。浏览器 18 条断言全绿（多级展开抽屉 L1/L2 与自制/采购标签、20 台重算 40/20、工单列表 L0、展开确认、结果弹窗复用 1、子工单 L1、0 pageerror），脚本 `/tmp/pw/browser-m26.cjs`。顺带修掉工单列表无排序导致新单在末页的问题

**真机验收（M10-A 按工序倒冲）**：V23 迁移成功（`base_bom_line.operation_seq` 已建列）。路线 `RT-…001` 原本只有 seq 10，先补 seq 20「包装入库」；`BOM-MES-E2E 1.1 → 1.2`：无 `routing_id` 时指定工序被 **10001** 拒，补 `routing_id` 后 `MAT-001` 挂 seq 10（2/件）、`MAT-002` 留空（末工序），归档 1.1 → 发布 1.2。工单 `WO202612160018`（10 台，工序 10/20）：**seq 10 报工 10 → 批次 MAT-001 100→80、MAT-002 不动，生成 `MB202612160007` 只含 MAT-001×20**；**seq 20 报工 10 → MAT-002 100→90、MAT-001 仍 80，`MB202612160008` 只含 MAT-002×10**，两张 `BF` 单 `DONE`。浏览器 13 条断言全绿（列表、详情「投入工序」列显示「总装」/空显「末工序」、新建弹窗未选路线时「先选路线」且 disabled、选路线后变「末工序」可编辑、0 pageerror），脚本 `/tmp/pw/browser-m25.cjs`

**真机验收（M8-E 用料差异）**：`WO202612160014`（计划 40）差异视图返回 `MAT-001 需求 84 / 已领 84 / 已退 0 / 净耗 84 / 差异 0 / MATCH`，`MAT-002`（非倒冲件未领）`差异 -40 / UNDER`。对倒冲单 `MB202612160005` 退 1（`RT202612160009`，备注「负差异验收：实际少耗 1」）后：差异行变 `已退 1 / 净耗 83 / 差异 -1 / UNDER`，倒冲记录 `BF202612160003` 显示 `已扣 40 / 已退 1 / 净耗 39`，再点补领返回 **30036**（缺口未重开）；ERP 入库行 `cost_amount=10`（该 MB 出库时成本 10，现结存 13.3058，仍按原价回冲）。浏览器 17 条断言全绿（用料差异区块/BOM 编号/差异列/倒冲记录三列/倒冲标签/退料弹窗负差异提示/0 pageerror），脚本 `/tmp/pw/browser-m21.cjs`。踩坑：工单页路由是 `/execution/wo`（不是 `/execution/orders`），行按钮是「工序」不是「任务」

**真机验收（M7-D 退料成本口径）**：ERP 抬价到 13.3333 后，`MR202612160006` 退 1 → `RT202612160008`，ERP `inv_transaction` 入账 `cost_amount=10`（原发料价）、结存 121 @ 13.3058（= (1600+10)/121，未传原价会是 13.3333）；`MR202612160008` 发 3 后整单红冲，出入库各 39.9174（= 3×13.3058 原出库价）。`sys_outbox` 载荷 `sourceIssueDocNo` 与预期一致。浏览器 9 条断言全绿（行「实发 8 / 已退 1 / 可退 7 / 部分退回」、退料记录与备注、0 pageerror），脚本 `/tmp/pw/browser-m20.cjs`

**真机验收（M7-D 补全 部分退料）**：V19 迁移成功。造 `MAT-001` 批次 `MAT-001-20261216-0002`（50），新工单 `WO202612160013` → 领料单 `MR202612160003` 发 8 → 批次 50→42；退 3 → `RT202612160001`，MES 批次 42→**45**、行 `returned_qty=3`/`PARTIAL_RETURNED`、单头仍 `ISSUED`、`RETURN` 谱系边 +3、`MATERIAL_RETURNED` SENT（`issueDocNo=RT202612160001`）；ERP `inv_transaction` 落 `MES_IN / RT202612160001 / +3 / 余额 3`。再整单红冲 → **30035**（`已有 N 笔退料记录`）。补造 `MR202612160005` 后浏览器跑 13 条断言全绿（已退/可退列、退料对话框提交、退料记录刷新、红冲被拒提示、0 pageerror），脚本 `/tmp/pw/browser-m18.cjs`。踩坑：`act()` 只有 try/finally 没 catch，红冲被业务拒绝时请求 reject 冒成 `unhandledrejection` → 控制台 `pageerror`（已补 catch 吞掉，提示仍由 request 拦截器出）

**真机验收（M8-C 倒冲）**：V18 迁移成功。**ACTIVE BOM 只读**，实际做法是复制 `BOM-MES-E2E 1.0 → 1.1 DRAFT`、把 `MAT-001` 行开倒冲、归档 1.0 后发布 1.1。造 `MAT-001` 批次 100，新工单（计划 10）下达→派工→开工→**末工序报工 10**：`BF202612160001 DONE` 生成 `MB202612160001`（`BACKFLUSH`/`ISSUED`，行 21.0000 全走一个批次），MES 批次 100→79、`MATERIAL_ISSUED` SENT、ERP `inv_stock` 100→79 且 `inv_transaction.biz_no=MB202612160001`（`MES_ISSUE -21`）。缺料路径：计划 40（需求 84 > 结存 79）被齐套闸门拦 `30032`，`force=true` 下达后报工 → `BF...0002 PARTIAL`、`MB...0002` 扣 79、批次归零、`BACKFLUSH_SHORTAGE`（`MAT-001 需 84 实扣 79（差 5）`）、报工仍成功；重复补倒冲返回 PARTIAL 不追加（符合设计）。浏览器 11 条断言全绿（BOM 详情倒冲标签、工单抽屉倒冲记录+MB 单号、领料页来源筛选与标签、0 pageerror），脚本 `/tmp/pw/browser-m17.cjs`。

**真机验收（M7-D 红冲）**：ERP 18080 + MES 18081 实跑，发料 5 → ERP 库存 70→65、批次 20→15、`MATERIAL_ISSUED` SENT；红冲 → 单据 REVERSED、批次回 20、`RETURN` 谱系边、`MATERIAL_RETURNED` SENT（`MI20261215-004`）、ERP 65→70 且 `cost_price` 仍 10（未传 price 未稀释成本）；重复红冲 30025。浏览器 13 条断言全绿（脚本 `/tmp/pw/browser-m12.cjs`）。

**真机验收（M8-F 完工质检回写）**：建 `PLAN-M8F-E2E`（`FINAL`）→ 工单 `WO202612160016`（2 台）下达 → 派工/开工/报工 2 → 检验单 `QI202612160001`（**类型继承计划 = FINAL**）→ PASS → 审核 → 工序完工 → 工单完工；`sys_outbox` 载荷 `qualityStatus=QUALIFIED / inspectionNo=QI202612160001`，投递后 ERP `inv_transaction` 落 `QUALIFIED / QI202612160001`、`quantity=2`，`sys_open_idempotency.remark` 写「外部单号:WO202612160016 质量:合格(QI202612160001)」，成品仓 15→17 成本不变；浏览器 8 条断言全绿 0 pageerror（ERP 流水抽屉「质量」列与合格标签、类型「MES 完工入库」、来源工单号；MES 工单已完工），脚本 `/tmp/pw/browser-m22.cjs`。踩坑：ERP 前端在 **5176**（5173 被易宸短剧占用）

**真机验收（M15 质检判定自动放行）**：检验单 `QI202612170001`（FINAL）判定 PASS → 确认 → `sys_outbox` 生成 `INSPECTION_DECIDED`（`inspectionNo/workOrderId/workOrderDocNo/decision/inspectionType/batchNo/confirmedAt`）→ dispatcher 投递 ERP `POST /api/v1/open/v1/inventory/quality-release`（幂等键 `UD:QI202612170001`，`externalNo` 传工单号）→ SENT，`last_error` 记 `bizNo=ST20261217-013, QC→UNRESTRICTED, qty=6.0`；ERP 台账该物料 6/0/0、自动转移单备注含检验单号。跳过（`skipped=true`，如已合格入库）按成功记 SENT，避免重试到 DEAD；`retryableCode` 加了 30001（库存不足是可重试的瞬态）。设计见 ERP `docs/stock-release-design.md`

**真机验收（M19 退料原因）**：V26 迁移成功。`GET /execution/return-reasons` 返回 4 项且顺序为 料废/工艺变更/超领退回/其他；对 `MB202612170004`（ISSUED，MAT-002 实发 10）传 `reason=BAD_CODE` → `10001 物料 MAT-002 的退料原因 BAD_CODE 不在可选范围（…）` 且不落单；传 `MATERIAL_DEFECT` 退 2 → `RT202612170001` 行上 `returnReason=MATERIAL_DEFECT / returnReasonLabel=料废`；不传原因退 1 → `RT202612170002 / OTHER / 其他`；`GET /orders/{id}/material-variance` 返回整单与行级 `returnedByReason`（料废 2、其他 1），净耗 7、差异 −3。浏览器 21 条断言全绿（退料弹窗原因列/默认其他/四选项、退料单明细中文原因、工单差异区「退料按原因：料废 2 其他 1」、0 pageerror），脚本 `/tmp/pw/browser-m19.cjs`

- **M35 停机原因与损失分析（V45）**：把「停机只有时长、没有原因」补上。新建主数据 `dev_stop_reason`（code/name/lossCategory/planned/enabled/sortNo，8 条种子），`dev_state_span` 加 `reason_code / reason_updated_by / reason_updated_time`（区间只存 code、不冗余名称）。四条口径：**只有 DOWN 能补原因**（RUNNING/IDLE 拒绝）、**同原因重复补录幂等且不刷新补录人**、**未分类单列 `UNCLASSIFIED`、绝不折算成设备故障**、**计划停机（主数据 planned=true）从可用时间扣除但仍进 `downMinutes`**（与 `/report/equipment-oee` 严格对账）。报表 `GET /report/equipment-loss` 新增，不动 `equipment-oee`：15 行瀑布（日历 = 计划 + 停机损失 + 闲置 + 缺口 + 运行；运行 = 净运行 + 降速；净运行 = 合格品 + 质量），尾差进「未采集缺口」，帕累托按原因聚合 + 类别小计，≤60 秒的 DOWN 合并成「微停」一行（不合并区间）。`LossCategory` 7 项；`STOP_REASON_IN_USE(30042)`：**被引用直接拒绝删除，停用走 `PUT enabled=false`**（删与停用是两个层次，不替用户猜）。前端两个新页：`/collector/stop-reasons`（复用 `CrudList`，行内启停用、显示停用开关）与 `/report/equipment-loss`（指标卡 / 瀑布表 / 帕累托累计条 / 未分类黄条 + 补原因抽屉）。测试 `EquipmentLossCalculatorTest` 6 例（纯计算）+ `StopReasonTest` 9 例（集成）全绿；真机造 6 条区间验瀑布自洽与 OEE 对账（down 均 70）、补原因/幂等/守卫全通；浏览器回归 `e2e/mes35-loss.mjs` 25 项全绿。设计见 `docs/stop-reason-loss-design.md`（§9 交付记录）
- **M36-A 工作日历二期：多班次 + 日期例外（V46）**：把「一天只能上一个连续班」补成「一天几个班 + 哪天不上 + 周末半天」。`base_calendar` 仍是头表（周模式 `work_days` 保留、`day_start/day_minutes` 降级为「无班次时的兜底单班」，两列不删、列表页仍显示），新增 `base_calendar_shift`（`seq/code/name/start_time/minutes/enabled`，**开始时刻 + 时长**而非起止两列，跨 24:00 自然成立）与 `base_calendar_exception`（`exception_date/type∈OFF,ON/override_start_time/work_minutes`，按日期 upsert）。引擎侧 `ApsCalendar` 重写：`ShiftDef`/`Exc`/`Interval`，`intervalsOf(d)` 按 **d-1/d/d+1 三天**合并（否则看不到前一天跨过来的夜班），跨夜后半段归**班次起始日**（保持 `Σslices == advance`），构造期 `validateNoOverlap`（同日内重叠 + 跨夜溢出与次日早班重叠都拒）；**三参构造保留**成「等价一个连续班次」，既有 4 个排程测试类零改动。口径分工：`dayMinutes()` = 模式日兜底（RCCP 名义产能继续用）、`minutesOn(date)` = 该日真实分钟（含例外，`RoughCutServiceImpl.poolCapacity` 改用它，否则「周六加班」产能算 0）。模块边界：`CalendarSpec`（base 纯 DTO）+ `CalendarFactory`（execution 转引擎）+ `CalendarSlotPort` SPI（base 定义、execution 实现），`resolveForStation` 返回 `Resolved(source∈STATION/DEFAULT/FALLBACK)`，三处排程调用点全部收敛。接口 6 个（班次 GET/PUT 全量替换、例外 GET/POST/DELETE、`preview` 14 天区间），权限沿用 `base:calendar` 不新开；`preview` 是「用户能自己核对」的唯一手段（班次配错不报错、只会把工序排到怪时间）。前端 `CalendarDetail.vue` 抽屉三页签（班次可编辑表 / 例外一行表单 / 14 天预览），`Calendar.vue` 行操作加「班次 / 例外」。顺带修掉 `StationService.updateStation`（`calendarId=null` 解绑不生效，坑 76）。测试 `WorkCalendarTest` 13 例（纯计算）+ `CalendarShiftTest` 9 例（集成，含「600 分钟工序跨午休落到次日首班」与「解析链 source」）共 **22 例全绿**；真机 17 项接口核对 + 排程核对（锚点落在 OFF 日 → 顺延周二 08:00、500 分钟 ÷ 并行度 2 跨午休到 13:10）；浏览器回归 `e2e/mes36-calendar.mjs` 21 项全绿。设计见 `docs/work-calendar-design.md`（§9 交付记录）
- **M36-B 设备日历绑定 + OEE/TEEP 班次口径（V47）**：M36-A 把日历做成了「一天几个班」，但报表仍按 24 小时窗口算分母——「三班制工厂的可用性永远算不高」的问题一点没解决。这一步把日历接到设备上，并把两个报表改成班次口径。迁移只加 `base_equipment.calendar_id`（不灌数据）。解析链 `EQUIPMENT → DEFAULT → FALLBACK`（`CalendarService.resolveForEquipment`），FALLBACK 用内置 `1111100/08:00/480` 与 `ApsCalendar.fallback()` 同参数（D12 由 base 提供 `specOf`，report 侧不许自己造第二份兜底）。为避免 N+1，`specs(Collection<Long>)` 一次取班次+例外，报表四张表各一条 SQL（D13）。**`report` 模块新增对 `base` 的单向依赖**（D10），`base` 不许反向依赖 `report`。`CalendarSlotPort` 加区间默认方法 `slots(spec, from, to)`：从 `from-1d` 起循环、与 `[from,to)` 求交、按 `shiftCode@start` 去重——**不去重的话跨夜段会被 d 与 d+1 各算一次、日历直接翻倍**。计算器重写：`SpanRow` 加 `reasonCode` + `plannedReasonCodes`（来自 `dev_stop_reason.planned`）才能把计划停机与设备故障分开（否则 A 算不出来）；班次内/外两桶（`offShiftRunMinutes` 单列，不进 A 的分母）；`missing` 并入 idle 展示但保留独立字段；新增 `loading`（计划生产/窗口）与 `teep`（OEE×loading）；**汇总的 utilization 分母是设备小时**（`windowMinutes × 设备数`），单窗口口径会把 10 台各开 480 分钟算成 480/1440。损失瀑布从 15 行变 **17 行**且**首行必须是 WINDOW 总数**（先扣后说，读者不知道从哪个数扣）：`WINDOW → OFF_SHIFT → CALENDAR → PLANNED → AVAILABLE → DOWN → 4 个细分 → IDLE → MISSING → RUN → SPEED → NET_RUN → QUALITY → GOOD`，两条恒等式 `WINDOW = OFF_SHIFT + CALENDAR`、`CALENDAR = PLANNED + DOWN + IDLE + MISSING + RUN`。前端：**新建「设备台账」页**（此前设备连维护入口都没有，只能从「设备接入」间接触及）含日历下拉；OEE 页加「日历 / 非班次」列（含来源小字与计划停机）、「利用率 / 装载」双行、TEEP 列，FALLBACK 时出黄条；损失页标题写明班次口径。测试 `EquipmentOeeTest` 11 例 + `EquipmentLossCalculatorTest` 6 例（重写既有）+ `EquipmentOeeShiftTest` 9 例 + `EquipmentLossShiftTest` 4 例 = **30 例全绿**；真机 15 项接口核对 + 手算交叉（绑 CAL-4H 1088 分钟 vs 解绑兜底 2048 分钟，差 −960 正是两套日历之差）；浏览器回归 `e2e/mes36b-equipment-calendar.mjs` 15 项全绿、`mes35-loss.mjs` 21 项（瀑布改 17 行）全绿。设计见 `docs/oee-shift-design.md`（§9 交付记录）
- **M37 设备 OEE 目标与逐日趋势（V48）**：M36-B 把分母改对了，但看「这周比上周好不好」还得自己翻 OEE 报表一天天切区间。这一步给设备加目标、给报表加趋势。迁移只加 `base_equipment.oee_target` / `availability_target`（`DECIMAL(5,2)` + `>0 AND <=100` 的 CHECK，不灌数据）。**三处共用一份「哪台设备哪段时间算上班」**：把 M36-B 里 `ReportService` 的私有 `planCalendars` 抽成 `EquipmentCalendarPlanner`（OEE / 损失 / 趋势都调它，否则三处各写一份 FALLBACK 判定迟早漂移）。**比率只有一个实现**：`EquipmentOeeCalculator` 抽出 `Ratios` + `static ratios(...)`，主循环、`summarize`、趋势区间汇总全走它，趋势页不再另写一套（D4：单日点必须等于 OEE 报表同设备同日，测试锁死；区间值由可加量重算，不是日均，比率不可加）。`EquipmentOeeTrendService` 逐日 `compute` 单台设备、`slice` 把跨天状态区间按天切段，`valid = 已采集 && 非工作日 && 非今天进行中 && 计划生产 > 0`，无效日返回 null 点不进达标率（把周末当 0% 会让正常工厂永远不达标）；未设目标时 `achievementRate` 返回 **null 而不是 0**（0 会被读成「全都未达标」）。`GET /report/equipment-oee-trend`（`equipmentId` 必填、默认 14 天上限 92 天、未来日期收口到今天、复用 `rpt:oee` 不新增权限码）。前端 `/report/oee-trend`：6 张指标卡（四比率 + 两个达标率）、四比率折线 + 目标 MarkLine（未设目标不画线）+ 无效日灰底断线、逐日明细（状态标签 + 达标标签）、口径脚注（目标为当前设置、无效日不计入、区间比率由可加量重算）；设备台账加「目标 OEE / 可用性」列与两个 `el-input-number`（`updateEquipment` 全量语义：三列传 null 即清空，坑 126）。**测试 16 例**（`EquipmentOeeTrendTest` 13 + `EquipmentTargetTest` 3）；真机 EQ-M9A 区间 summary 与 `/report/equipment-oee` 逐字段相等；浏览器回归 `e2e/mes37-oee-trend.mjs` 17 项全过。设计见 `docs/oee-target-trend-design.md`（D1–D13 / 自审 Q1–Q12 / 不做清单）

- **M38 设备保养计划与任务（V49）**：MES 设备链路一直有个断点——`dev_stop_reason` 里 `PM 计划保养` 早种下了（`planned=TRUE`），但**全库没有任何代码会产生 `reason_code='PM'` 的区间**，`MAINTENANCE` 状态也只有采集信号能写。结果保养时段被判成「空闲/未采集」，而排产里「设备在保养就跳过」的分支永远不命中。这一步补上：`base_maint_plan`（计划直接挂设备，`cycle_days/advance_days/start_date/last_done_date`）+ `base_maint_task`（`MT` 单号，`OPEN→IN_PROGRESS→DONE`、`OPEN→CANCELED`）。**下次到期日不落库**，由 `MaintDues.nextDue = (lastDone ?: startDate) + cycleDays` 实时算，所以「改周期立即生效、不用重算任何东西」；到期状态 `OVERDUE / DUE_SOON / OK` 也从剩余天数派生，页面不存第二份。**不预生成任务**：到期看板只有一台设备一个「生成任务」按钮，同一计划同到期日靠部分唯一索引 `uk_maint_task_open` + `DuplicateKeyException` 兜底（第二次点返回 `reused=true`，页面提示「已有在途任务」）。**开工**才动设备：写设备台账 `MAINTENANCE` + 落 `dev_state_span(state=MAINTENANCE, source=MAINT, reason_code=PM)`，**完成**只还原「自己制造的那个状态」（`prev_state` 快照）并把计划的 `last_done_date` 推到今天；进行中不允许取消（要中止请「完成」并写明原因），避免设备状态卡在保养态。`EquipmentStatePort` 是 base 调 collector 的唯一出口（base 不能依赖 collector，反向靠新 SPI）。**两个报表计算器同步补 case**：`EquipmentOeeCalculator` / `EquipmentLossCalculator` 原本 switch 只认 `RUNNING`/`DOWN`，`MAINTENANCE` 会落 `idle`（保养时长被算成闲置、设计价值点直接落空），现在分别进 `plannedStop` / `planned`。**前端**两个页：`/base/maint-plans`（计划列表 + 到期看板两页签、超期红/预警橙）+ `/base/maint-tasks`（开工/完成/取消、手工建临时维修），权限码 `base:maint`（迁移里动态取号，坑 48）。**测试 17 例**（`MaintPlanTest` 7 + `MaintTaskTest` 10），真机验收（EQ-M9A：建计划 → 生成 `MT202612230001` → 开工设备转 MAINTENANCE 且区间 `MAINT/PM` → 完成还原 RUNNING、计划最近完成变当天、下次到期 2027-01-22）与浏览器回归 `e2e/mes38-maint.mjs` 30 项全过。设计见 `docs/equipment-maintenance-design.md`（D1–D12 / 自审 Q1–Q10 / 不做清单）
- **M39 设备点检（V50）**：M38 管「多久保养一次」，M39 管「每班该看哪几眼、看了没有、看出问题谁来修」。`base_check_template`（模板直接挂设备，一台可多套：班前/周末，`uk_check_tpl_name` 同设备不重名 + `status ENABLED/DISABLED`）+ `base_check_item`（序号/项目/文字判据/方法/必检位，`uk_check_item_seq`）+ `base_check_sheet`（`PC` 单号、`DRAFT→SUBMITTED` 单向、`template_name` 快照、`ng_count`、`submitted_at`、`uk_check_sheet_one_per_shift` = 同设备同日期同班次唯一）+ `base_check_result`（项目名/判据/必检位**快照**、结果 `OK/NG/NA`、`handled_task_*` 回写）。**刻意不做数值上下限**：数值判异是 `qua` 模块 SPC 的地盘，两套合格率必然互咬；判据只存文字（`CHECK (result IN ('OK','NG','NA') OR NULL)`）。**模板项目整单替换**：编辑时旧行逻辑删除、新行按提交顺序重排 `seq`，所以同序号也能重来。**提交两道校验**：必检项必须都有结果（`NA` 也算填了）、`NG` 必须写现场情况；提交后连备注都不能改（点检的价值是「当时看到了什么」）。**NG 闭环 = 一键转 M38 的 `CORRECTIVE` 维修任务**（`planId=null`、title 取项目名、remark 带点检单号），转出后回写 `handled_task_id/no` 并靠 `isNull(handledTaskId)` 条件更新防并发；**这一步推翻了 M38 设计 §8 Q10「NG 自动开 `wo_exception_event`」的设想**——安灯是工单现场呼叫，base 也不能反向依赖 execution。**点检不写设备状态、不落停机区间**（不中断生产，维修任务开工时才是 M38 的 `MAINTENANCE`）。列表支持 `only=NG_UNHANDLED`（已提交 + 有 NG + 还有 NG 行没转任务）。权限码复用 `base:maint`（不新增种子）。同批修 M38 单号隐患：`MaintTask` 与点检单号改「含已逻辑删除取 max」（`maxSeqIncludingDeleted`）+ 给 `base_maint_task` 补 `uk_maint_task_doc_no`。**前端**两页：`/base/check-templates`（模板 + 项目行内增删/上下移、生成点检单弹窗）/`base/check-sheets`（填写/查看、必检项与 NG 备注前端先拦、异常项「转维修」、只看异常未处理）。**测试 13 例**（`CheckTemplateTest` 5 + `CheckSheetTest` 8），真机验收（EQ-PC-01：建模板 3 项 → 生成 `PC202612230001` → 填 OK/NG/NA → 提交 `ngCount=1` → NG 转出 `MT202612230004` → 重复转 30003、同班次再生成 10001 → 只看 NG 未处理归零）与浏览器回归 `e2e/mes39-pointcheck.mjs` 34 项全过。全量回归 **76 类 584 例 0 失败**（同机 `jxf-cloud` 同时在跑测试、其清理脚本会删掉全局 `label=org.testcontainers=true` 容器，batch 2/5/6/7/9 各重试后通过，属坑 50 而非代码问题）。设计见 `docs/equipment-pointcheck-design.md`（D1–D13 / 自审 Q1–Q12 / 不做清单）
- **M40 设备备件领用（V51）**：M38/M39 管「修不修、看哪几眼」，M40 管「修的时候用了什么件、花了多少钱」。**独立单据、不挂工单**：`wo_material_issue` 强制挂工单，备件混进去会污染工单用料差异与倒冲封顶，所以另立 `base_spare_issue`（`SP` 单号、`DRAFT→ISSUED` 单向、`equipment_id` 必填、`maint_task_id` 选填且必须同设备且状态属 `OPEN/IN_PROGRESS/DONE`（`CANCELED` 拒绝）、`issued_at`、`total_amount`）+ `base_spare_issue_line`（`doc_no/status` 两列喂 `BaseEntity`（坑 133）、`line_no`、物料 code/name/unit **快照**、`quantity>0`、行级 `issued`、`unit_cost`/`cost_amount`、`erp_biz_no`）。**出库逐行同步打 ERP**（`SpareStockPort` ← `openapi` 的 `ErpSpareStockAdapter` → `ErpOpenApiClient.outbound`，幂等键 `SP:<单号>:<行号>`）：**循环绝不能包 `@Transactional`**——ERP 库存是外部副作用，本地回滚不了，成功行立即落库、失败行留待重试；**部分成功是一等结局**（`SpareIssueOutcome{issuedLines,failedLines,allIssued,failures,message}`，消息形如「第 2 行 轴承 6204：库存不足（可用 0）」，单头仍 `DRAFT`）。金额一律取 ERP 返回的 `costAmount`（跨批加权均价，自己乘会差几厘）。**守卫**：只要有任一行已出库就不许改/删（否则 ERP 出库成孤儿），`ISSUED` 不可改不可删不可重复出库；单头置 `ISSUED` 用 `where status='DRAFT'` 条件更新并查行数，行标记 `updateById` 查行数（坑 52）。仓库取 `yichen.mes.erp.default-spare-warehouse-id` → 回落 `default-issue-warehouse-id` → 都空报 `10005` 点名配置项（不静默用 0）；拿不到端口实现也报 `10005`，绝不静默成功。列表派生 `lineCount` / `issuedCount` 由 `fillDisplay` 一次算出（前端不数明细，坑 137）；任务成本 `MaintTask.spareCost`（`exist=false`）由 `SpareIssueLineMapper.sumCostByTaskIds` **只汇总已出库行**，`page` 与 `detail` 两个出口都回填（顺手补了 `MaintTaskService.detail`，原来 `get` 直连 `getById` 连设备编码都没有，坑 58 的存量实例）。权限复用 `base:maint`。**测试 14 例**（`SpareIssueTest`，假端口 `@TestConfiguration` + 记录型实现），真机验收（`SP202612230001`：建单→快照→改单清空备注→出库因 ERP 未启用逐行报错且单据仍草稿→任务详情带 `equipmentCode`/`spareCost`）与浏览器回归 `e2e/mes40-spare.mjs` 25 项全过。全量回归 **77 类 598 例 0 失败**。设计见 `docs/equipment-spare-parts-design.md`（D1–D12 / 自审 Q1–Q12 / 不做清单 / §10 交付记录）
- **M41 设备可靠性报表（无迁移）**：M38/M39/M40 各回答一个点，M41 回答「这台设备靠不靠得住、修一次花多少钱」。`GET /api/v1/report/equipment-reliability`（`from/to/equipmentId`，纯只读聚合、零表零快照）。**故障次数用停机区间条数，不用维修单**（单据是人开的，坏了没开单会让指标虚高）：`state='DOWN'` + 原因 `loss_category='EQUIP_FAILURE'` + 非计划才算一次；原因没填/原因被删单列 `unclassifiedDownCount`、计划停机单列 `plannedDownCount`、其余原因进 `otherDown*`，三类都不进故障。**可用性与运行时长直接复用 `EquipmentOeeCalculator.compute`**，同一个窗口与 `/report/equipment-oee` 同数（用例 `availabilityMatchesOee` 按 1e-12 逐台比）；MTTR = 停机分钟 ÷ 故障次数（全天口径，含班外与等件），另给 `failureDownShiftMinutes` 与损失瀑布的「设备故障」行对账；**MTBF = 班次内运行分钟 ÷ 60 ÷ 故障次数**，无故障或无运行给 null 不写 0；「平均修复（工时）」= 任务 started→finished ÷ 完成单数，与 MTTR 并列不合并。备件成本只认 `ISSUED` 且按 `issued_at` 落窗口，`correctiveCost` 只算挂 `CORRECTIVE` 任务的单；点检异常率 = ΣNG ÷ Σ(OK+NG) 只算 `SUBMITTED`、NA 两边都不进。**合计一律池化**（Σ分子 ÷ Σ分母，平均修复用原始秒数池化），前端 `show-summary` 直接读后端 `summary`。默认近 30 天、上限 366 天（超限 10001）、`effectiveTo = min(to+1 00:00, now)`；只列窗口内有活动的设备，显式 `equipmentId` 无数据也回一行。前端 `/report/equipment-reliability`：5 张指标卡 + 10 列表 + 常驻口径说明，权限复用 `rpt:oee`。设计见 `docs/equipment-reliability-design.md`

**模块状态**：`yichen-mes-collector` 已完成一期（信号采集 → 自动报工、设备停机事件），后续可加 PLC/OPC-UA 协议适配与独立进程部署。`yichen-mes-openapi` 已完成完工入库 + 领料出库 + 质检判定放行三条回写链路。

**下一步（按顺序）：**
1. ~~采集二期：PLC/OPC-UA 协议适配、设备实时 OEE~~（M33/M34/M9-B/M35 已完成：Modbus TCP + OPC-UA 双协议、设备口径 OEE、停机原因与损失瀑布）；后续可做：班次/节假日日历接入完整 TEEP、停机原因与安灯联动（需现场数据证明有必要）
2. 倒冲"多扣"负差异（实际耗用 < 标准）的成本回冲（**ERP 侧 M21-C-2 已判定不做**：成本差异统一由成本重估与 5001 净额口径覆盖，这条要么取消、要么改成「只记差异不冲成本」，动手前先与 ERP 口径对一次）
3. ~~质检库存维度~~（ERP M14 已完成，V28；放行已由 M15 自动完成，无需人工开转移单）
4. APS-3 余下分段（见 `docs/aps-scheduling-design.md` §7）：**3A 产能负荷图、3B 工位并行产能、3C 车间资源池已完成**；3D 插单增量重排暂缓（用户已决定不做）
5. MRP 后续分段（见 `docs/mrp-sales-demand-design.md` §7、`docs/mrp-net-demand-design.md`、`docs/mrp-release-design.md`）：**M24-G 提前期偏移、M25 预测与独立需求、M26 RCCP 粗能力、M27 交期承诺 ATP/CTP、M28 销售承诺日回写已完成**；下一候选：多级 CTP 递归子件产能（M27 §9 明确不做，等真有多层齐套瓶颈再说）、RCCP 覆盖采购件/外协的占位产能、按具体工位分摊未排程需求、承诺达成率与按承诺日的逾期预警（M28 明确不做）
6. （M13-D 候选，已决定暂缓）与 ERP 合并部署：共享 network + 顶层 `deploy-all.sh` + 开放平台应用种子，见 `docs/deploy-design.md` §8

**验收标准**：`mvn test` 通过；`npm run build` 通过；启动后 `/api/v1/health` 返回 `UP`。**用例总数不要凭里程碑累加估算**——以每轮 surefire 实跑数为准（M31 全量 446 例；M32 新增 `AndonCallTest` 14 例，同时删掉 1 条随语义失效的旧负例；M33 新增 `CollectorPollTest` 11 例，全量实跑 **471 例**；M34 新增 `OpcUaPollTest` 12 例，全量实跑 **483 例**；M35 新增 `EquipmentLossCalculatorTest` 6 例 + `StopReasonTest` 9 例，全量实跑 **498 例**；M36-A 新增 `WorkCalendarTest` 13 例 + `CalendarShiftTest` 9 例，全量实跑 **520 例 / 68 类**；M36-B 重写 `EquipmentOeeTest`(11) 与 `EquipmentLossCalculatorTest`(6)、新增 `EquipmentOeeShiftTest`(9) 与 `EquipmentLossShiftTest`(4)，全量实跑见 §7 末）。

118. **占比/累计占比不要「逐项加 ratio」累加，要用「累计分子 / 分母」**：M35 帕累托第一版 `cumulative = round4(cumulative + ratio)`，真机三项 `0.4972 + 0.4972 + 0.0055 = 0.9999`，页面最后一行显示「累计 99.99%」，看着像漏了一行。改成 `cumulativeSeconds += seconds; ratio = round4(cumulativeSeconds / denom)` 后最后一行恒为 1.0。凡「逐行累计到 100%」的展示（帕累托、堆叠占比、进度条合计）都别信任浮点逐项相加
119. **`@change` 里读 `props` 的过滤条件，要先 `nextTick` 再发请求**：M35 停机原因页「显示停用」开关用 `:extra-query="{ includeDisabled }"` 传给子组件 `CrudList`，`@change` 立刻 `load()` 时**父组件的 props 还没更新**，查回来仍是「不含停用」的列表——表现为「打开了开关但停用的行还是不出现」，接口返回也完全正常，只有抓请求参数才看得出。规则：事件里要用「刚改的状态」去查，先 `await nextTick()`

120. **折叠的子菜单项不在 `innerText` 里，浏览器回归断言侧栏入口要按 DOM 数量判断**：Element Plus 的 `el-sub-menu` 收起时子项在 DOM 里但 `display:none`，而 `innerText` **只返回可见文本**，于是「侧栏有停机原因入口」这条断言在功能完全正常时也会 FAIL。改用 `page.locator('li.el-menu-item', { hasText: '停机原因' }).count() > 0`；同理凡是「元素存在但可能被折叠/隐藏」的断言，都别用整页文本
121. **两个报表对同一段时间的同一名词给了两个数字时，必须在接口 `note` 里写清口径差**：`/report/equipment-oee` 把「没采集到的时间」算进 idle，`/report/equipment-loss` 把它单列「未采集缺口」，真机同一天 OEE idle 392 而损失页 idle 49（down 都是 70，可以对齐）。两个数字都不错，但用户不知道就会认定其中一个是 bug（与坑 62「两套账龄表给两个数字」同一类）。做法：可对账的字段严格相等（`downMinutes`），不可对账的字段在 `note` 里点名说明差异来源
122. **报错「利用率/可用性算不高」这类问题，先问「分母是墙钟还是班次」**：M36-B 之前两个设备报表的分母都是 24 小时窗口，三班制工厂（每天开 12 小时）的可用性上限天然是 50%，用户无论怎么改善都不会涨。改分母这件事要连带保证四件事：① 分母（`calendarMinutes`）与窗口（`windowMinutes`）都返回给前端，否则用户看不出「少了的时间去哪了」；② 非班次时间**单列**且不进任何比率，但**`offShiftRunMinutes` 要单独留字段**（夜里偷跑的产量是事实，只是不该拿来抬高可用性）；③ 计划停机要**从可用时间里扣**（否则做保养反而降低可用性，把改善动作变成惩罚）；④ 汇总的 utilization 分母必须是 **窗口 × 设备数**，`sum(run)/window` 会让 10 台设备各开满班显示 100%。**判据：凡「某段时间不该算进产能」的报表，都要把「窗口 → 日历 → 可用」三级时间都返回**，只给一个 ratio 的报表没法人肉校验。
123. **瀑布图第一行必须是「总数」，否则读者不知道从哪个数往下扣**：M35 的 15 行瀑布第一行是「日历时间」（它自己已经是扣完非班次的结果），加「非班次时间」这一行时才发现无处可插——扣减项排在总数前面，读起来像「先减再减」。正解是先立 `WINDOW(level=0)`，再 `OFF_SHIFT(1)`、`CALENDAR(0)`，即「主层级都 level=0、扣减项 level=1、细分 level=2」，并配两条恒等式 `WINDOW = OFF_SHIFT + CALENDAR`、`CALENDAR = PLANNED + DOWN + IDLE + MISSING + RUN` 用测试锁死。**加任何新层之前先问「它挂在哪个恒等式上、加减方向是哪边」**；只加行不加恒等式，下一次改动必然把某处算重（跨夜班次在 `d` 与 `d+1` 各算一次就是同一类错误在时间维度上的版本）。
124. **日历工作日不是「七天全上」时，单日窗口的日历分钟会少算前一天的跨夜补偿——那不是 bug，是测试期望值错了**：三班制 `08:00/240 + 13:00/240 + 23:00/240`、`work_days=1111100`、窗口只取某周一一天，日历得到 540（240+240+当天 23:00 只到 24:00 的 60），而非直觉的 720——因为**周日夜班不上班，凌晨 00:00–03:00 本来就没有班**。第一版集成测试按 720 写，五个用例一起红，看着像「区间裁剪丢了 180 分钟」。修法不是改代码，是把用例的日历改成 `1111111` 让每日边界可预期（跨夜补偿在窗口内首尾相抵，7 天正好 5040）。**判据：单日窗口 + 跨夜班次 + 非全周工作日，三者同时出现时，手算一定要从「前一天上不上班」开始**；要验「非全周」就用多日窗口，别用单日。
125. **设备台账页此前根本不存在——「加个字段」前先确认页存在**：M36-B 设计里写「`Equipment.vue` 绑日历」，实现时 `ls views/base/` 才发现设备只有「设备接入」（`collector/DeviceList.vue`，那是采集配置）和报表里的只读下拉，**主数据一个编辑入口都没有**，设备全靠 seed/接口创建。补页要按坑 49 的三处走：`router/index.ts` 加路由、`views/layout/Index.vue` 手写 `menus` 加一项、权限码**复用 `base:factory`**（不新增就不必动 `sys_permission` 种子与角色授权）。**判据：设计文档写「在 XX 页面加字段」时，先 `ls` 那个目录确认文件在**；不在就先补页，别把它当成「顺手改一下」。
126. **「全量更新 + 可空列显式 `set(null)`」的接口，只带一个字段的裸实体会顺手把同组其它列清掉**：M37 `updateEquipment` 为了让页面能「清空日历 / 清空目标」，对 `calendarId` / `oeeTarget` / `availabilityTarget` 三列都做了 `set(col, null)`。测试用 `new Equipment()` + `setId` + `setOeeTarget(40)` 调它，`calendar_id` 被一并清空 → 趋势页分母突然从 720 变 480、`calendarSource=FALLBACK`，看起来极像「planner 取不到日历」（连查三轮：`specs` 有该日历、`equipmentRefs` 读到 `calendar_id`、`slots` 展开 720，单独直调 planner 还是 `EQUIPMENT`，只有「先调一次 updateEquipment 再查」才退回兜底）。**判据：现象是「同一条链路 A 场景对、B 场景退回兜底」，且 A→B 之间只调过一个更新接口 → 先查那行 DB 的相关列是不是被清成 NULL。** 规矩：这类方法在 javadoc 写明「全量更新，可空列传 null = 清空，调用方先 `getById` 再改」；测试与验收脚本造数一律整行提交，不要用只带 id 的裸实体。
127. **同一个响应里同时有「0~1 比率」和「百分数」，前端用一个格式化函数全乘 100 就会出现 8000%**：M37 趋势点的 A/P/Q/OEE 与 OEE 报表一致是 0~1，而 `achievementRate` / `availabilityAchievementRate` 后端已经是百分数（`80.0` = 80%）。前端 `ratio()` 统一 `*100` → 真机截图「可用性达标率 8000%」，而同一屏的「OEE 达标率 0%」恰好正确（0 乘 100 还是 0），**一半错一半对最容易漏**。规矩：类型/命名区分开（0~1 叫 `ratio`，百分数叫 `percent`/`Rate`），前端给两个格式化函数；DTO 里的比率字段在注释里写清是 0~1 还是 0~100，模糊名字（`achievementRate`）必须配注释。
128. **ECharts `markLine` 的标签默认贴在轴末端外侧，`grid.right` 不够就被裁成一个词**：M37 目标虚线 `label.formatter = "目标 20%"`，`grid.right: 24` 时真机截图只显示「目标」（数字被裁掉），第一反应会怀疑 formatter 写错。修法：`grid.right` 给到 72，标签用 `position: 'insideEndTop'`。**凡图内文本贴边的（markLine / markPoint / 轴 label），先按「文本宽度」给那一侧留白，再调排版；不要只看折线本身有没有出界。** 同源经验：截图回归一定要人眼看一遍，`canvas` 数量与 DOM 断言都发现不了「字被裁」。
129. **报表计算器新增一种「设备状态」时必须回去补 `case`，否则新状态静默落进 `idle`**：M38 让保养把设备置为 `MAINTENANCE` 并落区间，`EquipmentOeeCalculator` 的 switch 只有 `RUNNING`/`DOWN` 两个分支、其余走 `default → idle`，于是每段保养时长都被算成「闲置」——功能做完、测试如果只断言「区间落库了」也全绿，但设计里「保养从可用时间扣除、不算停机损失」的价值点一分没体现。`EquipmentLossCalculator` 同款（瀑布图里保养落进「闲置损失」）。修法：两处各加一个 `case "MAINTENANCE"`（前者进 `plannedStop`、后者进 `planned`）。**判定不看 `reason_code`**：状态是 `MAINTENANCE` 本身就说明是保养，比让 `PM` 原因码承担这个语义稳。**判据：凡「新增一个状态/枚举值并开始写它的区间」，先去 `grep "case \"RUNNING\""` 把每个 switch 过一遍**，别只测「数据写进去了」。
130. **`equipmentOee` 对未来按 `now` 收口，导致「查今天」的日历分钟随当前时刻漂移——断言必须挑昨天**：`MaintTaskTest.maintenanceCountsAsPlannedStop` 断言 `calendarMinutes=1440`，实得 729（当时 12:09）——`ReportService.equipmentOee` 里 `effectiveTo = to.isAfter(now) ? now : to` 把「今天」截成 `00:00 → 现在` 的半截窗口，于是同一个用例在不同时刻跑出不同数字，看着像「保养把日历吃掉了」。修法：用例改 `LocalDate day = today.minusDays(1)`，区间数据也挪到昨天。**凡报表用例断言「窗口总量」（日历分钟/可用时间/计划时间），日期一律用「已过去的完整一天」**；只有专门验证「未来收口」的用例才用今天，并断言「不超过 now」而不是具体数字。
131. **base 模块的类路径上没有 framework / spring-security，`@PreAuthorize` 与 `SecurityUtils` 都不能用**：M38 想在保养任务上记「执行人」，第一版实体加了 `executor_id` 并在服务里 `SecurityUtils.currentUserId()`——base 不依赖 framework（依赖方向 admin → base → common），编译期就缺类。同模块既有 `EquipmentController`/`CalendarController` 也没有 `@PreAuthorize`。改法：执行人用审计字段 `updated_by`（`MetaObjectHandler` 自动填），实体/迁移一律不加列；权限码 `base:maint` 只用于菜单与路由，不在 Controller 上做注解鉴权。**顺带一条**：`IService.updateById` 返回 `boolean`，要「更新了 0 行」这种并发信息得用 `baseMapper.updateById(...)` 拿 int（否则写 `int rows = updateById(e)` 直接编译错）。**判据：动手写 `@PreAuthorize` / `SecurityUtils` / `ObjectMapper` 之前，先看该模块 `pom.xml` 依赖了谁**；跨模块状态写入走 SPI（本步的 `EquipmentStatePort`），不要反向依赖。
132. **Playwright 点 `el-table` 行内按钮，必须限定「可见表格」——非激活页签的表还在 DOM 里**：M38 回归在「到期看板」点「生成任务」超时 30s，报 `element is not visible`，但 locator 明明 resolved。原因是 `el-tabs` 默认把两个 `el-tab-pane` 都渲染出来（非激活的 `display:none`），两个表里都有同名行，`.el-table__body-wrapper tbody tr` 先命中隐藏的那个；`.remain.overdue` 计数也因此是 2 而不是 1。修法：选择器全部加 `:visible`（`tbody tr:visible`、`.remain.overdue:visible`）。**这是坑 33（多个 `.el-select-dropdown`）的页签版本：凡「同一份数据在一个页面出现两次」的断言与点击，都要先想清楚命中哪一个。**

133. **明细行实体也会被 `BaseEntity` 逼出一身列：`doc_no` / `status` 一列都不能少**：M39 的 `base_check_item` / `base_check_result` 是纯明细行、语义上没有单号也没有状态，DDL 就只写了业务列——测试一跑 `CheckTemplateTest` 直接 `column "doc_no" does not exist`（`SELECT id, template_id, ... doc_no, status, ...`），5 例挂 4 例。这是坑 15 的又一次复现：**只要 `extends BaseEntity`，`doc_no`（`VARCHAR(32)`）、`status`（`VARCHAR(16)`）、`version`、`remark`、四个审计列、`deleted` 就得全在表里**，因为 MyBatis-Plus 默认查询会 SELECT 全部映射列。修法是把两列补进 DDL（同仓 `base_calendar_exception` 这种「日期例外行」也照样带 `doc_no/status`，是既有惯例）。**判据：新建任何继承 `BaseEntity` 的实体，先把 `BaseEntity` 的字段清单对着 DDL 数一遍**，不要按「这张表业务上需不需要」判断。
134. **可删的草稿单据，单号必须「含已删除取 max」，而且这条隐患会在别的里程碑被顺手踩到**：M39 点检单草稿允许删除，若单号还按 `count(*) + 1` 生成，删掉当天最后一张后序号回退、`uk_check_sheet_doc_no` 直接撞（坑 17 的第三次复现）。同一批回头查 M38 的 `base_maint_task`，它虽然当时不能删，但**取消/将来放开删除同样会踩**——所以两处一起改成 `@Select` 的 `maxSeqIncludingDeleted(head)`（`SELECT COALESCE(MAX(CAST(SUBSTRING(doc_no, 11) AS INTEGER)),0) ... LIKE CONCAT(#{head},'%')`，租户条件由拦截器拼），并给 `base_maint_task` 补上 `uk_maint_task_doc_no`。**判据：凡单据状态机里出现了「DRAFT/草稿」，或将来可能加删除按钮，单号就必须含已删除取 max**；加唯一索引是第二步，第一步是生成逻辑本身。

135. **「外部系统副作用 + 本地单据」不能放在同一个事务里，部分成功必须是「一等结局」而不是异常**：M40 备件出库逐行调 ERP `inventory/outbound`。最初很自然想写成「一个 `@Transactional` 包住循环，失败就整体回滚」——**这是错的，而且方向是反的**：ERP 的库存已经真扣了，本地回滚只能把「已扣」这件事忘掉，单据回到草稿、库里的件却少了。正确形状是：① `issue()` **不加事务**；② 每成功一行立刻用独立语句把 `issued/unit_cost/cost_amount/erp_biz_no` 落库；③ 失败行不抛异常，收进 `failures` 列表继续下一行；④ 全部行都 `issued=true` 时才用条件更新把单头置 `ISSUED`。**判据：凡「本地要记一笔、外部要动一次」的动作（调 ERP/发消息/打第三方接口），都要先问「外部已经动了、本地回滚了会怎样」**；答案不是「不会发生」，而是「一定会发生」，所以本地必须能表达「一半成功」。配套细节：幂等键用业务粒度（`SP:单号:行号`）而不是随机串，这样重试天然安全；重试时跳过已成功行，不要指望幂等键替我省掉一次调用。

136. **适配器里「业务拒绝」和「系统不可用」都要转成 `BusinessException` 并把原文带出来，别让裸异常穿透到用户面前**：`ErpSpareStockAdapter` 捕获 `ErpCallException` 后按 `isRetryable()` 分流（`40001 ERP_UNAVAILABLE` / `10005 SYSTEM_ERROR`），消息拼成「ERP 出库失败：库存不足（可用 0）」——用户需要的正是这句原文，而不是 `ErpCallException: code=xxxx`。反方向同样重要：`enabled=false`、`default-spare-warehouse-id` 没配这类**配置缺失**必须显式报错并点名配置项，绝不能「静默返回成功」或「用 0 号仓库凑一下」。与「结存查询」类适配器（失败一律返回 null = 库存未知、不阻断业务）的区别在于：**查询可以不知道，出库不能假装成功**。

137. **列表页要显示的「N/M」这类计数，不能在列表接口已经分页的情况下让前端去数明细——列表根本不返回明细**：M40 的备件单列表有「已出库 2/3」列，第一版前端写 `issuedCount(row.lines)`，而 `page()` 为了轻量不返回 `lines`，于是这一列**永远显示 0/N**，光看接口和单元测试都发现不了（浏览器回归打印出 `0/1` 才看见）。后端的修法不是「让列表也带明细」（列表带明细会拖垮分页），而是和 `lineCount` 同一次查询算出派生列 `issuedCount`，`page`/`detail` 两个出口都回填。**判据：凡是「列表里要显示、但需要另一张表才能算出来」的数字（行数、已处理数、余额、未结数），一律由后端在列表查询里一次性配上派生字段**；前端 `xxx(row.lines)` 这种写法只在「列表确实带明细」时成立。

- **M42 保养计划到期自动生成（V52）**：计划加两列 `auto_generate` / `generate_ahead_days`（CHECK `0..cycle_days`），`MaintPlanAutoService.generateDue(today)` 把计划分成 `generated / reused / notDue / disabled / noAuto / failures` 六桶并自证恒等式；建单**只**复用 `MaintTaskService.generateFromPlan`（在途去重 + `uk_maint_task_open` + `reused` 标记整条复用），超期只补当期一期；定时任务 `admin/job/MaintGenerateJob`（`@Scheduled` 02:10，开关 `yichen.mes.base.maint-generate-enabled`）跨租户扫 `SELECT DISTINCT tenant_id` 后逐租户切 `TenantContext`、`finally clear`；接口 `POST /api/v1/base/maint-plans/generate-due?today=` 与 job 同一路径，`today` 晚于今天 +7 天直接 10001；前端计划页新增「自动生成」列（`提前 N 天` / `手动`）+ 弹窗开关与「提前生成(天)」+ 顶部「立即按计划生成」（返回统计、失败清单弹窗）+ 看板「标色 / 自动开单是两套口径」说明。15 例 `MaintAutoGenerateTest`（含定时任务跨租户与上下文清理）+ 既有 `MaintPlanTest`/`MaintTaskTest` 全绿；真机 `scanned=3 generated=1 noAuto=2`，二次跑 `reused=1` 落 `MT202612230006`；浏览器回归 16 项全绿。设计见 `docs/maint-auto-generate-design.md`

155. **「超出 JS 安全整数才转字符串」的 Long 序列化会让同一个 `id` 有两种运行时类型，这是比精度截断更隐蔽的坑**：M68 之前 `JacksonConfig` 用 `SafeLongSerializer`——`|v| <= 2^53-1` 发 number、超出才发 string。于是 Flyway 种子行（`sys_role.id=1`）是 **number**、雪花行是 **string**，前端 `api/*.ts` 里 126 处 `id: number` 对前者成立、对后者是静默撒谎；任何 `row.id === 1` 在两类数据上结论相反。**修法不是「前端写 `string | number`」（那等于永久标注缺陷），而是把契约统一**：`serializerByType(Long.class, ToStringSerializer.instance)`，与 `yichen-erp` 完全一致。改全局序列化要连带核对三类字段：① `BaseEntity.version` 是 `Integer`（不经该序列化器，乐观锁不受影响，真机 `version=0` 仍是 number 就是这个证据）；② 金额数量是 `BigDecimal`；③ MyBatis-Plus 分页 `total/current/size/pages` 是 `long` → 会变字符串（见坑 156）。
156. **分页 `total` 变成字符串后 Element Plus 不一定报错，会「看着能用」**：`:total="'1'"` 靠 JS 隐式转换仍能算出页数，只在控制台打一条 `Invalid prop: type check failed for prop "total"` 的 warning，而 `console.warn` 不在多数回归脚本的采集范围里。规矩：**列表页 `total.value` 一律 `Number(data.total || 0)`**（M68 补了 `Demands.vue`、`MaterialIssue.vue` 两处裸赋值）；回归脚本把「关于 total 的 Invalid prop」列进失败条件，其余组件告警按实际情况处理（`Andon.vue` 传 `—` 给 `el-statistic` 那条已在 M68 收尾修掉，见坑 159，现在过滤里也带 `el-statistic`）。
157. **门禁规则决定了能不能分批：拦「用法」的可以分批，拦「声明」的不能**：ERP 的 id 精度治理能拆五批推进，是因为它的门禁只查 `Number(x.id)` 这类**用法**；M68 给 MES 的门禁加了 R6（`src/api` 里 id 声明成 number 直接失败），于是「改一半」的中间态**过不了 prebuild，也就过不了 CI frontend job**，只能一批改完 126 处。**判据：写门禁前先问「这条规则会不会让中间态变红」**；会，就必须一次改完，或者把该规则放到最后一批再加（本轮的取舍是一次改完，因为 R6 正是防止「新写的 api 又写回 number」的那条）。**配套：门禁必须进 CI 才算门禁** —— M68 之前 MES 的 `ci.yml` 只有一个后端 `build` job（`mvn clean package`），`prebuild` 永远不会被云端执行；本轮补了 `frontend` job（`npm ci` + `npm run build`），与 ERP 对齐。
158. **重启后端做反向验证时，「端口没释放 → 新进程 APPLICATION FAILED → curl 还打在旧进程上」会让你误判「改动没生效」**：M68 反向验证要证明 `id` 从 number 变 string，`pkill` 后只等 3 秒就起新 jar，日志里 `Port 18081 was already in use`，而 `curl` 返回的仍是旧进程（新代码）的字符串结果，看上去像「旧配置也发字符串」。三条硬要求：① 停进程要等到 `lsof -nP -iTCP:18081 -sTCP:LISTEN` 真的空（必要时 `kill -9`，优雅停机可能超过 10 秒）；② 起之前用 `unzip -p <fatjar> BOOT-INF/lib/yichen-mes-framework-*.jar | unzip -l - | grep SafeLongSerializer` 校验 jar 里到底是哪版 class；③ 用一个「不该变」的字段做对照（本轮 `version` 一直是 number），能立刻区分「全部变字符串」和「只是拿错 jar」。

159. **`el-statistic` 的 `value` 只收 `Number | Object`，带单位或占位符的指标卡不是它该干的事；连带 e2e 别把断言绑在 `.el-statistic__head` 上**：安灯看板 MTTA/MTTR 的展示值是 `12.3 分` / `—`（字符串），传给 `el-statistic` 会打 `Invalid prop: type check failed for prop "value"`——这条告警从 M32 就存在，一直没人看控制台，M68 收尾按告警白名单收紧时才被迫处理。正解是**按「要不要数值格式化」分流**：纯计数继续用 `el-statistic`，带单位/占位符的改成文本块（标题用 `var(--el-text-color-secondary)` 12px、数值 20px，与组件排版对齐）。**次生坑**：`e2e/mes32-andon.mjs` 原来是「`.el-statistic__head` 取到 7 个」，改了组件数就变 5 → 两条断言 FAIL，看上去像改坏了页面。凡 e2e 断言「有几个卡片」，绑容器子元素个数 + 容器文本（`.stats > *` 数量 + `innerText` 含全部标题）比绑具体组件类名稳，换组件不用改断言口径。

## 8. AI 开发工作流约定

1. 改完代码**必须验证**：后端 `mvn -q clean package`（含测试），前端 `npm run build`
2. 涉及新表：Flyway 新增 `V<N>__<描述>.sql` 即可（测试跑同一套迁移，不再维护测试 DDL）
3. 新增接口用 curl 做真实回归，不要只依赖 MockMvc
4. 单据类新表：头表带 `doc_no`（编号规则 `<前缀><yyyyMMdd><4位序号>`）、状态机字段
5. 提交信息格式：`<模块>: <做了什么>`（如 `base: 工厂建模 CRUD`）

76. **负荷按班次裁过，就不存在「超载 >100%」**：`splitByDay` 只取 `[dayStart, dayEnd)` 的交集，`已排 ≤ 可用` 是定义上的恒等。第一版想用「班次外分钟」造一个 `overload` 标记，结果**跨天工序的夜间空档全部被算成越班**（`11:50 → 次日 12:00` 会亮红灯，而它是排程的正常产物）。凡是「按某段时间裁过的量」，别再拿它跟总长比大小去判超载，改判「是否等于上限」(`full`)，超出的语义交给另一处口径（这里是 APS 预览的三态）
77. **切分合计等于「工作分钟」，不等于墙钟 `Duration`**：同一段 `周五 15:00 → 周一 09:30`，`Duration` 是 4260 分钟，负荷只有 150 分钟。断言写成 `sum == Duration` 的用例跨周末必红——写完先问「这段区间的墙钟时间有没有落在非工作时间」
78. **Element Plus 的 `el-progress` 一旦带 `status`，文字槽就换成状态图标**：`已排 40 / 可用 240` 那行只剩一个绿勾，`17%` 根本看不见（`innerText` 也取不到）。要数字就必须 `:show-text="false"` 再自己写一个 `<span>`，别指望 `:format` ——`status` 优先生效
79. **`el-tab-pane` 两个页签的内容同时在 DOM 里**：给排产页加页签后，`.filter-card` / `.filter-tip` / `.el-table__body` 都各命中 2 个，浏览器断言 `strict mode violation`。断言一律用 `:visible`（`.filter-card:visible`），不要用 `.last()` 猜——DOM 顺序会随后续加页签变
80. **同一个 `load(from, to, null)` 调用会歧义**：`ApsLoadService.load(LocalDate, LocalDate, Long)` 单方法时，字面量 `null` 传给第三个参数会撞上「方法不匹配」，测试里要显式 `(Long) null`
81. **并行产能折算必须在「选中工位之后」做**：同一道工序的候选工位并行度可能不同（一台 ×1、一台 ×3），先算一个数再挑工位——取最大会让排到慢工位时计划偏乐观，取平均两台都不对。做法是把「工作分钟」和「每个候选工位的占用分钟」一起带下去（`OperationDemand.minutesByStation` + `minutesOn(stationId)`），谁被选中用谁的口径
82. **并行度只缩短单段工序时长，不放开同工位重叠**：×2 是「这台同时做两件」，不是「这台能叠两张单」。若顺手把「同工位占用区间可重叠」也放开，同一条产线会被排成两份互不相干的计划。折算只动 `plan_end - plan_start`，占用期仍独占
83. **候选工位只比「开工时刻」会让高并行度工位永远轮不到**：并排时同一刻开工就按工位号决出，×3 的工位从来没机会赢。比较键要「开工最早 → 完工最早 → 工位号」（倒排「开工最晚 → 完工最晚 → 工位号」），串行场景结果与旧版完全一致，别怕改
84. **负荷图不能再折算一次**：`plan_start_time/plan_end_time` 已经是折算后的墙钟，负荷侧再除一遍并行度就是两套账（真机 60 变 30）。负荷只负责「把墙钟裁到班次里」，`capacity` 只透出给界面标 `×N`
85. **`capacity` 这类「有默认值的列」：DDL 用 `NOT NULL DEFAULT 1`，更新接口 null = 不修改**：`ADD COLUMN capacity INT NOT NULL DEFAULT 1` 让存量工位天然串行（不写回填脚本）；`StationController.normalizeCapacity` 只在「新增或缺省」时落 1，`PUT` 里传 null 表示「这次不动这一列」，否则编辑器只要没带这个字段就把并行度重置成 1
86. **应用方案是「接管 + 继承」，不是「整张旧方案退休」**：只重排一张单也把旧方案整张置 `SUPERSEDED`，同方案里其他工单的占用就凭空消失（真机 `12-21` 200 → 0，而那天其实还有别的单要做）。应用时必须把旧方案里**未被重排**的明细原样拷进新方案，并同步 `itemCount` / `orderCount`——头统计不跟着走，列表就写着「1 工单」却挂着 2 张单的明细
87. **「沿用 … 的计划：」这种自述式备注，拷贝时要剥前缀**：直接把源行的 `message` 拼上去，反复重排会叠成「沿用 A 的计划：沿用 B 的计划：…」。留痕只要一层：取源 message 里最后一个「的计划：」之后的部分（`originMessage`）
88. **JdbcTemplate 取 PG `TIMESTAMP` 回来是 `java.sql.Timestamp`**：直接强转 `LocalDateTime` 抛 `ClassCastException`，断言前要 `.toLocalDateTime()`（测试里的 `ts()` 辅助）。同理 `DATE` 回来是 `java.sql.Date`
89. **Docker 资源紧张时 Testcontainers 会「起得来又连不上」**：整套里突然一片 `HikariPool - Connection is not available` / `Connection to localhost:<随机端口> refused`，单个类重跑却全绿——先 `docker ps -a --filter label=org.testcontainers=true` 清掉残留（含 ryuk）再重跑，不要急着改代码
90. **车间归属不要往工位上加冗余列**：`base_station` 只有 `line_id`，车间由 `line.workshop_id` 推导。加一列就等于给「工位在哪个车间」造了第二份真值，产线换车间时两边必然打架；派生关系一次 `selectList` 建 map 就够
91. **指定车间的工序不许跨车间兜底**：原逻辑在「按类型挑不到」时会退化成「全厂所有可用工位」并留痕。工序一旦绑了车间，退化就等于把计划排到现场做不到的地方（真机 OP20 绑装配车间、车间里只有 ASSEMBLE 工位，却差点落回机加车间的 ST-M9A）。正确做法是落 `UNSCHEDULED` 并让说明点名「车间 + 类型」，把「缺工位」暴露给排产员
92. **首选工位与车间冲突时以车间为准**：`base_operation.default_station_id` 只是偏好，车间是物理约束。首选工位不在本车间 / 不可用时，退回「本车间内按类型挑」，而不是「尊重首选、无视车间」
93. **`PUT` 清空车间字段仍要显式 set**：`updateById` 跳过 null，前端把下拉清空后传 `workshopId=null`，不补 `lambdaUpdate().set(...)` 就会出现「界面显示不限、库里还是旧车间」——排程继续按旧车间过滤，症状极难对上（同踩坑 5 的组织页）
94. **派生到不存在的产线按「不限」处理，不要抛错**：工位 `line_id` 为空或产线已被删时，`stationWorkshop` 里没有这个工位，车间过滤会把它排除在本车间之外、又不会进「全厂」分支。实现上把「查不到车间」与其他车间区分开：工序绑了车间时该工位不可用（正确），工序没绑车间时照旧全厂（正确），不要为了「看起来有数据」给空值编一个默认车间
95. **`el-statistic` 的默认插槽不生效时，别猜组件行为**：`<el-statistic :value="0"><template #default>…</template></el-statistic>` 渲染出来仍是 `0`（DOM 里是 `<!--v-if--><span class="el-statistic__number">0</span>`），浏览器断言读到的就是 0。要展示非数字内容（日期区间、文本）直接用普通 `div + 标题` 排版，不要塞进 `Statistic`
96. **列表断言不要用 `includes` 找行**：自制件表里 `MAT-001` 行的「展开路径」含 `MES-E2E-001 > MAT-001`，用 `rows.find(t => t.includes('MES-E2E-001'))` 会命中 `MAT-001` 那一行，得到「第二行不存在」的假失败。按行首列前缀匹配（`t.trim().startsWith(code)`）
97. **ERP 分页响应的 `total` 是字符串**：`Long` 被序列化成 `"2"`，MES 客户端翻页只看 `records` 是否满页，别去 `pageData.getTotal()` 做算术
98. **Vite dev server 只监听 `localhost`（IPv6）**：Playwright 用 `http://127.0.0.1:5174` 会 `ERR_CONNECTION_REFUSED`，浏览器回归脚本的 BASE 一律写 `http://localhost:5174`；用 `curl 127.0.0.1` 探活也会得到 000，别误判成前端没起来
99. **在途算「未转单的请购量」必须扣 `converted_qty`**：M12-F 让请购单可以部分转单，行上的 `quantity` 还是原申请量，`converted_qty` 才是已经变成 PO 的部分。按 `quantity` 全家会让「已转成 PO」的量既在 PR 全量里、又在 PO 未收差额里各算一次（真机 `MAT-002` 在途 364 vs 实际 327，净需求被低估 37）。凡是从「申请量」汇总到「在途」的地方，一律 `quantity − converted_qty` 且剩余 ≤ 0 的行不计
100. **开放平台 scope 少一个，表现是「业务数据未知」而不是报错**：MES 应用缺 `purchase:read` 时 `/purchase/in-transit` 回「无权限访问」，服务层按设计降级成 `inTransitUnknown=true`、BUY 行净需求为空——页面看着像「没算出来」，日志里只有一条 WARN。部署或换应用密钥后，先核对 `sys_open_app.scopes` 是否含 `base:read,inventory:read,purchase:read,sales:read`（MES 侧读接口全部需要）
101. **默认口径要按「用户下一步动作」定，不是按「功能上线顺序」定**：MRP 页先有毛需求，加净需求后排第一的是毛需求——但计划员进页面是为了下决定（净需求），毛需求只是核对构成。默认口径放净需求，毛需求留作切换；菜单名同理，从「MRP 毛需求」改成「MRP 需求」（否则页面里一半是净需求、菜单却写着毛需求）
102. **「已计划」一类新增供给源会改掉旧测试的期望值，先确认是口径升级还是回归**：M24-C 把 `CREATED / SCHEDULED` 工单算进 `plannedQty` 并入供给后，`MrpNetDemandFlowTest.countsOnlyReleasedWorkOrders` 立刻红（`15−10` 变 `15−20`，净需求被压成 0）。这不是 bug——SAP 的计划订单本来就是供给——旧断言「SCHEDULED 不算供给」只对 M24-B 成立。修法是**让测试分开断言 `wipQty` 与 `plannedQty`**（在制仍只含 RELEASED/IN_PROGRESS/ON_HOLD），而不是把新供给源偷偷排除；凡是供给口径变更，都要在测试里保留「两个字段各自的状态集」这条边界
103. **快照指纹命中就回放 = 把功能锁死**：第一版设计想用 `snapshot_hash` 命中即回放历史批次防重复落单，但工单被取消/删除后缺口会恢复，指纹却仍是旧的，于是「明明有缺口、系统说已落过」再也落不了单。正确做法是**指纹只写库追溯、控制流只留 `plannedQty` 一道闸**：缺口回来就允许再落一批（新批次号），「为什么这次落单没有调整」靠批次表回答
104. **真机数据库容器被外部删掉时，数据卷还在**：本轮 `yichen-mes-postgres` 被并发会话/清理带走后，后端启动直接 `Connection to localhost:15433 refused`，看着像库没了；`docker volume ls` 里 `yichen-mes_yichen-mes-pgdata` 还在，`docker compose up -d postgres` 重建容器即恢复（Flyway 36 条历史与全部业务数据完好）。**先查卷再谈重建**；另外 MES compose 的 redis 映射 `16380` 与 yichen-mall 的 `yichen-mall-redis-1` 冲突，而 MES 运行时实际连 `16379`——只起 postgres 就够，别为 redis 端口冲突去改 compose
105. **Testcontainers 全量跑要「清容器 + 分批」**：同一批 50 个类连跑时 `postgres:18-alpine` 会在 initdb 阶段 `exit code 1`（`Wait strategy failed`），静态初始化抛 `ExceptionInInitializerError`，后面所有类 0.002s 连锁失败——看起来像 88 个用例回归，实际零业务断言失败。稳妥做法：每批 6–12 个类、**每批开始前 `docker rm -f` 只清 `label=org.testcontainers=true` + `ancestor=postgres:18-alpine` 的容器**（别人的 `postgres:16-alpine` 与 ryuk 不碰），失败的批次单独重跑即可定位真实失败。**另一种同源表现**：`Caused by: PSQLException: Connection to localhost:xxxxx refused` / `Failed to obtain JDBC Connection`，特征是「整类全错、`Time elapsed` 只有 3–5s、`Tests run: 1`」，且同一类单跑立刻全绿——M31 收尾那次 61 类里有 12 类这样，逐类重跑后 446 例全绿。**看到「整类集体连接错」先重跑，别改代码**
106. **登录后 `fetchMe()` 不 await，会让「刷新一下」变成侧栏只剩一项**：`userStore.setLogin` 里 `permissionCodes` 靠异步 `getMe()` 落盘，登录页拿到返回值就 `router.push`，若紧接着整页刷新（或 `/me` 首次请求失败），`localStorage.permissionCodes` 还是空数组，所有 `v-if="hasPermission(...)"` 的菜单整块消失——只剩一个不需要权限的「工作台」，且此后没有任何地方再补拉，用户只能重新登录。浏览器回归一 `goto` 就撞上（`menuItems=1`）。修法是 `setLogin` 返回 `fetchMe()` 的 Promise、登录页 `await` 后再跳转，并在布局挂载时「有 token 但权限为空」补拉一次。**凡「登录后靠第二个请求拼状态」的页面壳，都要能自愈，不能只依赖首次请求的时序**
107. **`AUTO` 系统事件与 `MANUAL` 人工呼叫共表时，统计/看板/定时任务必须按 `source` 分流**：M32 首版 `board()` 未过滤，真机 30 条从未关闭的 AUTO 事件（倒冲缺料、强行下达、完工未清缺口）全被算成「未响应/已超时」，升级任务还把 30 条一起改成 `ESCALATED`——大屏刷满红色行、今日关闭数全是 0，安灯彻底失去意义。**判据：同一张表里「机器写」和「人写」的行，回答的是两个不同问题（系统发现了什么 / 有没有人在等），凡是聚合、计数、超时、看板的地方都要显式选一边**；默认不过滤就会两边混算
109. **模拟协议的「首轮值」必须和测试假设对齐**：`SIM INCREMENT` 是「在 `simValue` 这条已有累计值上加一步」，首轮读到 `simValue + pulseQty`（模拟 PLC 里本来就有历史计数），而第一版测试假设首轮读到 `simValue`、断言差了一步。**写模拟器时把「起点 / 步长 / 首轮语义」定成一行注释，并让测试照它写**；反过来「为了让测试过」把模拟器改成首轮给 `simValue` 也不好——那就不像真实累计值了
110. **「首轮只记基线」这类时序语义，页面回归验不了，一定要放集成测试**：M33 真机的采集定时任务每 5 秒在跑，用户点「立即采集」时基线往往早就建立了，回归脚本断言「第一次采集写入 0 条」必然假失败（第一版就挂在这）。规则：**时序/幂等/边界语义放集成测试（能控制「第一轮」），页面断言只验「点得动、值在动、方向对」**；两者都写会互相拖累
111. **「能造数据」的开关必须在数据源头和页面双重标记**：SIM 通道和真实 PLC 通道在表里长得一样，一旦混进真实产量报表就是灾难。落地做法：协议列显式标「模拟」、新增通道时模拟协议的说明写在选项文案里（`SIM` 选项名带「不连硬件，用于演示/验收」）。凡 demo 播种、模拟协议、手工改库存这类入口，都要能一眼看出「这条数据是假的」
112. **`@Scheduled` 采集任务改到真机上会被「立即采集」和定时任务同时触发**：`pollNow` 与 job 走同一个 `poll()`，两边都对同一点位写 `last_value`。用 `updateById`（带 `version`）检查返回行数，0 行就跳过本轮、不覆盖对方的增量基线（与坑 52 同源：**框架不替你检查更新行数**）。同源的还有 `markChannel` 的 `fail_count`——必须用 `setSql("fail_count = COALESCE(fail_count,0) + 1")` 做库内自增，不能「读出来 +1 再写回」，否则两个轮询会丢计数
108. **浏览器回归定位表格要认「哪张表」，别用全局 `.el-table__row`**：M32 安灯页有 3 张表（未关闭明细 + 按类型 + 按工位），`page.locator('.el-table__row').count()` 得到 3，「关闭后主表清空」断言直接假失败；给主表加 `class="main-table"` 后按类定位才稳。同一页多表时不要用 `.first()` / `.nth()` 猜 DOM 顺序——加一个语义 class 成本最低
113. **Java 17 上引 Milo 必须显式补 JAXB**：Milo 0.6 生成自签证书走 `javax.xml.bind.DatatypeConverter`（JDK 11 起已移除），测试第一轮 **9/10 例** `NoClassDefFound javax/xml/bind/DatatypeConverter`，看堆栈全在 `SelfSignedCertificateGenerator`，很容易误判成「Server 起不来」。修法：`javax.xml.bind:jaxb-api:2.3.1`（test scope 够，生产客户端连 None 端点不生成证书）。注意 `org.glassfish.jaxb:jaxb-runtime` 提供的是 `jakarta.xml.bind` 命名空间，**补不上 `javax.xml.bind`** —— 报缺类先去 `~/.m2` 看 Milo 的 pom 有没有声明、再补对命名空间
114. **Milo 的 `AddressSpaceManager.register(NodeManager)` 只登记、不路由读请求**：裸 `NodeManager` 实现完 14 个方法后编译通过、Server 也起来了，但所有读都返回 `Bad_NodeIdUnknown`（真机与测试同时出现，值全是 null 而不是报错）。读请求按 `AddressSpaceFragment` 的 `filterRead` 分发，**不给 filter 就等于这个 fragment 不存在**。测试 Server 的正确写法：`new ManagedAddressSpaceFragment(server, new UaNodeManager()) { getFilter() -> SimpleAddressSpaceFilter.create(nm::containsNode) }` + 四个订阅钩子空实现（`onDataItemsCreated/Modified/Deleted/onMonitoringModeChanged`，`MonitoredItemServices` 的抽象方法）
115. **DDL 带 `DEFAULT 1` 的列，服务层写 NULL 会被「静默补成 1」，且视图看不出来**：M34 的 OPC-UA 通道没有从站号，服务层 `setUnitId(null)`，但 V42 的 `unit_id INT DEFAULT 1` 在 insert 时把 NULL 换成 1——`toView(channel)` 读的是**内存实体**所以显示对了，只有查库才看得见。**MyBatis-Plus 跳过 null（坑 16）+ 列默认值 = 两个"跳过"叠加**，凡「某协议/某类型下这个字段应当没有值」，要么去列默认值（V44），要么让服务层显式写哨兵值；测试必须**直接查库断言**，不能只断言返回的视图
116. **「留空 = 不修改」的配置字段，必须额外给一条「清除」通道**：`config_enc` 凭据留空表示不改，于是配错的凭据永远改不回匿名——真机第五步就卡在这里（错误信息 `no UserTokenPolicy with UserTokenType.UserName found`，是"凭据生效了"的证据，也是"清不掉"的证据）。做法：约定 `"{}"` 表示清除（校验跳过），更新路径用 `lambdaUpdate().set(config_enc, null).set(updated_time, now)` 显式落地（`updateById` 跳 null，坑 16/37），前端在「已配置」时给「清空凭据」按钮。**判据：任何"留空=不改"的输入框，配一个显式清除入口；否则用户配错一次就只能删单据重建**
117. **嵌套三元里混 `int` 与 `null` 会在「没写默认值的那条分支」拆箱 NPE，且只在真跑该分支时炸**：M34 端口默认值写成 `Integer port = request.getPort() == null ? (modbus ? 502 : (opcUa ? 4840 : null)) : request.getPort();`，SIM 协议（既非 modbus 也非 opcUa）内层得 `null`，外层 `int : Integer` 的三元**把 Integer 拆箱**→ `NullPointerException: Cannot invoke "java.lang.Integer.intValue()"`。`OpcUaPollTest` 12 例全绿（OPC-UA 分支非 null）、**全量回归才在 `CollectorPollTest` 的 8 个 SIM 用例上集体报错**。规则：默认值别用嵌套三元，写成两句 `if (x == null && 某协议) x = 默认值;`；同理 `cond ? null : 某int` 也会在另一支拆箱，凡「某协议/某类型下该字段无值」一律显式赋值，不靠三元凑

138. **改了 A 模块、测试在 B 模块里跑，用 `-pl B`（不带 `-am`）测的是 `~/.m2` 里的旧 jar**：M41 第 17 例（已删设备补行）连续三轮报 `rows` 为空，服务里加的兜底代码「明明在文件里」，临时 `System.out` **一行都不打印**——被测的其实是上一次 `install` 时的 `yichen-mes-report` jar。判据：**症状是「代码改了没生效」或「打印不出现」→ 先 `mvn -o install -DskipTests -pl <改动的模块> -am`，再怀疑逻辑**。同源第二条更隐蔽：`mvn package` 的增量模式会跳过「没重新编译」的模块，spring-boot 的 fat jar 里嵌的仍是旧 jar —— 真机接口行为像两版之前的代码，`unzip` 出 `BOOT-INF/lib/yichen-mes-report-*.jar` 看 class 时间戳才认出来。**验收打包一律 `clean package`**；判据：`ls -l` 看 jar 里 class 的时间戳是不是这次改动的时刻。
139. **给「算不出来」的设备补行，不能替它编一个数字**：M41 想让已删设备（`base_equipment` 已被逻辑删除）的历史停机别静默丢掉，用 id 兜底补一行。但班次区间来自主数据，没有主数据就没有日历，OEE 计算器给出的 `runMinutes` 恒为 **0**（真机三台全是 `run=0 / availability=null`），补出来的是一屏空行。正解是**按「有没有能算的列」决定补不补**：只有存在 `DOWN` 区间才补（停机次数/成本/点检都不依赖日历），纯运行区间的已删设备直接不列。**判据：凡「数据缺失时用兜底值凑一行」的地方，先问这个兜底值会不会被当成事实**；补行只补「本来就有意义」的列，别用 0 假装算过。
140. **百分数格式化要写死小数位，否则 0.99% 会显示成 1%，回归就会照着错的期望写**：M41 页面 `pct` 是 `Math.round(v*1000)/10`，`100 ÷ 10080 = 0.992%` 显示 `1%`，回归脚本第一版按直觉写 `0.9%` 假失败。**规则：报表里同一个比率列的小数位必须固定**（`toFixed(1)`），并且回归断言的值从「接口值 × 格式化规则」推，不要凭手感；`0.99% → 1.0%` 这类边界在脚本里写注释说明。

141. **定时任务放不进 `base` 模块，只能放 `admin`**：`base` 不依赖 framework，拿不到 `TenantContext`，而跨租户定时任务必须能切租户。做法与坑 50 的采集任务一致：job 落在 `yichen-mes-admin`，`InterceptorIgnoreHelper` 关租户条件后 `SELECT DISTINCT tenant_id FROM <业务表> WHERE 需要处理的条件`（**不要用 `sys_tenant` 全量循环**，会把没有设备的租户也白跑一遍），逐租户 `TenantContext.setTenantId` → 跑 → `finally TenantContext.clear()`。清上下文这条必须有测试断言（`assertNull(TenantContext.getTenantId())`）：定时任务线程是复用的，漏清就是「下一个租户读到上一个租户的数据」，而且单元测试看不出来。
142. **批量动作必须复用单条服务，并且用返回对象的标记区分「新开」与「复用」**：M42 批量生成若自己写 insert，就会出现「按钮不重复、定时任务重复」；正确形状是调 `generateFromPlan`，它已经带「在途去重 + 唯一索引兜底 + `reused=true`」。结果对象也不能只给「成功 N / 失败 M」——`generated / reused / notDue / disabled / noAuto / failures` 六桶必须各自可数，否则用户问「为什么这台到期没开单」永远答不出来（典型答案是「它没开自动生成」）。收尾加一条恒等式断言把六桶和 `scanned` 钉住。
143. **一个字段承载两个口径，就会在「改一个」时悄悄改掉另一个**：`advance_days` 原是「页面提前几天标橙」，M42 要「提前几天自动开单」时不能复用——合成一个字段就等于「运营把预警从 7 天改成 3 天，开单时间跟着变」。拆成 `advance_days` 与 `generate_ahead_days` 后，页面必须在「关掉自动生成」时把提前生成天数归 0（否则留着一个旧值，下次开开关会意外提前开单），后端 `updatePlan` 显式 set 两列、`null = 不修改`（坑 16/61）。

## 9. M66 自制成品序列号采集（2026-12-24）

完工时按 `md_material.tracking = SERIAL` 要求逐台给号：`wo_order_serial` 只做「哪张工单产了哪些号」的留痕，**ERP 的 `base_serial` 才是号码唯一权威**；号数必须等于 `producedQty`（合格数，不是 `planQty`），项数不符 30044、重号 30045、单号超长 30046、缺号 30043。完工三重重载 `complete(id)` / `complete(id, force)` / `complete(id, force, serialNos)`，控制器 `@RequestBody(required=false)`；`writeOutbox` 的 `WO_COMPLETED` payload 带上本单的号，ERP 侧按号建 N 个 `qty=1` 桶 + `base_serial(PRODUCTION, source_doc_no=工单号)`。前端完工前先弹采号框（`SerialNosInput.vue`，支持粘贴一列、实时计数、重复标红），**强制完工也复用同一批号不重填**。12 例 `MesSerialCompleteTest` + ERP `OpenApiSerialInboundTest` 3 例全绿；真机 `WO202612240001/002` 共 5 个号落 ERP、回写 `MI20261224-005/006`；浏览器回归 `e2e/m66-check.mjs` 18 项全过。设计见 `docs/serial-production-design.md`

**收尾复验（同日晚）**：清空后重跑 `NetConsumptionTest + MesSerialCompleteTest` 18 例 0 失败（此前全量里那 1 例 `completeForceRecordsGap` 红是 15:30 的旧编译产物，代码在 15:35 收敛三重载后已绿）；另造第三张单 `WO202612240003`（plan 2，成本价 100）走完「采号 → 强制完工 → ERP 建 2 桶 → 回写 `MI20261224-007`」，`e2e/m66-check.mjs` 复跑 18 项全过。ERP 侧 `base_serial` 两行 `PRODUCTION / WO202612240003`，`inv_stock` 两桶各 1 件、`cost_price=100`（前两张单成本价是 0，这张才有非零成本，能看出发票口径的成本结转）

144. **序列号采集的「应填个数」必须是合格数，不是计划数，也不能用 `intValue()` 取整**：`producedQty` 是 `DECIMAL(18,4)`，`intValue()` 会把 3.5 静默截成 3，于是 3.5 台只要 3 个号还能通过；一律 `stripTrailingZeros().intValueExact()` 并捕获 `ArithmeticException` 转 30044（「按序列号管理的物料报工数量必须是整数」）。同理「报废数不占号」——报废件不进库存也就不进序列号档案，用 `producedQty` 而不是 `planQty` 是这条的落地方式
145. **MES 的报工接口是 `POST /execution/tasks/{id}/reports`（复数），不是 `/report`**：真机造数脚本照直觉写单数会 404/405，而前端页面点得动，很容易误判成「后端没生效」。写验收脚本前 `grep RequestMapping` 对一遍路径（与坑 68「MES 路由是 `execution/wo`」同类）
146. **倒冲的真实可用量来自 `tr_batch` 本地批次余额，不是 ERP 的 `inv_stock`**：真机造「序列号整机」工单时只同步了物料、没造本地批次，报工写下 `倒冲缺料：MAT-001 需 2 实扣 0（差 2）` 的 FAILED 缺口，之后每次完工都被 30039 挡住（补料也不会自动清缺口，缺口是报工时定格的）。要正路完工就先 `INSERT` 一条 `tr_batch`；要验「强制完工带号」则直接走逃生口——两条路径都该在验收里覆盖
147. **造数直接改任务表、绕过报工，必须顺手同步工单汇总列，否则「应填几个号」会是 0**：`wo_order.produced_qty` 只由 `OperationTaskServiceImpl.report()` 在**末工序合格数**上累加（`OperationTaskServiceImpl:161`），完工守卫与 `WorkOrderSerialService.wholeQty` 都读它。手工 `INSERT` 一张「任务已 COMPLETED、合格 2」的工单但 `produced_qty` 留 0，页面会弹「本次完工 0 台，需要 0 个号」，采号框永远凑不齐——看起来像前端算错，实际是造数漏了一列。同类：`scrap_qty` 也要一起补，否则「合格+报废 ≥ 计划数」那条守卫会拒绝完工
148. **MES 手工 `java -jar` 起后端会丢 `YICHEN_MES_ERP_*`，症状是完工后 ERP 一无所有、`sys_outbox` 停在 `NEW`**：`yichen.mes.erp.enabled` 默认 `false`（`application.yml` 刻意不写死凭据），`OutboxDispatcher.scheduledDispatch` 第一行就 `if (!properties.isEnabled()) return`——于是工单顺利完工、`wo_order_serial` 有号、谱系也建了，但 ERP 侧 `inv_stock`/`base_serial` 全空、`finished_inbound_no` 为空。真机验收一律用启动脚本带 env（本轮 `/tmp/start-mes-m66.sh`）；投递失败的补救是带 env 重启后等一轮 5 秒轮询，`NEW` 会被 `loadPending` 自己捞起来重投——**不需要手工改库**（实测重启后 `SENT`、ERP 建桶、回写 `MI20261224-007`）。顺带记住「已完工但没入库」的页面信号只有一个：工单详情抽屉顶部那条 `inboundPending` 黄色提示，判据是 `COMPLETED && producedQty > 0 && !finishedInboundNo`
149. **浏览器回归脚本在本仓 `e2e/` 里，别再往 `yichen-drama/e2e` 里加**：2026-12-24 之前 54 个 `mXX/mesXX-check.mjs` 全堆在 `yichen-drama/e2e`，借那个短剧 Playwright 工程的 `node_modules/playwright-core` 才能跑（ERP/MES 两个仓都没装），两个项目的测试资产混在一个目录、drama 的 git 历史被 ERP/MES 的业务回归提交占满。现在按「谁的脚本回谁的仓」拆分：MES 的 `mesXX-*.mjs` 在 `yichen-mes/e2e/`，ERP 的 `mXX-check.mjs` 在 `yichen-erp/e2e/`，各自 `cd e2e && npm install`（`playwright-core 1.66.0`）。跑法是**回到仓库根** `node e2e/mes42-maint-autogen.mjs`（别 `cd e2e`，部分脚本截图路径是相对的 `e2e/xxx.png`，会落到 `e2e/e2e/`）。9 个只读报表脚本还要 `/tmp/mes_token_m34.txt`（可用 `MES_TOKEN_FILE` 指别处），其余脚本走页面登录、密码从 `MES_PASS` 取（默认 `MesAndon@2026` 只对旧真机有效）。新增脚本落本仓 `e2e/` 并在 `e2e/README.md` 登记一行
150. **MES 工单的状态机是 `CREATED → SCHEDULED → RELEASED`，直接调 `release` 会被 30003 挡下**：真机造「按号领料」的工单后想下达，`POST /execution/orders/{id}/release` 报「工单 不允许从 CREATED 迁移到 RELEASED」，中间必须先 `POST /{id}/schedule`。**没有 operation task 时不是「任务表坏了」，是还没下达**——`OperationTask` 由 `release()` 按工艺路线的工序逐条生成，报工/派工全部依赖它。造数顺序：`schedule → release → tasks/{id}/dispatch → tasks/{id}/start → tasks/{id}/reports → tasks/{id}/complete → orders/{id}/complete`。
151. **成品序列号在「完工」接口录入，不在报工接口**：`ReportRequest` 只有 `qualifiedQty / scrapQty / workMinutes / clientRef`，**没有号字段**；带号的是 `WorkOrderCompleteRequest.serialNos`（`POST /execution/orders/{id}/complete?force=`）。所以追溯页那栏叫「报工成品号」只是业务说法，数据来源是完工。照着「报工带号」去写验收脚本会得到「报工成功、`serialCount=0`」，看起来像写号失败。
152. **`sys_outbox` 有两列状态，别把 `status` 当成投递态**：`status` 是业务态（一直是 `NEW`，表示事件本身的处理阶段），投递态是 **`send_status`**（`NEW / FAILED / SENT / DEAD`）。而且**成功投递时 `last_error` 存的是 handler 返回的说明文本**（本轮是 `bizNos=[MO20261224-001]`），不是错误——`markSent` 故意复用这一列做投递归因。判据：看 `send_status` + `sent_at`，别看到 `status=NEW` 或 `last_error` 非空就以为没投出去。
153. **「一个序列号既是产出成品、又是被领用的组件」是正确数据，追溯页必须两个身份同时显示**：真机 `SN2026-M66-F` 先是 M66 工单 `WO202612240003` 的报工成品，随后又被 M67 工单 `WO202612240004` 当原料领走——`WorkOrderSerial`（产出）与 `MaterialIssueLine.serial_nos`（领用）是两条独立事实，谁都不该覆盖谁。回归脚本第一版断言「投料号不是产出的成品」直接假失败；正确断言是「产出工单与领用工单同时出现」。**凡「同一个号可能身兼两职」的模型（序列号、批次、容器号、托盘号），读侧要的是并集不是择一。**
154. **倒冲的守卫必须排在行校验之前**：`create()` 里 `assertNoSerialOnBackflush` 原本在 `validateLines` 之后，SERIAL 物料倒冲先被行校验判成 `30043「必须逐件指定序列号」`——可倒冲根本没有填号入口，用户照提示改只会撞第二条 `30047`。**无入口的校验必须早于「引导用户去填」的校验**，否则提示文案把用户带进死胡同。同类：盘点的「已冻结物料」、报废的「已处置资产」这类不可操作守卫，都要前移到字段级校验之前。

## 10. M67 领料按序列号指定（2026-12-24）

原料也要按号管：`md_material.tracking = SERIAL` 的物料发料必须逐件给号（`material_issue_line.serial_nos` 逗号串），退料/报废同样按号，倒冲遇这类物料直接拒（30047，提示手工发料并选号），缺料检查改成「不判本地缺料、文案指到 ERP」。号校验统一走 `SerialIssueSupport`（复用 M66 的 `SerialNos.parse`，不静默去重）：缺号 30043、个数不符 30044、重号 30045、非法或没领过/已退过 30046。推送载荷 `MATERIAL_ISSUED`/`MATERIAL_RETURNED` 带 `serialNos` 与 `batchNo`，ERP 按号写 `inv_transaction.batch_no`（不再是 ERP 自挑批次）。ERP 侧新增 `GET /api/v1/open/v1/inventory/serials`（scope `inventory:read`，只出「非限制量>0 且档案 ACTIVE 未删档」的号，上限 500）供 MES 选号。MES 新增追溯接口 `/trace/serials/{no}` 与 `/trace/work-orders/{docNo}/serials`，前端新增「序列号追溯」页（按号 / 按工单两模式）。17 例 `SerialIssueTest` + ERP 4 例 `OpenApiSerialQueryTest` 全绿；真机走通 `WO202612240004` → `MR202612240001`（F/G 两号）→ ERP 两条 `MES_OUT`（库存归零、幂等键只出一条）→ 完工录 `SN-M67-P001/P002` → 按号/按单双向追溯；浏览器回归 `e2e/mes43-serial-issue.mjs` 22 项全过。设计见 `docs/serial-issue-design.md`

## 11. M68 雪花 id 精度治理（2026-12-26）

后端把 Long 改成**一律字符串**（`SafeLongSerializer` → `ToStringSerializer.instance`，与 ERP 同源），消灭「雪花 id 是 string、种子 id 是 number」的双形态；前端 `src/api` 9 个文件 126 处 id 声明统一为 `string`，`vue-tsc` 连带修出 19 处视图层（`WorkOrder` 的 `Row.id`/`reportTaskId`/`currentExceptionId`、`Inspection` 的 `Order`/`Ncr`、`BatchTrace` 的 `Batch`、`CalendarDetail` 三个 `load*(id)`、`Equipment`/`Station` 的 `calendarLabel(id?)`、`SpareIssue.onEquipmentChange`、`Andon.stationId`、`pda.callForm.stationId/workOrderId`、三张报表的 `equipmentId`）。新增门禁 `yichen-mes-ui/scripts/check-id-precision.mjs`（R1 `Number(x.id)` / R2 `parseInt` / R3 `id === 数字` / R4 `+x.id` / R5 退化联合 `string | string` / R6 `src/api` 里 id 声明成 number），挂 `prebuild`（`npm run build` 先跑门禁）。修前基线 120 处、修后 0 处（扫描 61 个文件）。反向验证两条：把 `RoleList` 判断还原成 `row.id === 1` → e2e 的「内置超管删除按钮禁用」变红；把 `JacksonConfig` 还原成 `SafeLongSerializer` 重打包重启 → 角色列表 `id` 回到 number `1`、`total` 回到 number `1`。浏览器回归 `e2e/mes68-id-precision.mjs` 19 项全绿（角色/工单工序/日历班次/检验/批次追溯/三张设备报表/安灯/PDA），旁证 `mes41-reliability` 23 项、`mes37-oee-trend` 17 项仍全绿。设计见 `docs/id-precision-design.md`

## 12. M106 MES ↔ ERP 出入库对账（2026-12-26）

看板回答一个问题：**MES 单据说发了多少、ERP 库存流水记了多少，两者对不对得上**。关联键是单号链 `wo_*.doc_no = sys_outbox.doc_no = inv_transaction.biz_no`，凭证靠 `biz_id`（= MES 幂等记录 id）关联 ERP 的 `fin_voucher.biz_id`。先补齐链路源头：三处 outbox 写入点（`WorkOrderServiceImpl` / `MaterialIssueServiceImpl` / `MaterialReturnServiceImpl`）原本只有 `InspectionServiceImpl` 设 `doc_no`，其余全是 NULL，对账必然把已成功推送的单报成「缺事件」。

差异码优先级（一单只报一个）：`EVENT_MISSING > EVENT_PENDING > ERP_TX_MISSING > QTY_MISMATCH > AMOUNT_MISSING > VOUCHER_MISSING > OK`；事件全部 SENT 才去问 ERP，ERP 不可达 → `ERP_UNREACHABLE` 且 `erpReachable=false`（事件层结论仍有效）。数量容差 0.0001，金额只判「是否为 0」（成本价缺失与金额算错是两件事）。单次扫描上限 2000 单；`diffOnly` 只过滤展示、汇总按全量（与 ERP 坑 41 同一条规矩）。ERP 侧新增 `GET /api/v1/open/v1/inventory/transactions?bizNos=a,b,c`（scope `inventory:read`，单批上限 100）+ `VoucherLookupPort` SPI + `V93` 的 `(tenant_id, biz_no)` 索引。

测试 20 例 `ErpReconcileTest`（含 ERP 侧 8 例 `OpenApiTransactionTest`）、三个既有测试补 `doc_no` 断言后 39 例全绿；真机造 `MR202612260001` 领料单，对账返回 `docs=1 / events=1 / okCount=1 / diffCount=0`，凭证 `PZ20261226-274 / -275`；浏览器回归 `e2e/m106-erp-reconcile.mjs` 13 项全绿。设计见 `docs/erp-stock-reconcile-design.md`

155. **`@MapperScan("com.yichen.mes.**.mapper")` 只扫 `mapper` 包，新 Mapper 放业务包里上下文直接起不来**：M106 的 `ErpReconcileQueryMapper` 第一版放在 `openapi/reconcile/`，20 个用例集体 error，根因只有一句 `NoSuchBeanDefinitionException`（找不到 mapper Bean），看不出跟包路径有关。**新增 Mapper 一律放 `com.yichen.mes.<模块>.mapper`**；报「注入 Mapper 失败」时先看包名，别去查 SQL 或数据源。
156. **MES 推给 ERP 的生产流水 `biz_type` 是「入库一种、出库一种」，按单查流水只认一个会漏一半**：设计文档假设恒为 `MES_WORK_ORDER`，真机实证 `OpenApiWriteService` 出库领料写的是 **`MES_ISSUE`**、入库/退料才是 `MES_WORK_ORDER`。第一版对账把已成功推送的领料单全报成 `ERP_TX_MISSING`。凡「按 `biz_type` 反查对方系统单据」的地方，白名单要按**业务方向**分别列全（`List.of("MES_WORK_ORDER","MES_ISSUE")`），并写一条「出库方向也能查到」的用例锁住。

## 13. M107 领料成本缺口台账与一键补齐（2026-12-27）

「缺成本」不再靠猜单号：`/execution/issues/cost-gaps` 把「已发料、`issued_cost_amount` 仍为 0」的领料行连单据/工单/物料/事件状态一起列出来，`/cost-gaps/backfill` 不给单号也能按台账批量问 ERP 补。核心取舍是**不建表**——缺口是「金额=0 且有实发量」的派生事实，落表就会与源数据不一致；事件状态（`SENT/PENDING/DEAD/NONE`）只在读取时批量补一次，用来分辨「没推成功」和「推成功但成本没回写」。

配套把 M106 的历史遗留一并修了：`V56` 用 `DO` 块逐行把 `sys_outbox.payload` 里的 `issueDocNo/docNo/workOrderDocNo` 回填到 `doc_no`（`payload` 是 `TEXT`，`::jsonb` 遇到非法 JSON 会炸整个迁移，必须逐行 `EXCEPTION`；`doc_no` 是 `VARCHAR(32)`，超长要跳过）。真机 74 条事件全部补上，空 `doc_no` 从 72 条降到 0。

真机验收又逼出一次实质修复（详见 `docs/material-cost-gap-design.md` §11）：**批次对不上时回填静默无操作**，加了「物料级加权单价 × 本行数量」兜底与 `fallbackLines` 计数（坑 160）。真机实测 23 行缺口 → 一键补齐后 7 行，剩下的 7 行 `eventState` 全是 `DEAD`（事件根本没推到 ERP），这正是台账并排列出事件状态的价值。

157. **「派生事实」不要新建表去留痕，否则必然与源数据不同步**：M21-B 的成本回写失败只 `log.warn`，很容易想「加一张 `cost_write_failure` 表记下来」。但「金额为 0 且有实发量」本身就是失败留痕，加了表就有两份口径（表里有、后来补齐了表没删；或表里没有、金额却是 0）。**判据：这个新表能不能由既有列的条件查询完全推导出来？能推导就别建**（同 AGENTS 坑 62：口径错的两套报表不要并存）。同一批的另一个取舍：`recordCost` 的 `try/catch` 降级不要改——库存已经出库，金额失败不能把事件重试到 DEAD。
158. **「补齐/重算」类接口的幂等是「结果幂等」，不是「计数幂等」**：`MaterialCostBackfillService.backfillIssue` 对「已有金额且等于目标值」的行记 `skipped` 而不是跳过整单，所以第二次补齐 `priced=0 / skipped>0`、行金额不变。写设计或测试时别把话说成「第二次什么都不做」——正确的是「第二次不写数据，但会报 skipped」。**判据：凡是「拿外部系统的值覆盖写自己」的补数（成本、汇率、价格、余额），幂等要靠「值相等就跳过」，并在返回里把 skipped 与 priced 分开报**，否则运维看不出「跑了但没变」和「跑了并且变了」。
159. **列表 SQL 与汇总 SQL 必须共用同一段 WHERE，用常量拼而不是各写一遍**：`MaterialCostGapQueryMapper` 把口径写成 `String GAP_WHERE`，`selectGapRows` / `selectGapSummary` / `selectGapDocNos` 三条 SQL 都拼它。否则「加了个筛选条件只改列表」会让卡片数字与表格行数对不上（用户第一反应是系统算错了）。**判据：只要页面同时显示「列表 + 由同一筛选决定的合计」，这两条 SQL 的 WHERE 就必须是同一份文本**；PR 里看到两份几乎相同的 WHERE，直接要求合并。配套一条：注解 SQL 用 `"""...""" + 常量 + """..."""` 拼接需要该常量是编译期常量（接口里的 `static final String` 正好满足）。
160. **「按 (物料, 批次) 匹配对面系统」在真机上基本匹配不上——必须做物料级兜底，并把兜底单独计数**：M21-B 的成本回填按 `(materialId, batchNo)` 建键，M107 真机验收时一键补齐返回 `pricedLines=0 / skippedLines=0 / missingDocs=[]`——**什么都没干也不报缺**。真因是 ERP `inv_transaction` 的 `MES_OUT` 流水 **37/45 条 `batch_no = 'DEFAULT'`**（MES 推送时批次没落库），而 MES 行带着 `MAT-001-20261216-0002` 这种真实批次：精确键永远取不到金额，而单号确实查到了流水所以也进不了 `missing`。修法是「精确优先 → 退化为物料级加权单价 × 本行数量」，并且 `Result.fallback` 要单独计数一路透到前端（「其中 N 行按估算补的，请到 ERP 核对」）。**判据：凡跨系统按「维度键」对数的（批次、库位、序列号、供应商批次），先查对面系统这一列的实际取值分布**（`GROUP BY batch_no` 一行 SQL 就能看出来）；只要对面大面积是默认值，就必须准备兜底路径，否则功能「跑通但不生效」，比报错更难查。同批的次生坑：兜底算出的金额 `signum()==0` 要跳过不写（坑 45），且「同键多行只给第一行」的原逻辑**不能**套到兜底路径上（兜底按数量分摊，每行都该有值）。

## 14. M108 成本缺口一键重推 DEAD 事件（2026-12-27）

承接 M107 的「剩下 7 行全是 DEAD、补也补不了」：`POST /execution/issues/cost-gaps/repush` 把台账里 `MATERIAL_ISSUED` 的 `FAILED/DEAD` 事件重置为 `NEW` 并同步触发一轮投递，返回 `eventsReset / dispatched / docsWithoutEvent / gapLinesAfter`。

**不新造重投机制**：复用 `OutboxOpsService.retryBatch`（清 `retry_count`/`next_retry_at`、保留 `last_error`）与 `OutboxDispatcher.dispatchOnce()`。重推安全的依据是 ERP 写接口按「单号 + 行号」幂等（`MR:{issueDocNo}:{lineNo}`），重投用落库的 `payload`、请求指纹不变 → ERP 幂等回放，不重复扣库存。

真机验收的价值在于**把失败原因的性质分开了**：重推前 6 条里 2 条是「连不上 ERP」、2 条是「未配置仓库」、2 条是「跨批可用 4」，重推后全部变成「指定批次可用 0，其它批次尚有可用量」——前者是环境性失败（修好环境一推就过），后者是数据性问题（该去补库存/改批次）。因此台账新增 `eventError`（悬停死信标签可看原因），结果条在 `dispatched=0` 时明示「本轮投递全部失败」。详见 `docs/cost-gap-repush-design.md`。

161. **`OutboxDispatcher.dispatch` 的 `finally` 不能无条件 `TenantContext.clear()`——同步调用会把调用方的租户一起清掉**：M108 让 `dispatchOnce()` 在 HTTP 请求线程里同步执行，`finally` 清空租户后，紧接着的「回查缺口行数」落到 tenant 0 上，接口返回 `gapLinesAfter=0`，而库里明明还有 7 行缺口（`issued_cost_amount` 全是 0）。表现是「接口说清零了、页面刷新还是 7 行」。修法是进来保存 `previousTenant`、`finally` 恢复原值。**判据：任何 `ThreadLocal` 上下文（租户、数据权限、traceId、Locale）在「会被同步复用的组件」里都必须 save/restore 而不是无条件 clear**；`clear()` 只适用于「这个线程从头到尾归我」的独占线程（如定时任务线程）。**次生教训：这类缺陷单测抓不到，因为 MES 集成测试的数据默认 `tenant_id = 0`，清空后仍是 0、查询照旧命中——凡是租户/权限相关的逻辑，至少要有一条用例把数据造在非 0 租户上**。
162. **「重推/重试」类按钮必须能显示对面系统的拒绝原因，否则用户只能反复点**：M108 第一版只返回 `eventsReset/dispatched/gapLinesAfter`，真机上投递全部被 ERP 拒（批次库存不足），但页面只显示「剩余缺口 7 行」，用户不知道是没重推、还是重推被拒、还是拒在哪里——与 M107 第一次验收「点了没反应也不报缺」是同一种坑。修法是台账行带 `eventError`（取「最差那条事件」的 `last_error`，与 `eventState` 同源同口径）并在标签上做悬停提示，结果条在 `dispatched=0` 时写明「本轮投递全部失败，悬停死信标签看原因」。**判据：凡「动作会调用外部系统」的能力，返回体里必须能区分三种结局——可重试失败 / 不可恢复失败 / 对方明确拒绝，并把对方的原文带出来**（截断到 500 字符即可，坑 152 的 `last_error` 已经在存）。

## 15. M109 退料成本缺口与偏差纠正（2026-12-27）

M107 §12 把退料侧留成单独一期，理由是 `returned_cost_amount` 是累加语义、回填「已有金额就跳过」，判断不了分次退。真机核实后是三个缺陷：

| | 现象 | 真因 |
|---|---|---|
| A | 有退量的 7 行里 6 行 `returned_cost_amount` 全 0 | 退料回填那条路径**从来没被触发过**（只管 `issued_cost_amount`） |
| B | 同领料行两次退料各 1 件（原 2 件 6.4）只写 3.2 | 累加 + 「已有值就跳过」→ 第一次退写一半、第二次被跳过 |
| C | `RT202612160001` 退 3 件算出 81.282（正确 30） | ERP 侧该单有 5 条 `COST_ADJ`（`quantity=0`），`transactionCosts` 用 `qty.signum() < 0` 判方向，`qty=0` 被判成入库 → 3×10=30 被聚成 81.282 |

本期把它并进既有台账（不新开页面、不建表）：

- **判据扩成双口径**：`ISSUE`（`issued_cost_amount=0`）**或** `RETURN`（`returned_qty>0 AND issued_cost_amount>0 AND returned_cost_amount != ROUND(issued_cost_amount/issue_qty*returned_qty,4)`）。两型靠 `issued_cost_amount` 是否 >0 天然互斥，不用去重。
- **判据与重算同源**：应回写值抽成 SQL 常量 `EXPECTED_RETURN_COST`，列表/汇总/重算三条 SQL 拼同一份文本（坑 159 的延伸）。Java 侧不重算——除法精度差一位就会「写完还判缺」。
- **覆盖写替代累加**：新增 `MaterialIssueLineMapper.setReturnedCost`，`addReturnedCost` 保留但业务侧不再调用。配上「只挑不一致的行」，幂等由「值相等即不入选」天然成立，**不需要 `cost_synced` 标记列**（坑 158 的反面用法：结果幂等就够，别加状态列）。
- **C 类污染两层处置**：主——退料成本不走 ERP 金额（只认原领料单价）；加固——聚合前 `quantity > 0` 才算行（`isAdjustmentRow`）。

真机：13 行台账（7 ISSUE + 6 RETURN，退料应回写合计 136.4、实际 3.2）→ 一键补齐 `returnCorrectedLines=6 / gapLinesAfter=7`，psql 核对 `SUM(returned_cost_amount)=136.4`、偏差归零；再点一次 `returnCorrectedLines=0`（幂等）。剩 7 行全是 `ISSUE + DEAD`（ERP 指定批次可用 0，M108 已记录）。测试 9 例 + 两条反向验证 + 与 M107/M108 合计 32 例全绿；e2e `m109-return-cost-gap.mjs` 10 项全绿（反向：`gapTypeOf` 恒 `ISSUE` → 2 项红）。详见 `docs/return-cost-gap-design.md`。

## 16. M110 Outbox 死信台账与一键收敛（2026-12-27）

把「事件投递」页从「只能勾选重投、不知道推没推成」升级成死信运维台，并把 M108 的 `MATERIAL_ISSUED` 专用重推收敛成通用能力。

- **改既有页面，不开新页**（沿用 `sys:outbox` 权限与侧栏项，见坑 62）：四卡（死信/失败/待投/已投）+ 按主题汇总表（点行即筛选，死信多的排前面）+「一键重推死信（N）」+ 结果条 + 明细表加「单号」列 + 详情抽屉加单号 + 主题下拉改为「已知四个 ∪ summary 动态带出」。
- **模块边界靠 common 的 SPI**：`execution` 看不到 `openapi` 的 `OutboxDispatcher`（依赖方向 `openapi → execution`），所以新建 `common.spi.OutboxDispatchTrigger`（`triggerOnce()` + `supports(topic)`），`OutboxDispatcher implements` 它，`execution` 用 `ObjectProvider` 取（见坑 167）。
- **`repush` 五步**：取候选（多取 1 条探测 `truncated`）→ 过滤无消费者主题计 `skipped`（重置了也永远推不走）→ 逐条私有 `reset`（不调自身 `retryBatch`，同类内部调用绕过代理）→ 同步投递一轮（**不在事务里**，否则投递失败会把「已重置」一起回滚）→ `listByIds` 回查填 `stillDead/stillFailed/samples`（不信任投递器返回值）。
- **配置可发现性**：`application.yml` 补齐 4 个仓库/价格占位符（`default-warehouse-id` 用嵌套默认值兼容旧名 `YICHEN_MES_ERP_DEFAULT_WAREHOUSE_ID`），`docs/DEPLOYMENT.md` 新增 §0.2 配置清单（含「缺省时什么表现」），`.env.example` 补三项。
- 真机（tenant 1）：补上 `YICHEN_MES_ERP_IN_WAREHOUSE_ID` 后一次重推 `matched/reset 8/8`、`dispatched 2`（`WO_COMPLETED` 两条真的入库成功，此前永远是死信）、`stillFailed 6`（领料批次可用 0）+ 样本带 ERP 原文；e2e 13 项全绿，反向（死信卡写死 0）红 2 项。测试 `OutboxDeadLetterTest` 9 例 + `CostGapRepushTest`(10) / `OutboxOpsTest`(5) / `OutboxDispatchTest`(9) 合计 33 例全绿。详见 `docs/outbox-deadletter-ops-design.md`（§11 实测）。


163. **注解 SQL 里的 `<>` 会让 MyBatis 按 XML 解析失败，整个 Spring 上下文起不来**：`@Select` 的 `<script>...</script>` 是 XML，`<>`（不等于）里的 `<` 非法 → `SAXParseException: 元素内容必须由格式正确的字符数据或标记组成`。表现极难定位：9 个用例全 ERROR，外层只有 `Failed to load ApplicationContext` / `ApplicationContext failure threshold (1) exceeded`，根因在第 2 层 `Caused by`（`Error creating bean with name 'xxxMapper'`）。**PostgreSQL 支持 `!=`，SQL 片段里判不等一律写 `!=`**；`<`、`<=` 只能靠 `<![CDATA[ ]]>`。凡「Mapper SQL 写对了、编译通过、上下文就是起不来」，先 grep 该 Mapper 里的 `<` 与 `<>`。
164. **text block 拼接 SQL 片段，接缝两侧必须各留一个换行，否则粘成一个 token**：`ELSE """ + EXPECTED_RETURN_COST + """` 拼出来是 `ELSEROUND(...)`，`END AS xxx` 往前同理。javac 完全不管（它只是字符串拼接），运行时 MyBatis 报 SAX 错、JSqlParser 报 `Encountered unexpected token: "ELSEROUND"` —— **看到这种「两个关键词粘在一起」的 token 名，就是接缝换行丢了**，别去查 SQL 语法。写法约定：片段常量自身以换行收尾、拼接处单独占一行（`"""` 后立刻换行）；实在挤不开就把整条 SQL 改成普通字符串 `+` 拼接（坑 163 修过一次同款）。

165. **项目全局把 `Long` / `long` 序列化成字符串，所以「计数」字段一律用 `int`**：M68 的 id 精度治理给 Jackson 配了 Long → String，`OutboxSummaryView` 顺手用了 `long dead`，接口就返回 `"dead": "8"`。前端三种崩法：① `if (!dead)` 判「有没有死信」永远为真（`"0"` 是 truthy）；② `stillDead + stillFailed` 变成字符串拼接 `"00"`；③ `dead > 0` 靠隐式转换勉强对，但 `=== 0` 永远 false。修法是**计数字段用 `int`**（条数、行数、分页数本来就够），只有 id/金额/时间戳才需要 Long→String。前端仍补一层 `Number(v ?? 0)` 归一化，防止将来有人改回 `long`。**判据：凡是「页面要拿它做真假判断或加减」的数字，都不能是 `long`**；只有「要原样显示、绝不参与计算」的标识才配 Long→String。

166. **`jdbc` 直插造数 + Mapper/Service 断言，必须先把 `TenantContext` 设好，否则「造数成功、查询 0 条」**：MP 的租户拦截器会给 `list()` / `updateById()` / `getById()` 自动拼 `tenant_id = ?`，而 `jdbc.update("INSERT ... tenant_id=1 ...")` 完全绕过拦截器。M110 的 `OutboxDeadLetterTest` 第一版没设租户，9 个用例全挂在「expected: <2> but was: <0>」——看着像造数失败，其实数据好端端在库里（`tenant_id=1`），只是查询拼了另一个租户。修法：`@BeforeEach` 里 `TenantContext.setTenantId(1L)` + `@AfterEach` `clear()`（`CostGapRepushTest` 早有先例，只是没写成通则）。**判据：只要一个测试类同时用了 `jdbc`（造数）和 `Mapper`/`Service`（断言），就必须显式设租户**；纯 jdbc 断言的用例不需要。

167. **多个 SPI 实现时 `ObjectProvider.getIfAvailable()` 会按 `@Primary` 选，这是「测试里替换真实实现」的正规做法；但「一个实现都没有」这个分支在整套 Spring 上下文里测不出来**：M110 的 `OutboxDispatchTrigger` 有真实实现（openapi 的 `OutboxDispatcher`），测试用 `@Bean @Primary` 的记录型替身即可让 `getIfAvailable()` 选中它（注意不是 `getIfUnique()` 的多候选异常，`primary` 会被优先返回）。代价是 `dispatched = -1`（没装配投递器）这条分支永远走不到——它只在切片上下文里出现，为了它单开一个 Spring 上下文不值得。**结论：`-1` 这种「缺少可选依赖」的兜底语义写进注释即可，别为它造专用上下文；反面是坑 53 的教训——`getIfAvailable()` 只在「至多一个实现」时安全，多实现必须自己遍历或用 `@Primary` 收口。**

## 17. M111 领料出库批次降级与回写（2026-12-27）

修的是「MES 自造批次把 ERP 的跨批兜底路径堵死」：M67 起领料出库强行带上 MES 自己生成的批次号（`MAT-001-20261216-9001`），ERP 的 `inv_stock` 里根本没这个批次桶，出库恒报「该批可用 0」→ 事件重试到 DEAD → 成本永远回不来（M107 台账 7 行缺口）。而 ERP `OpenApiWriteService` 出库分支的注释本来就写着「未传批次时跨批 FIFO 分配（MES 领料单没有批次概念，靠这里兜底）」——MES 把批次塞过去反而关了这扇门。

- **降级判据五条**：开关 `yichen.mes.erp.issue-batch-fallback`（默认 true）+ 本次确实带了批次 + 没有 `serialNos`（序列号物料必须整件指定，跨批会破坏「哪几件出库」的事实）+ 错误码是 `30001`（见坑 168）+ 本行只降一次（降级请求自己失败不再降级）。
- **降级请求**：`batchNo = null` + `strategy = FIFO` + **幂等键不变**（`MR:单号:行号`）。首次已被 30001 拒、库存未动；若上一轮其实是「超时但成功」，同键会被 ERP 幂等拦下并回放缓存响应，不会重复扣减。
- **回写**：`batch_no` 换成 ERP 返回的批次串（跨批逗号串，按 varchar(64) 截断）、`batch_id` **显式 set NULL**（旧 id 指向一个根本没出库的本地批次，坑 16 的 updateById 跳 null 在这里同样致命）、`remark` 追加 `[M111] 批次按 ERP 校准：原 → ERP`。备注追加在 SQL 里判 `LIKE '%[M111]%'` 做幂等（事件重试会重复走降级，否则 5 次攒 5 段把 varchar(500) 撑满）。
- **失败语义**：降级后再失败抛「`[M111]` 批次降级后仍失败（原批次 …）+ 新错误 + 降级前错误」——把「跨 N 个批次可用 X」和「原批次可用 0」同时给出，运维才分得清「真没货」还是「批次不对」。
- 真机（tenant 1）：重推 `matched/reset 6/6`、`dispatched 5`、`stillFailed 1`；5 行的批次变 `DEFAULT` / `DEFAULT,C-…`、`batch_id` 全 NULL、成本 1175.7120 / 56.0810 / 28.0405 / 112.1620 / 56.0810；ERP 侧 `DEFAULT` 16 + `C-…` 4 = 20 件、金额合计 1175.7120，**与 MES 行成本一分不差**。剩下那条 `MB202612170002` 是真的只有 14 件、要 80 件。测试 `IssueBatchFallbackTest` 11 例 + 回归 5 类 46 例全绿，三条反向验证各自只红目标用例，e2e 7 项全绿。详见 `docs/issue-batch-fallback-design.md`（§10 实测）。

168. **`30001` 在客户端被判为「可重试」，但「可重试」不等于「换个方式能成功」——判定要用错误码，不能用 `retryable`**：`ErpOpenApiClient.retryableCode` 把 `30001` 列进可重试（质量放行场景是两张判定抢同一批库存），于是出库撞到 30001 时事件会一路重试到 DEAD（真机 6 条死信 retry 全 5 就是这么来的）。M111 的批次降级要判的恰恰是它，但判据必须是 `e.getCode() == ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH`，写 `e.isRetryable()` 会把 40002（幂等处理中）、10005（ERP 内部错误）一起卷进降级——这两类换方式重试毫无意义，只是把一个 `ErpCallException` 变成两次。**判据：`retryable` 回答「要不要再试一次同样的请求」，「降级/换策略」必须自己认业务码。**

169. **`el-drawer` / `el-dialog` 关闭后仍留在 DOM 里，按 `.el-drawer` 取第一个会抓到不可见的那个（`innerText` 为空），断言变成「假通过」**：M111 的 e2e 第一版用 `page.locator('.el-drawer').first().innerText()` 验「批次列显示 ERP 批次」，拿到的是一段无关文本、日志里还有「新建领料单取消保存草稿」——功能其实是对的（截图里批次明明写着 `DEFAULT`），红的是脚本。更危险的是反向断言（`!text.includes(旧批次)`）会**默默为真**。修法：`page.locator('.el-drawer:visible')` / `.el-dialog:visible`（与坑 33 同款：Element Plus 的浮层有多个实例，一律先筛可见）。**判据：凡「取浮层文本做断言」，选择器必须带 `:visible`；反向断言跑绿时反而要先怀疑它拿到的是空字符串。**

170. **「已修好的数据」会让 e2e 的正向断言失去区分度：一次性事实（批次回写、成本回填）不能靠回滚重造来验证断言能红**：M111 的批次是重推那一次写进去的，重跑 e2e 时数据已经是对的，想证明「断言不是恒真」就得把整条链路（重置事件 → 重推 → 再断言）重放一遍，代价大且污染真机。改用**参数化断言对象**：脚本里「不该出现的批次」走 `M111_MES_BATCH` 环境变量，反向验证时把它设成实际存在的 `DEFAULT` → 断言立刻红。**判据：断言里有「不应出现 X」这类反向条件时，把 X 做成可注入参数，验证阶段注入真值即可证明它有效；别为了造红去改代码再回滚数据。**




## 18. M112 ERP 批次按需镜像（2026-12-27）

M111 只兜住了症状（出库报 30001 就降级），本期从源头让 MES 选得到 ERP 的真实批次桶：ERP 加一个只读开放端点 `GET /api/v1/open/v1/inventory/batches`（复用 `SCOPE_inventory:read`，零迁移零授权改动），MES 侧 `ErpBatchMirrorService.listForIssue` 按需拉取、把结果 upsert 成 `tr_batch` 的 `source=ERP` 行，再与本地手工批次合并成选批候选。

- **不变量（最重要一条）**：ERP 镜像批次的 `remaining_qty` 是**快照**，不参与充足性拦截（真实量在 ERP，拦截交给 ERP 的 30001 → M111 兜底）；手工批次照旧拦。`BatchServiceImpl.consume` 里只对 `Batch.SOURCE_ERP` 跳过 `BATCH_QTY_ERROR`。
- **镜像只覆写快照值**：`remaining_qty` / `status` / `expire_date` / `warehouse_id` / `erp_synced_time`；`qty` 是「累计入库量」这个事实，**永不覆写**（同坑 51 的累计量原则）。
- **`status` 映射不能一概按 ERP**：`FROZEN→LOCKED`、`EXPIRED→EXPIRED`，其余只在 `current==null||CONSUMED` 时回 `AVAILABLE`——`LOCKED` 是 MES 自己的齐套锁，ERP 不知道它，每轮同步都改回 AVAILABLE 等于把用户的锁悄悄解掉。
- **`DEFAULT` 永远不是批次**：ERP 端点 `ne(batch_no,'DEFAULT')` + 只返回 `quantity>0`，MES 侧不会凭空建 `DEFAULT` 行。
- **认领（`POST /trace/batches/{id}/adopt-erp`）**：M111 的降级回写会用 **ERP 批号**建本地手工行，真机「同名冲突」是常态而不是例外，保守策略会让 `source=ERP` 的行永远建不出来。认领先向 ERP 核实该批号确实存在于该物料该仓，再只换来源语义 + 刷快照值（`qty` 与谱系不动）。真机 MAT-002 认领后余量 99（M111 造）→ 19（ERP 真值），`qty=100` 未动。
- **端口落 `execution` 不落 `trace`**：`ErpBatchSource` 放 `com.yichen.mes.execution.trace`（与 `MaterialConsumePort` 同处），`openapi` 的 `ErpBatchSourceAdapter` 实现它；初版写 `trace/port` 编译期即失败（`openapi` 里不存在该包）。择一用 `orderedStream().findFirst()`，`warehouseId` 为空时用 `defaultIssueWarehouseId` 补齐（ERP 批次桶是「仓 + 物料 + 批号」四维）。
- 真机（tenant 1）：ERP 端点与 `inv_stock` 逐行一致、`DEFAULT` 93 未带出；`MR202612270001` 绑 ERP 批次发料 → 行 `batch_no=C-…-20261226-0001`、outbox 一次 `SENT`（`retry_count=0`）、ERP `MES_OUT` −2 件 / 成本 16.0000（2×8.0）、该批次 19→17 且 `DEFAULT` 未动，**无 30001 无降级**；停 ERP 后候选 `stale=true` 且手工行照常可选；e2e 11 项全绿。详见 `docs/erp-batch-mirror-design.md`（§10 实测）。

171. **「同名冲突」在候选清单里只能收一次，两处都收会让同一个 `batchId` 出现两行、一行 conflict 一行不 conflict**：M112 的 `upsert` 命中同名手工批次时原样返回那一行，调用方无条件 `candidates.add(...)`，随后「本地手工批次」那一步又把它以 `conflict=true` 收一次。真机表现是选批下拉里两条一模一样的批号、一条带 `⚠与本地手工批次同名` 一条不带——用户根本没法判断该选哪个，而且两行指向同一个 `tr_batch.id`，选哪条提交上去都一样。修法：**只在真拿到 ERP 镜像行（`source=ERP`）时收录**，手工冲突行统一由 `manualCandidates` 收。**判据：一个「合并两个来源」的清单，每个来源必须负责自己的行——同一个对象不要被两条路径各收一次；发现页面出现「看起来像两个但打开一样」的行，先查是不是主键重复。**

172. **写操作不能套用「查询类查不到就放行」的原则；反过来，降级返回本地存量时不能连本地手工数据一起丢掉**：M112 有两处对称的错误。① `adopt`（认领）最初照抄查询路径的容错，ERP 不可达时也返回成功——这等于让人在没有真值的情况下把手工批次标成 ERP，`source` 字段立刻失去意义；修法是写操作**必须先拿到 ERP 真值，拿不到就报错不改数据**。② `stale`（ERP 不可达）分支最初只查 `source=ERP` 的本地镜像行，把手工批次一起丢了——ERP 一次抖动就让车间连手工料都领不了；修法是补上 `manualCandidates`，且手工行 `stale=false`（它的数字是本地实时值）。**判据：同一条「查不到怎么办」的策略，读路径与写路径要给相反答案；降级路径要想清楚「本地还有哪些数据是不依赖那个外部系统的」。**

173. **`tr_batch` 的唯一约束在真机上不叫你以为的那个名字，删索引前先 `\d` 或查 `pg_indexes`**：M112 的 V57 最初写 `DROP CONSTRAINT IF EXISTS tr_batch_batch_no_key`，实际约束是 V6 建的 `uk_tr_batch_no`、键为 `(tenant_id, batch_no)`，且 V9 之后已换成独立唯一**索引**（不是列级约束），所以 `DROP CONSTRAINT` 静默无效、迁移照样「成功」，到建新索引才报重名。修法：显式 `DROP INDEX IF EXISTS uk_tr_batch_batch_no / uk_tr_batch_no` + 一个 DO 块动态删「索引列含 `batch_no` 但不含 `material_id`」的唯一索引，再建 `uk_tr_batch_material_no (tenant_id, material_id, batch_no) WHERE deleted = FALSE`。**判据：改唯一约束前先读真实结构（`\d 表名` 或 `select indexdef from pg_indexes where tablename=...`），别照早期迁移脚本推断；`DROP ... IF EXISTS` 在名字猜错时是静默的，最危险。** 同批还踩到 `tr_genealogy_edge` 的消耗边列名是 `input_batch_id`（不是 `batch_id`）。

## 19. M115 MRP 批量取整（最小起订量 + 整箱倍数，2026-12-28）

MES 侧消费 M114 在 ERP `base_material` 上加的 `min_order_qty` / `order_multiple`，把「净需求」变成「建议下单量」再落单。

- **`netQty` 不动，另立 `lotSizingQty`**：净需求是「缺口事实」，取整是「下单建议」。合并成一个数会让页面出现「净需求 500、实际只缺 37」，还会让 `shortageCount / satisfiedCount / releaseableCount` 全部失真。
- **取整顺序：先按倍数 `CEILING` 取整，再抬到 MOQ**。需求 37 / MOQ 500 / 倍数 300 → 300 → 500；反序得 600（比供应商要求的还多）。这条写进了 `MrpLine` 字段注释，因为它是纯口算最容易反的地方。
- **净需求 0 的行不能被 MOQ 抬起**：`applyLotSizing` 在 `net.signum() <= 0` 时直接返回建议量 0，否则「已被库存满足」的行会在页面上报成「建议买 500」。
- **只对采购件取整**：自制件的生产批量（最小生产量 / 舍入值）是另一组字段，本期不做；自制行 `lotSizingQty = netQty`。
- **落单改用建议量，备注写清依据**：「MRP 净需求 37，按起订 500 / 倍数 300 取整为 500，需求日 …」。**快照指纹也改用建议量**——指纹若只看 `netQty`，改批量参数后同一份计划会被判成「没变化」，从而拒绝二次落单（指纹本身只做追溯、不做回放，防重复靠「已计划量」）。
- **页面不加列**：「净需求」格内两行（红色净需求 + 橙色「建议 500」+ `el-tooltip` 四要素），表上方一条汇总「N 行取整、合计多下 X」。采购件表已 14 列、本来就有横向溢出，再加一列会把「净需求」推出首屏（详见 `docs/mrp-lot-sizing-design.md` §7 遗留）。
- 真机：同步后 `md_material` 两列 500/300，MRP 37 → 建议 500，落单 `PR20261228-001` 行 `quantity=500`、备注带取整说明；e2e 16 项全绿。

174. **「已落单」的物料不能当 e2e 固定夹具——请购单会进 ERP 在途，净需求立刻归零**：M115 的浏览器回归首版拿刚验收过的 `M-LOT-ACC-1`（净 37）做断言对象，跑之前刚好手动落过一次单，页面再算 MRP 时该行 `netQty=0`：「建议 500」标签消失、汇总条不出现，13 条断言里 5 条红，看起来像功能坏了。查明是 `purchase/in-transit/dated` 把请购单算成供给——这是设计如此（落单即视为覆盖）。修法：e2e 另造一条独立需求（`M-LOT-E2E-1` × 37，交期 +20 天）专门给脚本用，并在脚本头注释写清「不要拿被覆盖的物料当夹具」。**判据：凡「落单 / 下单 / 出库」这类会改变供给的验收动作，e2e 必须用专属夹具物料，不能复用人工验收时已经动过的那一条。**
175. **落单推 ERP 请购需要 `purchase:write`，只给 `purchase:read` 的应用会在最后一步报「ERP 业务错误：无权限访问」**：M115 真机首次落单返回 `40001 推送 ERP 请购单失败：ERP 业务错误：无权限访问`，取整链路本身完全正确，是给 MES 建的开放应用 scopes 漏了写权限。这类失败发生在「算完、落单事务回滚」之后，`mrp_release` 里只留一条 `FAILED`，看不出是谁的权限。修法：验收前先用 `select scopes from sys_open_app` 核对；建应用时读请求要 `base/sales/inventory/purchase:read`，写请购还要 `purchase:write`（出库回写要 `inventory:write`）。**判据：跨系统写接口的 401/403 一律先查凭据与 scopes，不要往业务算式上想；报错文案里带「无权限访问」时，本地算法基本是对的。**

## 20. M116 MRP 两表列结构治理（14 列 → 10/11 列，2026-12-28）

M115 收尾时留下的横向溢出（1440 视口容器 1138、内容 1407、`来源订单` 在视区外）在本期用「合并列」而不是「压列宽」解决。

- **合并依据是「同一件事的不同侧面」，不是随便拼**：`可用库存 + 可用在途 + 后续到货 → 可用供给`（三行 `库/途/后`）、`物料编码 + 物料名称 → 物料`（两行）、`提前期 → 并入建议下单`（日期一行 + 告警/提前期第二行）。明确**不合并**：毛需求 vs 净需求（来源 vs 决策）、安全库存 vs 毛需求（后者含前者）、建议下单日 vs 需求日（动手日 vs 要货日）。
- **页面合并，导出反过来拆细**：CSV 净需求模式补 `后续到货 / 建议下单日 / 提前期(天)` 三列（共 18 列），自制件这三列留空不填 0。导出是分析入口，页面为了放得下并掉的列，导出必须能单独排序筛选。
- 1440 实测：内容 1138 = 容器 1138（改前溢出 269）；1280 仍滚动 100px 但净需求右界在表内；e2e `m116-mrp-table-layout.mjs` 27 项全绿，M115 的 16 项不掉。详见 `docs/mrp-table-layout-design.md`。
- 真机造数：ERP `SO20261228-003`（MAT-002 × 5000、交期 2027-01-02）用于稳定复现「有缺口 + 建议下单日已过」的行。

176. **日期这类「不可拆的定值」在窄列里必须 `white-space: nowrap`，否则加个 2 字标签就折成两行**：M116 第一版把「建议下单日」做成 130px 一列、`date + 已过标签 + 提前期` 三件事挤在 flex 横排里，截图实测 `2026-12-26` 被折成 `2026-12-` / `26` 两行——日期折行等于看不出是哪天，比不显示更糟。修法：日期独占一行并 nowrap，告警与提前期退到第二行，列宽 130 → 140。**判据：凡「格式固定、拆开就没意义」的值（日期、单号、编码、金额），先 `nowrap` 再算列宽；`min-width` 与弹性布局都救不了字宽不够。**
177. **「表头合并」的断言要同时断言「旧列名不存在」，只断言新列名存在会漏掉「两套列都在」**：M116 的 e2e 若只写「表头含『可用供给』」，把三列改窄再加一格的情况也能通过（页面里新旧列并存、表格照样溢出但断言全绿）。写法是把两半都写进同一条：`includes('可用供给') && !includes('可用在途') && !includes('后续到货')`。**判据：改造类断言的模板是「新形态在 + 旧形态不在」，缺了后半句等于没锁。**

## 21. M117 自制件生产批量取整（最小生产量 + 生产舍入倍数，2026-12-28）

ERP 侧 `V97` 在 `base_material` 加 `min_production_qty` / `production_rounding`（对标 SAP `MARC-MINLOS` / `MARC-LOSFX`，0 = 不设），MES 镜像到 `md_material`（`V59`），MRP 对**自制件**按这两个参数把净需求抬成「建议开工量」。

- **字段独立，不复用 M115 的采购两列**：同一物料今天自制、明天采购（增删生效 BOM 会切换归类），共用一对数字必然改一边改坏另一边。`min_order_qty` 与 `min_production_qty` 实际数值常差一个数量级（起订 500 / 生产 20）。
- **顺序与 M115 一致：先按舍入倍数向上取整，再抬到最小生产量**。`applyLotSizing(row, param, make)` 按 kind 取 `floor` / `multiple` 两参；净需求 0 或 null 一律不抬升。
- **建议量仍复用单一字段 `lotSizingQty`**（语义统一为「本次动手的量」），参数回显另立 `minProductionQty` / `productionRounding`，页面 tooltip 才能说清是按哪套参数取的整。汇总条分「采购 / 自制」两段，`makeLotRoundedCount` / `makeLotExcessTotal` 与采购侧字段互不混用。
- **落单一律按建议量**：`MrpReleaseServiceImpl` 的工单 `plan_qty`、`mo.quantity`、`makeQty` 全走 `orderQty(line)`，备注写「净需求 N，按生产批量（最小 X / 舍入 Y）取整为 Z」。
- 验收：`MrpMakeLotSizingTest` 12 例 + MRP 10 类 102 例回归全绿；真机 `V97`/`V59` 执行、物料两参写入与负数拦截、MRP 建议量 80（净 77、最小 60、舍入 10、多产 3）、落单工单 `plan_qty=60`（另一夹具 37→60）。e2e `m117-make-lot-sizing.mjs` **21 OK / 0 FAIL**，M115 16 项、M116 27 项不掉。设计见 `docs/mrp-make-lot-sizing-design.md`。

178. **e2e 里写死业务数值（「净需求 37 / 建议 500 / 多下 463」）的断言，第二轮就会因为真机数据漂移而红，且看起来像功能坏了**：M117 收尾时 M115/M116 的脚本各有 1~4 条红，全部是同一物料 `M-LOT-E2E-1` 的数值发生了变化（新的销售订单进了 MRP 窗口、落单后的请购单进了在途），代码一行没改。修法：**数值类断言改成「语义 + 算术自洽」**——建议量必须是倍数（`%120===0`）且不低于起订、tooltip 里「多下 = 建议 − 净需求」、采购表取整行数与采购汇总条存在性互相蕴含；只有 `m117` 这种当轮专造的夹具才允许写死数值。**判据：e2e 断言里出现「上一轮的商业数字」就该换成语义断言；反过来说，若某个夹具是为了本轮断言专门造的，脚本头必须注明「不要复用被落单/出库动过的物料」（坑 174）。**
179. **「顺序验证」的算例，最小值必须是倍数的非整数倍，否则正序反序结果相同、测试没有区分力**：M117 设计文档与 T8 最初写「最小 60 / 舍入 10 / 净 37 → 正序 60、反序 70」，而 60 本身就是 10 的倍数，两种顺序都得 60；把顺序故意改成反序跑测试竟然全绿，差点据此认为顺序无关。改成「最小 65 / 舍入 10」后反序得 70，才实红。**判据：凡「两种顺序会给出不同结果」的用例，先手算两种顺序，确认两个结果不相等；相等就用另一组数，别用「看起来能区分」的数字。**

## 22. 前端视觉体系与 UI 回归（2026-12-29）

前端与 `yichen-erp-ui` 同源（Vue3 + TS + Element Plus），只对齐中小制造后台的成熟密度，不做花哨主题。

**样式架构（引入顺序不能乱）**
- `main.ts` 依次引入：`element-plus/dist/index.css` → `styles/tokens.css`（设计令牌/8 套主题）→ `styles/theme.css`（ERP 同源组件覆盖）→ `styles/mes.css`（MES 差异，必须最后）。换肤只覆盖 CSS 变量，页面禁止写死色值。
- 主题状态在 `store/theme.ts`，**只持久化到 localStorage**（键前缀 `mes-`），刻意不照搬 ERP 的账号偏好同步。
- 弹窗/抽屉是 teleport 到 `body` 的，全局间距原子类 `.mt8/.mt12/.mt16/.mb8/...` 不能加 `.el-main` 前缀，否则弹层内不生效。

**表格口径**
- 只读数值列 `align="right"`；序号、短单位（如“单位”列）用 `center`；满宽 `el-input-number`/`el-select` 等录入列、`el-tag`、进度条列**不**右对齐。表头跟随单元格，不单独设 `header-align`。`.el-table .cell` 已全局 `tabular-nums`，无需逐页加等宽类。
- 操作列统一 `class-name="col-actions"`，`mes.css` 全局 `td.col-actions .cell{white-space:nowrap}`；通用 `base/CrudList.vue` 的 `actionWidth` 默认 140，列配置支持可选 `align`。**裸数组字面量**里写 `align:'right'` 必须 `as const`（或把 columns 标成 `any[]`），否则 vue-tsc 把字面量推断成 `string` 报错。
- 1440 视口、侧栏展开时表体可用宽约 1125px。`fixed="right"` 操作列遮住末列，先判断是不是各列 `minWidth` 总和超宽：优先压弹性列、长编码/名称加 `show-overflow-tooltip` 或用 `.cell-stack` 双行，而不是简单加宽操作列。按钮宽度经验：2 个约 120、3 个约 200、4 个约 224（长文案另计）。工单/BOM 等宽明细表保留横向滚动，fixed 浮层遮末列在可横滚宽表上属预期，不要硬压到牺牲可读性。
- **不要把多个行操作收进“更多”下拉**：`e2e/*.mjs` 大量按按钮文本点击，收下拉会让历史脚本失效。

**两个易重犯的交互坑**
- 用字符串模式（如 `ncrDialog = '' | 'process' | 'reject'`）表达开关时，**不能直接 `v-model` 给 `el-dialog`**：初始空串会被当成“打开”，而内部按具体模式渲染的分支全不命中，得到一个无标题无内容的空弹窗。用可写 computed 收口：`get = mode !== ''`，`set(false)` 时把模式归位 `''`。
- `api/request.ts` 响应拦截器已对 `code!==0` 和网络错误统一 `ElMessage.error` 并 reject；页面 `catch` 里**不要再 `ElMessage.error(e.message)`**，否则同一错误弹两条（ATP 页曾出现双 toast）。页面 catch 只做 loading 复位、清空表格等状态收尾；本地表单校验的 `ElMessage.warning` 不受此限。

**时间格式化**
- 后端时间是本地 `yyyy-MM-dd'T'HH:mm:ss[.微秒]`，统一用 `utils/datetime.ts` 的 `formatDateTime`（截到秒、空值占位、不做时区转换）/`formatDate`。页内已 `slice(0,16|19)` 截掉毫秒的短格式可保留；`new Date().toISOString().slice(0,10)` 用于导出文件名、`toLocaleString` 用于数字千分位，都不是时间展示缺陷，勿混改。

**UI 自动化回归（playwright-core + 本机系统 Edge，脚本在本仓 `e2e/`，回仓库根执行）**
- `node e2e/ui-route-audit.mjs`：从 router 自动提取全部子路由做只读巡检（接口 `code!=0`、HTTP≥400、pageerror、错误 toast、操作按钮换行、时间截断），`ONLY=atp,bom` 可按路由子串过滤；报告与异常截图在 `e2e/ui-shots/`（已 gitignore，不入库）。
- `ROUTE=/x NAME=n node e2e/ui-theme-shots.mjs` 单页列宽/溢出/换行；`ui-click-shot.mjs`（`BTN/BTN2/KIND=dialog|drawer/MEASURE`）、`ui-drawer-shots.mjs`、`ui-wo-shots.mjs` 用于弹层。脚本从 `/tmp/mes.token` 读登录态注入 localStorage。
- 纯 curl 发现不了前端传参/解包/换行问题，UI 改动以真实浏览器截图或上述脚本为准；`npm run build` 含 `vue-tsc` 与雪花 ID 精度 prebuild，是最低类型闸门（项目未配 ESLint）。

**本地起后端做真机验收**：PG `15433`、Redis `16380` 容器在运行时，直接 `java -jar yichen-mes-admin/target/yichen-mes-admin-*.jar` 即可（默认 JWT 密钥能验 `/tmp/mes.token`），健康检查 `http://localhost:18081/api/v1/health`，前端 dev `5174`。注意检验单列表是 `/api/v1/quality/orders`（不是 `inspection-orders`）。ERP 集成关闭时 ATP/对账类接口返回 `40001 ERP 不可用` 属预期降级，不是前端 bug。

## 23. M118 委外工序：工序委外标记 + 任务快照（2026-12-29）

**范围**：本期只做「工序能标记外协 + 下达时快照」，不做下发委外单、不发料、不回写成本（M119/M120）。设计文档 `docs/subcontract-operation-design.md`（D1–D6 + T1–T13 + 反向验证 A–D）。

**五列挂工序、不下沉 BOM**：`base_operation` 与 `wo_operation_task` 各加 `is_outsourced` / `subcontract_supplier_id` / `subcontract_supplier_name` / `subcontract_price` / `subcontract_lead_days`（V60，均带 COMMENT）。委外是「这道工序在哪做」的问题，不是「这个件由什么构成」，所以不写 BOM 行；任务表加 `(work_order_id, is_outsourced)` 索引供 M119 按工单捞外协任务。

**供应商不建镜像（D2）**：MES 只存 id + 名字冗余，下拉走 `GET /api/v1/base/suppliers/options` 实时调 ERP `/open/v1/base/suppliers`，ERP 抖动时**降级空列表 + warn 日志**而不是报错——主数据查不到不该阻断工序维护（同 ERP 坑 65 的放行原则）。

**校验与清零一起写在 `OperationController.normalizeOutsource`**：勾委外但没选供应商 → `10001 委外工序必须选择外协供应商`；单价负数 → `10001 委外加工费单价不能为负数`；提前期负数同理；**不勾委外时四列强制清零**（null/null/0/0），并把这个方法接进 `create`；`update` 因为走 `lambdaUpdate` 显式 set，五列都在，规避 `updateById` 跳 null（ERP 坑 61 的 MES 版本）。真机验过：勾选→保存→列表显示 `鑫达五金厂 · ¥15.8/件`；取消勾选→保存→库内四列真为 `null/null/0/0`，列表回 `—`。

**下达时快照**：`WorkOrderServiceImpl.release()` 生成 `OperationTask` 时按工序复制五列（null 归 0）。真机另验了一条语义：**改工序不影响已下达任务**——把工序改成未委外后，已下达任务的 `is_outsourced=true / 鑫达五金厂 / 15.8 / 5` 原样保留。快照存在的意义就是「下达那一刻认下的外协条件不随后续主数据漂移」。

**前端共用组件两处向后兼容扩展（`base/CrudList.vue`）**：① `FormField` 加 `filterable` / `remote` / `remoteMethod` / `loading` / `visibleWhen`；模板从「`v-for` + `v-if` 同元素」改成 `<template v-for>` 包内层 `el-form-item v-if`——**Vue 3 里 `v-if` 优先级高于 `v-for`，同元素上二者不可用**；② 新增可选 prop `beforeSave`，`save()` 里先整形再提交（工序页用它把供应商名冗余进 payload）。原先想「只改工序页不动 CrudList」，但远程下拉与条件字段没法在页面侧实现，扩展保持默认行为不变，其它用 CrudList 的页面零改动。

**测试**：`OperationOutsourceTest` 8 例全绿（V60 五列、勾选校验三条、清零、下达快照、非委外任务四列归 0）。反向验证 3 条实红后恢复：B 去掉清零 → `clearingOutsourceResetsColumns` 红在「供应商必须清空 expected null but was 900001」；C 不去复制快照 → `releaseSnapshotsOutsourceFields` 红 `expected true but was false`。**A/B/C 三条都要先 install 对应模块（`yichen-mes-base` / `yichen-mes-execution`）**，否则跑的是旧 jar，会得到「假绿」。

**前端回归**：`node e2e/m118-outsource-operation.mjs`（回仓库根跑）**12 OK / 0 FAIL**，覆盖「未勾时三字段不出现 → 勾上出现 → 远程选 ERP 供应商 → 保存后列显示 `鑫达五金厂 · ¥15.8/件` → 取消后回 `—`」。

**本轮三个坑**
- **反向验证 patch 写成 `if (...) { return; // 反向验证 }` 且后面还有语句 → Java unreachable，编译失败**；若只看 `tail -3` 就当成绿，实际跑的是上一个 jar。改判据用 `if (false) { ... }`，且 install 的返回码要看全。
- **工单测试造数必须直接写 `status='SCHEDULED'`**：`wo_order` 状态机 `CREATED→{SCHEDULED,CANCELED}`、`release()` 要求 `SCHEDULED→RELEASED`，直插 `CREATED` 再 release 会报「工单不允许从 CREATED 迁移到 RELEASED」（首跑 8 例挂 2 例就是这个）。
- **ERP `base_supplier` 没有启停列**，设计里「供应商已停用 → 拦」不可实现，测试与文档都改成「供应商不存在 → 10001」。
- **UI 美化后老 e2e 的登录选择器会整片失效**：登录页 placeholder 成了「请输入用户名 / 请输入密码」、按钮文案是「登 录」（带空格），`getByRole('button', {name:'登录'})` 与 `placeholder="用户名"` 都匹配不到。新脚本用 `input[placeholder="请输入用户名"]` 与 `button.submit`，改页面时同步核一遍 `e2e/*.mjs` 的登录段。
- **给既有表加 `NOT NULL DEFAULT` 列，实体字段必须同时给默认值，否则老代码造数会插 null**：V60 的 `base_operation.is_outsourced` 是 `NOT NULL DEFAULT false`，但实体写 `Boolean isOutsourced;` 就是 null，`ApsWorkshopPoolFlowTest` 用 `new Operation()` 造工序时并不设这几列 → `null value in column "is_outsourced" violates not-null constraint`，**本地只跑新测试类全绿、CI 跑全量 781 例才红**。修法是在实体上 `= Boolean.FALSE` / `= BigDecimal.ZERO` / `= 0`，让 Java 侧默认值与 DDL 一致（不是改测试迁就代码）。**判据：凡新增 `NOT NULL DEFAULT` 列，就要问「有没有别的代码路径 new 这个实体」，答不出来就先把默认值写上；并且新组件收尾必须跑一次全量，别只跑新类。**

## 24. M119 委外下发与委外发料（2026-12-29）

**范围**：MES 把「标记了委外的工序」下发成 ERP 委外加工单，发料走 ERP 委外发料接口（只记一次成本）。设计文档 `docs/subcontract-issue-design.md`（D1–D6 + T1–T11 + 反向验证 A–D + §9 真机踩坑六条）。ERP 侧无新迁移（仍是 V98），MES 侧 V61。

**下发（D1/D2）**：工单详情页手动点「下发委外」，只为 `is_outsourced` 的工序建单，组件取 `BomLine.operationSeq == 工序 seq`；该工序没挂组件不拦（生成纯加工费委外单）。台账表 `wo_subcontract_dispatch`，`external_no = 工单号-工序号`、`biz_no = ERP 回单号`，`(tenant_id, operation_task_id)` 部分唯一索引保证一工序一单。**`sourceType` 只能传 `MES_WO`**——首轮下发全 FAILED 就栽在发了 `WRO`（真机才有，单测两边用各自常量永远对得上）。

**发料（D3/D4/D5）**：复用 `wo_material_issue`（V61 加 `issue_scene` / `subcontract_no`），**不新增 outbox topic**：仍发 `MATERIAL_ISSUED`，payload 加 `scene` / `subcontractNo`，`MaterialIssueHandler` 分流——`NORMAL` 走 `outbound`，`SUBCONTRACT` 调 ERP 委外发料（ERP 内部记 `SUBCON_OUT` + 1405），**不发 `MES_OUT`**（发了就是双扣库存双记账）。校验三道：本地累计 ≤ 工序需求量、**ERP 待发量（`SubcontractPendingPort` 前置同步拦）**、ERP 兜底。

**待发量前置校验是可选依赖**：`MaterialIssueServiceImpl` 注入 `ObjectProvider<SubcontractPendingPort>`（execution 模块不能反依赖 openapi），`assertSubcontractPending` 放在 `assertCumulative` 之后、扣批次之前；端口查不到/未启用 → 空 Map 放行（交给 ERP 兜底），`ErpCallException` → `10005` 不放行。

**⛔ ERP 只认 externalNo、不认 bizNo**：页面给用户看的是 SC 单号（bizNo），`GET /open/v1/purchase/subcontracts?externalNos=` 只按 externalNo 过滤。`SubcontractPendingPortImpl.externalNoOf()` 先用台账的 `erp_biz_no` 反查本地 `doc_no` 再查 ERP。第一版直接把 SC 号传过去 → 查不到 → 空 Map → **校验被静默跳过**，超发照样发出去进 DEAD（真机两笔）。

**测试**：`SubcontractDispatchTest` 17 例全绿（V61 两列、场景校验、工序归属、下发 sourceType/幂等/失败后成功清 error_msg、超发同步拦、待发内放行、bizNo→externalNo 换算）。用 `@TestConfiguration` + `@Primary` 的 `StubErpClient extends ErpOpenApiClient` 与 `StubPendingPort` 替换外部依赖（不 mock，避开 ERP 坑 26）。**`-pl ...-admin` 不带 `-am` 会跑本地仓库旧 SNAPSHOT → 报「程序包不存在」，改代码后一律 `-am`。**

**前端回归**：`node e2e/m119-subcontract-dispatch.mjs`（回仓库根跑）**21 OK / 0 FAIL**：工单抽屉委外区（下发按钮 / ERP 单号 / 已下发 / 待发 0）与领料页场景切换（切委外出现「ERP 委外单」与「委外工序」列，切回普通消失）。

**本轮四个坑**
- **「物料 null」**：`Map.putIfAbsent(id, line.getMaterialCode())` 在页面只传 `materialId` 时 value 就是 null，`getOrDefault` 对「key 存在、value 为 null」不触发默认值 → 提示成「物料 null 本次 9」。改落 `materialLabel(line)` 兜底；单测补 `SET material_code = NULL` 才复现（原先测试自带 code，断言抓不到）。
- **成功后 `error_msg` 不清**：`updateById` 跳 null（ERP 坑 16 的 MES 版），改成 `lambdaUpdate().set(errorMsg, null).set(updatedTime, now)`。表现为「下发成功了页面还显示上次失败原因」。
- **`sys_outbox` 的 `status` 是死列**：代码与索引都用 `send_status`，`status` 全是 `NEW`。排障按 `status` 查会得出「事件都没发」；`last_error` 在成功时也写回执摘要，页面别当失败展示。两处都先记账未清理。
- **ERP 回执的 `issueNo` 取的是最旧单**：`SubcontractView.issues` 是 `issue_date desc, id desc`，`latestIssueNo` 却取 `get(size-1)`。已在 ERP 侧加 `lastIssueNo`（本次单号显式回填）+ 兜底改 `get(0)`，MES 拿到的就是本次发料单号。**「列表取最后一条当最新」先看 SQL 排序方向。**

**真机遗留（未清理，M120 一并收敛）**：`MR202612290002`（7 件）与 `MR202612290003`（10 件）在 M119 修复前已 `ISSUED` 且本地扣了批次，但 ERP 拒收、outbox 是 `DEAD`——即「MES 已发 / ERP 未发」差 17 件。**不要直接红冲**：红冲会写 `MATERIAL_RETURNED` 推 ERP 反向入库，反而虚增 ERP 库存。收敛方式留到 M120（委外收货与成本回写）时按「死信 + 本地领料单」双向核对后人工修批次或做专项补偿。另：本次验收后 ERP 侧 `MAT-002 @ WH-MES-RAW` 为 93（108 − 4 − 6 − 5）。


## 25. M120 委外收货与成品成本闭合（2026-12-29）

**范围**：末工序委外的工单，成品**唯一入库点**是 ERP 委外收货（`SUBCON_IN` + 1405/1408/2202 + 加工费应付）；MES 侧只留收货台账，生产完工时入「产出 − 委外已收」。设计文档 `docs/subcontract-receipt-design.md`（D1–D7 + §10 真机结论）。MES V62 `wo_subcontract_receipt`，ERP 无新迁移（仍 V98）。

**契约**：`POST /api/v1/open/v1/purchase/subcontracts/{bizNo}/receipts`（**用 `bizNo` 不用 `externalNo`**，与下发相反——同一组接口里两个方向各用各的号，别照抄），body `{idempotencyKey, receiptDate, lines[{materialId,itemLineNo,quantity,batchNo,serialNos}]}`，回 `{receiptNo,postedLines,componentCostAmount,processingAmount,totalAmount,itemPending[],idempotent}`。MES 端点 `POST/GET /api/v1/execution/orders/{workOrderId}/subcontracts/receipts`，权限沿用 `exe:workorder`（避开 ERP 坑 49 的「新增菜单三处改」）。

**成本口径**：非末次 `issued_component_amount × qty / ordered`（4 位 HALF_UP），**末次取剩余**吸收尾差；加工费 = `qty × 单价`；应付只对加工费生成（加工费 0 不生成应付，凭证也就不加该行）。真机 4+6：料钱 22.4324 + 33.6486 = 56.0810（已发组件全额摊完），加工费 63.20 + 94.80 = 158.00。

**两个只有真机才暴露的坑**
- **跨系统 `materialId` 不同源**：MES 的物料 id 与 ERP 的物料 id 是两套编号（M118/M119 手工建单用的是 ERP 自家 id）。收货若把 `workOrder.productMaterialId` 当成品行传给 ERP，ERP 按自己的 id 匹配必然落空 → `10001 该委外单没有这个成品行`。改成**先按 `externalNo` 回读 ERP 委外单、取它的 `items[0].materialId`**（同时也拿到 `pendingQty` 做前置校验），回读不到就报错、**不用 MES id 兜底**——兜底只会把真因藏进 ERP 的报错里。同源问题：任何「MES 凭证/单号传给 ERP」的地方都要问一句「这个 id 是谁的编号空间」。
- **早退判断排在了配置校验之后**：`WorkOrderCompletedHandler` 原先先校验 `default-warehouse-id`，再算 `quantity = producedQty − subcontractReceivedQty`；整单委外的工单本该跳过入库，真机却被「未配置入库仓库」拦成 `DEAD`（`c5` 场景）。**把 `quantity <= 0` 的早退提到所有前置校验之前**，并补 `M10 fullyReceivedSkipsEvenWithoutWarehouse`（先 `setDefaultWarehouseId(null)` 再断言仍跳过）。凡「本该什么都不做」的分支，都要排在所有前置校验之前。

**测试**：MES `SubcontractReceiptTest` 10 例（M1–M10）；ERP `OpenApiSubcontractReceiptTest` 10 例（T1–T10）。反向验证做过三条并已恢复：handler 去掉扣减 → M8/M9 红；末工序校验短路 `if (false && ...)` → M2 红；ERP `pendingQty` 不减 `receivedQty` → T1 红。

**前端回归**：`node e2e/m120-subcontract-receipt.mjs`（回仓库根跑）**25 OK / 0 FAIL**——已收满显示 `10/0` 且「收货」按钮收起、收货台账两行（料钱/加工费/入库成本/`SCR` 单号）、待收 `0/5` 时按钮出现且弹窗默认填满待收、提交后台账 +1 行并变 `5/0`、页面零接口错误。**未下发的工单委外表根本不渲染（`v-if subcontracts.length`），脚本要先点「下发委外」再读表**，直接 `innerText()` 会等到超时。

**真机数据（M121 接手须知）**：`WO202612290001` 已收货 10 件并 `COMPLETED`（outbox `WO_COMPLETED` 摘要「产出已全部由委外收货入库（已收 10.0000），跳过重复入库」，`SENT`）；回归夹具 `WO202612290003` / `-004` 各收 5 件（`SC202612-012` / `-013`，加工费应付各 79.00）。ERP 成品 `M-MKL-E2E-1 @ WH-MES-RAW` 累计 **20**。`inv_transaction.SUBCON_IN` 的 `source_biz_no` 为空、`biz_no` 才是收货单号（M118 起的既有行为，M121 可一并补齐）。M119 那 17 件死信差额本期**未收敛**（本期只做收货，不含红冲/补偿）。

**启动参数**：MES 真机需 `YICHEN_MES_ERP_IN_WAREHOUSE_ID`（或 `..._DEFAULT_WAREHOUSE_ID`），否则非委外的完工入库会因缺仓库配置全成 DEAD；本期已补上该 env。

## 26. M121 委外退料：复用领料退料入口 + 同步可退量校验（2026-12-30）

**范围**：委外发料后的「未用组件退回供应商」不再新建单据，**复用领料单的退料入口**（`POST /api/v1/execution/issues/{issueId}/returns`），事件 `MATERIAL_RETURNED` 加 `scene=SUBCONTRACT` + `subcontractNo` 分流到 ERP `/purchase/subcontracts/{bizNo}/returns`（`SCT` 退货单 + 借1405/贷1408）。设计文档 `docs/subcontract-return-design.md`（D1–D6 + §9 实测 + §9.1 四个缺陷）。MES V63 `wo_subcontract_dispatch.returned_qty`，ERP V99。

**MES 侧改了什么**：`MaterialReturnedPayload` 加 `scene` / `subcontractNo` / 行 `materialCode`；`MaterialReturnHandler.handleSubcontractReturn` 走委外退货接口（幂等键 `SCS-RET:{退料单号}`）、`recordSubcontractCost` 把 ERP 回执金额写回原领料行、`recordDispatchReturned` 累加台账镜像 `returned_qty`；`SubcontractDispatchService.findMesMaterial` 用 `md_material.erp_material_id` 把 MES 物料 id 翻成 ERP id（未登记则原样透传并带编码）；工单委外区加「已退（组件）」列与 tag 上的「· 可退 x」。

**可退量必须同步校验（本期最重要的坑）**：第一版只在 outbox handler 里按 ERP 的 `returnableQty` 校验，真机「收货后再退 1」表现为**接口返回成功**——本地退料单已落库、批次已回补，outbox 才变 `DEAD`（`RT202612300003`），ERP 一分没退，两侧库存不一致。修法是新增 `SubcontractReturnablePort`（execution 定义、openapi 的 `SubcontractPendingPortImpl` 一并实现），`MaterialReturnServiceImpl.post` 在**落库前**同步问 ERP，超退直接 `30034`；handler 侧保留校验做并发兜底（`SubcontractReturnTest.M5b` 锁「post 通过后 ERP 侧被消耗」的窗口）。**凡是「本地先改账、再让 ERP 决定能不能做」的路径，校验前移到同步段，异步只当兜底。**

**一个 SPI 两种语义要拆参数，不要拆类**：`SubcontractPendingPortImpl` 原来只取 `pendingQty`（发料前置），本期要取 `returnableQty`（退料前置），抽成 `index(subcontractNo, pending)` 一个私有方法 + 两个对外方法——两者共用「`SC` 号换 `SCD` externalNo」这段最容易错的逻辑（直接拿展示号当 `externalNos` 查会「查不到 → 空 Map → 跳过校验」）。

**降级口径（与发料一致）**：集成未启用 / ERP 按 externalNo 查不到这张单 → 返回 `EMPTY`，调用方跳过校验（交 ERP 接口权威校验）；**真正调用失败抛 `10005` 让用户重试，绝不放行**——放行等于本地先扣/先补，ERP 再拒就成了差额。

**台账镜像只是镜像**：`wo_subcontract_dispatch.returned_qty` 与组件的 `issued/returned` 都不回减已发量（与 M44/M51 的「累计量保留、另立冲减量」同源）；「还能退多少」只认 ERP 回读。

**测试**：`SubcontractReturnTest` 11 例（M1 事件字段与幂等键 / M2 超本地已发量 / M3 scene 分流不落普通反向入库 / M4 用编码换 ERP 组件 id / M5 post 同步拦超退且不推事件 / M5b handler 兜底 / M6 台账镜像幂等 / M7 成本回写 / M8 ERP 原话不吞 / M9 委外单号缺失 / M10 幂等命中不重复累加）；`SubcontractDispatchTest` 19 例（含编码兜底、ERP id 翻译）。反向验证实红后恢复：`post` 去掉同步校验 → M5 红；`assertSubcontractPending` 只按 id → 对应例红。

**真机数据**：`WO202612300002` → `SC202612-015`：发 6（`SCL202612-015` 33.6486）→ 退 2（`SCT202612-002` 11.2162）→ 收 4（料钱 22.4324、加工费 63.2、`1408` 清零）→ 再退 1 被 `30034` 拦。`SC202612-014` 是旧口径现场（料钱只摊 14.9549、`1408` 残留 7.4775），不修补。缺陷 #4 留下的幽灵退料单 `RT202612300003` 及其 DEAD 事件已随修复**逻辑删除**（`wo_material_return` / `_line` / `sys_outbox` 各置 `deleted=true`，`issue_line.returned_qty` 回退到 2），MES 与 ERP 的 `issued 6 / returned 2 / consumed 4` 现已一致。

**前端回归**：`node e2e/m121-subcontract-return.mjs`（回仓库根跑）**10 OK / 0 FAIL**：`MAT-002 待发 0 · 可退 0`、委外表「已退（组件）」= 2、退料弹窗填 1 后只出 error（文案含「还可退 0」「已收货消耗」）无 success、退料台账条数不变、零接口错误。

**重启踩到的自身问题**：`pkill -f "yichen-mes-admin-0.1.0-SNAPSHOT.jar"` 会**匹配到执行 pkill 的那个 bash 自己**（命令行里含同样的字符串），结果把自己杀了、旧进程仍在，接着「Port 18081 was already in use」而新进程退出、`/api/v1/health` 回 500 且日志仍在刷（是旧进程在写）。按端口杀才对：`P=$(lsof -tiTCP:18081 -sTCP:LISTEN); kill -9 $P`。

## 27. M122 发料死信差额就地撤销：`reverse` 自动判据 + `IGNORED` 第五态（2026-12-30）

**范围**：`MR202612290002`（7 件）/`MR202612290003`（10 件）都是 `SUBCONTRACT/SC202612-010` 发料单，`MATERIAL_ISSUED` 死在 ERP「发料数量超过应发数量」。**它们是真超发**：另一张单已把 `SC202612-010` 组件发满 10 件且全收（`issued 56.0810 / received 10`），所以 ERP 拒得没错，重推一万次也还是超发。这类「单据本身就是错单」的死信唯一出路是**承认它、本地红冲、别去烦 ERP**。设计文档 `docs/issue-reverse-local-design.md`（D1–D5 + §11 实测）。**无迁移**（`send_status varchar(16)` 无 CHECK，两仓版本不动：MES V63 / ERP V99）。

**D1：红冲前先问「ERP 到底知不知道这张单」**。`MaterialIssueServiceImpl.reverse(id)` 改为查 `sys_outbox` 里 `doc_no=本单号 AND topic='MATERIAL_ISSUED'` 的最新一条，**只有 `SENT` 才走老口径推 `MATERIAL_RETURNED`**；`DEAD/FAILED/NEW/查不到` 一律只做本地红冲（回补批次、写 RETURN 谱系、置 `REVERSED`），不写任何 outbox。查不到也按「未过账」处理：**宁可 ERP 少一笔可人工补，也不要在 ERP 凭空多出一笔入库（账更难修）**。返回 `MaterialIssueReverseResult{erpNotified, reason}`，页面能直接说清这次红冲有没有通知 ERP。

**D2/D3：撤销入口与第五态**。`POST /api/v1/execution/outbox/{id}/revoke-local`（body `{reason}`，必填）→ 以 payload 的 `issueDocNo` 找领料单 → `reverseLocal(id, reason)`（强制不通知 ERP）→ 事件置 **`IGNORED`**（`last_error` 保留原错 + 追加「已本地撤销：<原因>」，`remark` 记原因，`next_retry_at` 必须显式清 null——`updateById` 跳 null，见坑 37）。守卫：非 `MATERIAL_ISSUED` 主题 / 已 `SENT` / 已 `IGNORED` → `30048 OUTBOX_REVOKE_REJECTED`；领料单非 `ISSUED` → `30002`；已有退料记录 → `30035`（与红冲同守卫）。`summary` 单列 `ignored`、不计待处理；调度器与 `repush` 选集**不含** `IGNORED`（`MaterialIssueReverseLocalTest.N8` 锁）。

**D4**：本期只放开 `MATERIAL_ISSUED`。`MATERIAL_RETURNED` / `WO_COMPLETED` 撤销各需另一套补偿链（撤回退货单 / 撤回完工），一律 `30048`。

**最容易被漏的读口：M106 对账看板**。第一次真机核对 `diffCount` 仍是 13——`EVENT_PENDING 3→1` 的同时 `ERP_TX_MISSING 4→6`。根因 `ErpReconcileService.worstEventStatus` 只认 `DEAD/FAILED/NEW`，**其余一律 fallback 成 `SENT`**，于是两张「从未送 ERP」的单被当成「送达了但 ERP 丢了流水」。修法：`judge` 事件层之前加一支「事件全 `IGNORED` → 已本地作废、不参与比对、判 `OK`」，`eventStatus` 如实显示 `IGNORED`。修后 `diffCount 13→11`、`okCount 33→35`。**判据：给状态机加一态时，把所有按 `send_status` 分支的读口列一遍（调度器 / 重推选集 / summary / 对账看板 / 缺口台账），`xxxOrDefault(成功)` 的写法加新态就会静默说谎。**

**下游口径自动收敛（不用改代码）**：成本缺口台账 `GAP_WHERE` 与对账 MES 侧都靠 `h.status='ISSUED'`，红冲成 `REVERSED` 后两处自动退出——撤销两条后缺口各 0 行。

**测试**：`MaterialIssueReverseLocalTest` 11 例（N1 DEAD 只本地 / N2 SENT 老行为 + `scene` 保留 / N3 委外 DEAD 只本地 / N4 撤销 happy path 四项留痕 / N5 已 SENT 拒 / N6 异主题拒 / N7 有退料拒且事件不动 / N8 撤销后不被重推捞回 + 重复撤销拒 / N9 退出缺口台账 / N10 退出已发合计 / N11 见 `ErpReconcileTest`）；`MaterialIssueFlowTest` 按新口径改写两条（`reverseAfterIssuedSyncedWritesOutbox` 先置 `SENT`、新增 `reverseUnsyncedIssueStaysLocal`）；`ErpReconcileTest.ignoredEventCountsAsOk`（21 例）。回归 156 例全绿。反向验证实红后恢复（无 `if (false)` 残留）：判据恒 `return true` → N1/N3 红；删 topic 校验 → N6 红；`repush` 选集加 `IGNORED` → N8 红。

**真机数据**：撤销两条后 `summary.ignored=2 / dead=1`（剩 `MB202612170002`，倒冲批次不存在，留 M123）；领料单与行 `REVERSED` + `reverse_time`；`MATERIAL_RETURNED` 事件 **0 条**；ERP `inv_transaction 607 / fin_voucher 632` **前后一致**、`SC202612-010` 组件不变；对账看板 `diffCount 13→11`。

**前端回归**：`node e2e/m122-outbox-revoke-local.mjs`（回仓库根跑）**16 OK / 0 FAIL**：五张卡（已撤销=2、死信=1）、主题表「已撤销」列、状态下拉含「已撤销」且筛出 2 行、IGNORED 行无撤销按钮、弹窗三件事文案、空原因被拦且不发请求、取消后数据未动。反向验证：把 `card-ignored` 的 `card-value` 改成 `0` → 第 2 条实红。

**e2e 两个自身坑**：① 登录按钮文案是「**登 录**」（中间空格，美化后的排版），`filter({hasText:/登录/})` 永远匹配不到，用 `button.submit`；② 断言「IGNORED 行没有撤销按钮」**不能按行文本**判断——撤销原因本身会写进 `last_error`（「…已本地撤销：…撤销本地单据」），必须数行内按钮。

## 28. M123 领料批次分配只认「ERP 有桶」的批次（2026-12-30）

**范围**：`MB202612170002`（`NORMAL/BACKFLUSH`，MAT-001 80 + MAT-002 50）指向两个 `source=MANUAL`、`warehouse_id` 空的自造批次，ERP 按批号精确扣桶报 30001 → M111 跨批降级总量也不够 → DEAD。**根因不是重试，是分配**：`MaterialConsumePortImpl.allocate` 只看本地 `status=AVAILABLE + remaining_qty>0 + 未过期`，**从不看这个批号在 ERP 是否存在**。「本地有」不等于「ERP 有」。设计 `docs/issue-batch-erp-first-design.md`（D1–D6 + §8/§10）。迁移 MES **V64**（`tr_batch.erp_bucket`）；ERP 无改动（V99）。

**D1/D2：建单前一次批量问 ERP，分配按三档可选**。`GET /open/v1/inventory/batches?materialIds=`（ERP 侧 50 物料一批，`ErpOpenApiClient.fetchBatches`）→ 复用 M112 的镜像落地 + 刷新 `erp_bucket` → 每行 `ErpBatchScope` = `BATCHED`（只从 ERP 集合内挑，含同名 `MANUAL`）/ `NO_BUCKET`（按本地 FEFO 但 **payload 不带批号**）/ `UNKNOWN`（不可达，同样不带批号 + `[M123]` 留痕）。排序仍是 FEFO，只多一层「可选集合」过滤。

**D3：数量判据换成 ERP 可用量，且「整行不扣」**。`BATCHED` 下用集合内 `remaining_qty` 之和；`NO_BUCKET`/`UNKNOWN` 拿不到总量 → **不做前置拦截**（硬拦会误杀本地有账的常规场景）。倒冲不足落 `BACKFLUSH_SHORTAGE`（安灯），手工领料同口径抛 **`30002`**（MES 的 `30001` 是工单状态码，别混）。

**D5/D6：打标 + 停用**。`erp_bucket`（YES/NO/UNKNOWN）+ 新状态 `VOID`（`status` 是 varchar 无 CHECK，只加代码支）；`POST /trace/batches/{id}/void`（守卫 `source=MANUAL` + `erp_bucket=NO` + 未 `VOID`，一次性**停用 + 余量清零 + 留痕**，不给人留「停用了还挂库存」的中间态）；`POST /trace/batches/verify-erp?materialId=` 是实施中补的——`erp_bucket` 原先只在发起领料/倒冲时被动刷新，「清理自造批次」没有单可发，`NO` 永远打不上、停用按钮永不出现。

**实施中修出的四个缺陷（都由测试抓到，记下来别重踩）**：
1. `assertErpBatchScope` 判「ERP 不按批管理」时**不能先看 `line.getBatchNo()` 为空就 continue**——倒冲的 `batchNo` 是在 `issue()` 的扣批次循环里才回填，此处读到 null，零桶物料的 payload 照样带 ERP 不认的批号。判据必须落 `materialId`。
2. `ErpBatchSourceAdapter.fetchAll` 集成未启用时**返回 `null`（约定 null=没查），不能返回空 map**——空 map 会被当成「已查询且每物料零桶」，把全部领料事件的批号置空。
3. `erpInsufficient` 必须**先判再扣**：先扣 14 再抛 30002 会让整单回滚成 `BACKFLUSH_FAILED`（安灯看到「技术失败」而非「缺料」）。
4. 测试桩必须 `implements Ordered` + `HIGHEST_PRECEDENCE`：`ErpBatchMirrorServiceImpl` 用 `orderedStream().findFirst()` 择一，**`@Primary` 不参与这个排序**（坑 53 延伸）。

**测试**：`IssueBatchErpFirstTest` 10 例（N1 桶优先 / N2 零桶抑制批号 / N3 不足落安灯 / N4 手工 30002 / N5 不可达留痕 / N6 镜像打标 / N7 void happy / N8 三守卫 / N9 VOID 不进候选 / N10 两参兼容）；回归批 6 类 **65 例全绿**。反向验证实红后恢复：忽略白名单 → N1 红；判据退回本地 → N3 红；VOID 参与分配 → N9 红（脏数据要改成「VOID 但仍剩 50」才有意义）；零桶不抑制批号 → N2 红。

**真机验收（2026-12-30）**：撤销 `MB202612170002` → 回补 80/52 → `verify-erp` 给两个物料打标（MAT-001 4 个无桶、MAT-002 1 个）→ `void` 两个自造批次（清 80 / 52 + 两条 `VOID` 谱系边）→ 造 `WO202612300004`（planQty 2、两序）逐序报工：`MB202612300001/002`（MAT-001 2 @ `C-2128703411397332993-20261226-0001`）、`MB202612300003`（MAT-002 2 @ `C-2128703411653185538-20261226-0001`），三张 outbox 全 `SENT`，ERP `inv_transaction 610→613`、`fin_voucher 657→660`（MES_OUT 批号即 ERP 桶）→ 手工领料 MAT-002 需求 20 / ERP 可用 13 被 `30002` 拦下、单据停 `DRAFT`、零 outbox。**「ERP 总量不足的倒冲」只由单测 N3 覆盖**（真机要造 planQty≫ERP 库存的工单，会真扣数十件）。

**前端**：`BatchTrace.vue` 加「ERP 桶」列（`YES` 绿 / `NO` 红 / `UNKNOWN` 灰 + tooltip）、状态下拉「已停用」、`erpBucket` 与 `keyword` 筛选、「与 ERP 核对」按钮（多物料逐个调、汇总一条 warning）、停用弹窗（三件事文案）；`MaterialIssue.vue` 选批下拉 `:disabled="erpBucket==='NO'"` + 「⛔ ERP 无桶，不可发料」。

**e2e 三个自身坑**：① 领料表单是 **`el-drawer` 不是 `el-dialog`**（`新建领料单` 按钮打开的是 70% 宽抽屉）；② Element Plus 新版**把 placeholder 渲染到 `.el-select__placeholder` 的 span，input 的 `placeholder` 属性是空**，`input[placeholder="搜编码 / 名称"]` 永远匹配不到；③ 抽屉里还有别的 `el-select`（工单、隐藏占位），按文字 `hasText` 过滤也不稳——**按表格列序号定位**（`td.nth(5)` = 批次/序列号）最可靠。

## 29. M124 委外发料成本按行回写 + 历史指纹回填 + 缺口原因三态（2026-12-30）

**范围**：缺口台账 5 条 `ISSUE` 全是委外发料、`issued_cost_amount = 0`。三个叠加事实：① `MaterialIssueHandler#handleSubcontract` 整单提交后**一行成本都没写**（原注释「成本回写留给 M120」从未落地）；② 原注释「ERP 只回整单合计不分行」是**MES 客户端自己的取舍**，ERP 的 `pur_subcontract_issue_item` 一直有 `cost_amount/unit_cost`；③ `pur_subcontract_issue` **没有 `external_no`**，历史行无法按单号回指。真机曾「退了比发的还值钱」（发 6 件 `issuedCost=0`、退 2 件 `returnedCost=11.2162`）。设计 `docs/subcontract-issue-cost-design.md`（D1–D9）；ERP 迁移 **V100**；MES 无迁移。

**D1/D2/D3**：ERP 发料单落 `external_no`（全局唯一部分索引，不带 subcontract 维度）+ 写响应补 `lines[]`（读已落库行成本，零重算）；MES **按下标对齐**回写（两边行号体系不同，按 `lineNo` 硬配会串行），行数不等整批跳过并留痕，找不到行跳过该行不抛异常。

**D4 实施时被推翻的初版**：原设计要新增 `POST /execution/issues/cost-backfill`，落地改成**复用 M107 既有 `POST /execution/issues/cost-gaps/backfill`**（同一动作不开两个入口，坑 62）。内部加 `backfillSubcontract(issue, result, claimed)` 分支。

**D8 历史回填的真机现实（本条最值得记）**：只认 `externalNo` 在真机上**完全无效**——15 张历史发料单 `external_no` 全为 `null`（`SC202612-001`~`015`），首轮 3 张单直接 `missingDocs=[MR202612290001]`。补 `matchByFingerprint` 回退：候选限定**同一委外单名下**，排除已带 `externalNo`（属别的 MES 单）和本次调用已认领的（`Set<String> claimedIssueDocs`），指纹 = **行数相同 + 逐行数量相同 + 两边都有 `materialCode` 时编码相同**，**唯一命中才写**（0 或多个候选一律放弃），**物料 id 不参与比较**（MES 与 ERP 两套 materialId，见 user 偏好）。真机 3 张唯一命中补齐；`MR202612290004` 三行里两行 `deleted=true`、实际只剩 6 件那行，也唯一命中 `SCL202612-011`。**已知限制**：`claimed` 只在单次调用内有效，跨调用同指纹两次回填理论上会各自认领同一张 ERP 单（真机无此形态，登记未修）。

**D5/D9：`LEGACY_NO_LINE_COST` 的语义要收窄**。初版写「只展示，不提供动作」，实测矛盾：`MB202612170004` 被标 LEGACY（ERP 侧取不到行成本），但点「一键补齐」后 `returned_cost_amount` 由 0 纠正为 **16.8243**（= 56.081 / 10 × 3）——**退料纠正不依赖 ERP 行成本**，只按本地 `issued_cost / issue_qty × returned_qty` 重算。前端文案已改成「取不到行成本，但一键补齐仍会按原领料单价纠正退料偏差」。凡「原因标签里写处置动作」的，都要和实际按钮行为对一遍。

**本轮五个踩坑**：
1. **开放平台路径前面还有一层 `/v1`**：`OpenApiController` 类级是 `@RequestMapping("/api/v1/open/v1")`，漏写 `/v1` 得到 `10005 系统内部错误` + 日志 `NoResourceFoundException`，极易误判成「路由没注册」。
2. 测试里造 `wo_order` **必须给 `routing_id`**（非空、无外键，填任意值）。
3. MES 测试桩 `StubErpClient` **必须 override `fetchCosts`**，否则回填先打真实 HTTP，报「未配置 ERP 开放平台凭据」而不是测试自身问题。
4. `viewLine` 返回类型写成 `ErpSubcontractIssueView` 会让 `List.of` 泛型推断编译失败，应为 `ErpSubcontractIssueView.Line`。
5. **台账里看似「三行」的单可能有两行 `deleted=true`**（`MR202612290004`），写断言前先查 `deleted`；`line_no` 全 1、`material_code` 空的脏数据不能当「三行」算指纹。

**另一个前端真 bug（浏览器回归抓到）**：`gapLinesAfter` 后端按 `long` 序列化成字符串 `"0"`，前端写 `data?.gapLinesAfter === 0` 永不成立，台账清零后弹「**仍有 0 行缺口**」这种自相矛盾的 warning。改为 `Number(gapLinesAfter) === 0` → 提示「缺口已清零」。**凡后端 long/BigDecimal 下发、前端做等值判断，一律先 `Number()`**。

**测试**：MES `SubcontractIssueCostTest` **13 例全绿**（N1 单行 / N2 行号全 1 下标对齐 / N3 行数不等 / N4 无行明细 / N5 反查 / N6 幂等 / N7 externalNo 命中 / N8 指纹不符 / N9 已非 0 跳过 / N10 gapReason 三态 / N11 指纹唯一 / N12 同指纹歧义 / N13 外部单号属他人）；ERP `OpenApiSubcontractIssueCostTest` 8 例。反向验证实红三条：改按 `lineNo` 硬配 → N2 红；「唯一命中」改「取第一个」→ N12 红；去掉 `claimed` → N13 红。

**真机验收（2026-12-30）**：缺口 5 行 → 回填 3 张单（`pricedLines=3, gapLinesAfter=2`）→ 回填脏数据单 → 一键补齐纠正退料 1 行 → **台账清零**（`total=0`）；ERP `components[].issuedAmount = 33.6486` 与 `requiredQty 6 × qtyPerUnit 1` 一致；`GET /open/v1/purchase/subcontracts/SC202612-010/issues` 6 张单行成本齐全。e2e `e2e/m124-issue-cost-gap.mjs` 7 断言全绿（含空台账空态与「缺口已清零」提示）。

## 30. M125 完工入库缺材料分项收口（RECEIPT_UNSPLIT → 0）（2026-12-30）

**问题本体**：ERP 的 `RECEIPT_UNSPLIT` 报「12 月 71 笔完工入库里 64 笔没带材料分项，涉及 5,958.85」。根因三条：①完工时材料成本还没回读，`writeOutbox` 故意不传金额并标 `costPending=true`，ERP 按默认价暂估；②事后成本补齐**再也不会自动重估**——`tryAutoRevalue` 的门槛是 `finished_cost_amount != null → skipped`，而暂估恰好把它回填了；③手工入口 `revalue(id)` 的判据却是「金额一致才拒绝」，两处判据不一致就是缺陷本体（**D1**）。

**D1–D6**：判据对齐（金额一致才跳）／ERP 新增只读清单 `GET /open/v1/production/receipt-breakdowns?workOrderNos=`（**scope 用 `inventory:read` 不是 `production:read`**，真机应用没开 production，新开会让已发凭据 403；数据本来就来自 `inv_transaction`）／MES 批量收口 `POST /api/v1/execution/orders/revalue-cost-gaps`／不加表不加迁移／入口放工单页／与 5001-5002 差额分开另立 M126。

**为什么「补分项」必须发一次请求**：ERP `InvCostAdjustService` 在「目标金额一致（SKIPPED）」分支**也会**回填三列，只要 MES 把带分项的重估请求发过去。所以「金额已一致」不等于「无事可做」——这是整个设计最反直觉的一点，也是真机 64 笔长期修不掉的原因。

**实施中修掉的三个「计划与执行不一致」（都由真机抓出来）**：
1. **ERP 没有该工单的入库流水（`10004`）不能算 FAIL**：第一次实跑 2 张报「ERP 成本重估失败：工单 … 没有对应的完工入库流水」。这不是我方算错，是完工事件没送到 ERP——归 FAIL 让人反复重试。`doRevalue` 把 `10004` 映射成 `ErrorCode.ERP_DATA_NOT_FOUND`，批量侧据此归 SKIP 并点名「去看事件投递」。**判据：把 ERP 的业务错误码翻译成我方语义时，先问「这个错该让用户重试还是让用户去查别处」。**
2. **`receiptCount=0` 要在发请求前就拦**：否则 dryRun 计划 2 张、实跑 0 张。
3. **金额比较要用 0.01 容差**（与 ERP `MIN_DIFF` 同口径）：真机 `39.2570` vs MES `39.2567` 差 0.0003，精确比较把「ERP 会判 SKIPPED」的单标成「将重估」。

**判据修正（原设计写错一条）**：原验收写「三列之和 = `cost_amount`」，**实测不成立**——ERP 的工单级重估**从不改 `cost_amount`**（永远停在完工当时的暂估值），它只写 `inv_cost_adjust` 差额单。正确判据是「三列之和 = 成品成本 = `cost_amount` 合计 + Σ 该工单已生效差额 = MES `finished_cost_amount`」。

**测试**：`FinishedCostGapRevalueTest` **11 例全绿**；反向验证实红三条（D1 判据回退 → N7 红；删 `complete()`/`target` 判定 → N4/N5 红；删 `receiptCount=0` 预检 → N10 红）。ERP `OpenApiReceiptBreakdownTest` 7 例。

**真机验收**：新端点对 `WO202612180002` 返回 `unsplitCount=1`；首次预演 18 张里 11 张可重估；实跑 9 成功 / 2 失败（后修成 SKIP）/ 7 跳过，MES 侧缺分项 16 行 → 9 行；ERP `RECEIPT_UNSPLIT` **64 笔 / 5,958.85 → 57 笔 / 5,913.25**（剩余 9 行属「材料成本本来就算不齐」的 5 张工单，按用户拍板如实 SKIP；另 48 笔 `biz_no` 是 `MI*/MR*/COST-BUMP` 等非工单来源的历史流水，不在本端点口径内）。**`wipDiff` 保持 −827.9377 不变**，`wipGl` 与 `wipFlow` 同步下移 139.9388 —— 证明重估走的是正规记账链路、没有单边动账。e2e `e2e/m125-cost-gap.mjs` 10 断言全绿。

**前端一条经验**：dryRun 与实跑两个弹窗态共用一个「重新预演」按钮时，`v-else-if` 链要覆盖「计划态」——否则预演阶段用户看不到「将重估 N 张」，也判断不出「确认执行」为什么置灰。
