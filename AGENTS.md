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
- **拆行后 `materialId` 不再唯一，`el-table` 必须给 `:row-key`**：`(物料, 交期)` 拆行后同一物料出现多行，Element Plus 默认按 index 复用，筛选/翻页时会把上一行的数据渲染到下一行。键用 `${materialId}@${earliestDate}`，空交期也要占位（`@` 后面留空），否则多行无交期时又撞在一起
- **落单出来的工单进「有日期供给」靠 `due_time`，不是 `plan_end_time`**：`MrpReleaseServiceImpl` 建单只写 `due_time = 需求日`（未排程，`plan_end_time` 必然空），`queryBuckets` 的取值顺序 `plan_end_time → due_time → 空` 让落单工单自然落到需求日那一档。**别为了「让分档生效」去回填 `plan_end_time`**——那等于假报完工日；排程后 `plan_end_time` 有真值会优先，语义自动从「按需求日」变成「按预计完工日」
- **验收前先确认后端跑的是新 jar**：M24-E 改了 `MrpResult`/`MrpLine`/供给分档，但 18081 上还是上一段的进程，`net-demand` 安静地返回旧结构（少字段、不拆行），看页面会误判「功能没生效」。`lsof -ti:18081` 拿 pid 对 `target/*.jar` 修改时间与进程启动时间，不一致就重打包重启
- **失败/跳过行的 `materialCode` 要保持纯值**：M24-E 首版把需求日拼进 `MrpSkip.materialCode`（`MR-FG-A @ 2026-12-27`）方便前端显示，回归测试立刻断言失败——编码是给机器匹配用的（跨系统按编码对齐），上下文只能进原因文案。凡是想「顺手带上上下文」的字段，先问它会不会被当成键

## 7. 当前进度（2026-12-19，M24-E 完成）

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

- **M24-A 销售订单驱动 MRP 毛需求（无 MES 迁移）**：**MRP 引擎放 MES**——BOM、工艺路线、工单都在 MES，ERP 是进销存 + 财务、没有 BOM 实体，硬在 ERP 建一套 BOM 等于造第二份真值。ERP 侧只补两件：`sales_order_item.delivery_date` / `sales_order.delivery_date`（V36，头级只做冗余、真值在行，改单一律走 service 由 `earliestDelivery` 重算）和 `GET /api/v1/open/v1/sales/open-items`（`SCOPE_sales:read`，只回 `APPROVED` 且 `delivered_qty < quantity` 的行，`from`/`to` 按交期过滤，`pageSize` 上限 200）。MES 侧 `SalesDemandPort`（**ERP 不可用返回 null，空列表 = 确实没需求**，两者混同会让计划员以为订单都交完了）→ 顶层**按物料合并**（数量相加、交期取最早、订单号全留）→ 逐个走 `BomService.explode` → 展开行再按 `materialId` 合并（层级取最浅、路径至多 3 条）→ 分自制件 / 采购件两张清单。**毛需求 ≠ 净需求**：本分段不减库存/在途/在制，页面必须显式写明否则会被照单重复采购。MAKE/BUY 判定与 `explode` 一致（有 ACTIVE BOM = MAKE），无 BOM 的顶层物料按采购处理并在 `notes` 点名（MES 没有 make/buy 主数据字段）。BOM 展开失败（成环等）**整支不进清单**并落 `skipped=BOM_ERROR`，只出成品不出料比报错更糟。设计见 `docs/mrp-sales-demand-design.md`（§8 验收记录）

- **M24-B MRP 净需求抵减（无迁移）**：净需求 = `max(0, 毛需求 − 供给)`，供给三源各自只在自己的适用范围内生效——**现库存**（ERP `inv_stock.quantity` 跨仓跨批汇总，只算非限制状态、**不扣 `locked_qty`**，与库存台账「可用量」同口径）、**采购在途**（ERP `/purchase/in-transit`，**只抵 BUY 行**）、**在制余量**（MES `wo_order` 的 `plan_qty − produced_qty − scrap_qty` 下限 0，**只抵 MAKE 行**且**只算 RELEASED / IN_PROGRESS / ON_HOLD**）。MAKE 不看在途、BUY 不看在制：同一种料的在途与在制不会同时存在，交叉抵减等于把「还没下采购单的料」算成已有。**未知必须留空不能当 0**：`netQty = null` 表达「算不出来」，写成 0 会被读成「库存为零、赶紧采购」，写成毛需求又会被当成「供给全无」。两类未知分开标记（`stockUnknown` 库存未知 → 全部行 null；`inTransitUnknown` 在途未知 → 仅 BUY 行 null）。**供给不分时间桶**（在途接口没有交期、在制也没有承诺日），远期货会抵近期缺口，页面必须显式写「未按时间分桶」并把人工复核交给计划员。ERP 新增 `GET /api/v1/open/v1/inventory/stock-summary?materialIds=`（`SCOPE_inventory:read`，上限 50、超限抛 10001；**只回有台账行的物料**——没返回即结存 0，调用方不能把它读成「查不到」；QC / 冻结量单独透出但不进可用）。MES 端口 `MaterialStockSummaryPort` 的契约与在途**故意不同**：未知返回 `null`、在途未知抛异常（适配器里 `ObjectProvider` 缺省也要返回 null，不能抛）。页面 `/execution/mrp` 加口径切换（**默认净需求**）、「只看缺口」默认开（未知行必须留下）、两类未知的 error alert、统计四项（有缺口 / 已满足 / 未知）、CSV 分毛/净两套表头；菜单与路由标题由「MRP 毛需求」改为「MRP 需求」。设计见 `docs/mrp-net-demand-design.md`（§9 验收记录）

- **M24-C MRP 落单（V37）**：把净需求变成「真实单据」——MAKE 行生成工单（到 `CREATED` 为止，不自动下达）、BUY 行经 M11-C 链路推 ERP 请购单。三条硬口径：① **已计划量也是供给**：`plannedQty` = `wo_order` 里 `CREATED / SCHEDULED` 的计划数量（与在制的 `RELEASED / IN_PROGRESS / ON_HOLD` **状态集互斥，两个字段分开统计**，对标 SAP 计划订单 vs 生产订单），因此「落单后再算净需求」自动归零，**重复点落单只会得到 `10001 没有可落单的净需求`**；② **一物料一单 + 批次留痕**：一次落单生成一个 `MR + yyyyMMdd + 4 位` 批次（`mrp_release` 表），每物料至多一张工单，`sourceType='MRP'`、`sourceOrderNo=<MR 单号>`、`dueTime` = 该物料需求日 23:59:59、`planStart/EndTime` 留空（排程归 APS）；③ **快照只追溯、不参与控制流**：`snapshot_hash` 记录本批需求指纹但**命中也不回放**——回放会让「工单被取消/删除、缺口恢复」后再也落不了单（功能锁死），防重复只靠 `plannedQty` 一道闸。失败边界：未知行（`unknownReason != null`）禁落；已满足行静默略过；缺 BOM/工艺路线/需求日 → `SKIPPED` 并点名（该行 `skipped` 里给原因，批次 `PARTIAL`），**只有一行的数据不全不能让整批失败**；ERP 推送失败则**整批回滚并在独立事务写 `FAILED`**，重试传 `releaseNo` 复用单号与幂等键（`MES-<MR单号>`）并沿用批次 from/to（否则会按新窗口重算成另一批需求）。接口 `POST /execution/mrp/release`、`GET /execution/mrp/releases?limit=`；页面加「已计划」列、「可落单」统计卡、`落单（N）`按钮 + 二次确认（数量为 0 时禁用）、落单结果弹窗（工单表 / 请购单号 / 跳过原因）、落单记录弹窗（最近 10 批 + `FAILED` 行「重试」）。设计见 `docs/mrp-release-design.md`（§11 验收记录）

- **M24-E MRP 按需求日拆行与供给时间分档（无迁移）**：M24-D 的遗留不只是显示问题——`plannedQty` 按物料汇总、需求按交期分布，落单 12-22 的 100 件后该工单会抵减该物料**全部**需求，12-30 的 300 件显示成 200，计划员照 200 补料就缺 100。所以两件事一起做：① 需求按 `(物料, 交期)` 拆行（行键 `LineKey`，BOM 展开出的子件继承**该组**交期）；② 供给按时间分档——按需求日升序逐行消耗供给池，**有日期的供给只抵它之后的需求**，每笔只消耗用掉的部分。核心 `net_i = max(0, demand_i + safety_i − (pool + Σ_{date_j ≤ date_i} dated_j))`，保证不重复抵减、不跨期乐观，且 `Σ净需求 = max(0, Σ需求 + Σ安全 − Σ供给)` 守恒。六项取舍：拆行粒度 `(物料,交期)`；**安全库存只在最早一行加一次**（独立虚拟行会造无来源工单，每行都加会放大 N 倍）；无日期的在制/已计划归 `pool` 抵所有行（当无限远等于让人重复下单）；**在途分档不做**（ERP 接口只回数量汇总，留 M24-F 与交期字段一起改）；批量策略不做；`materialCount` 修正为真正 distinct 物料数并新增 `lineCount`。**落单生成的工单按 `due_time`（= 需求日）进有日期桶**，所以落早期行不会抵减晚期行的净需求——这是本段的核心行为（`queryBuckets` 取值 `plan_end_time → due_time → 空`，排程后自动切换成「按预计完工日」）。`MrpMakeOrder` 增 `dueDate`，同物料两张工单能在落单弹窗里区分。前端：两张表加 `:row-key`（`物料@需求日`，拆行后 materialId 会重复）、需求日列提到物料名称之后、四列改名「可用库存/可用在制/可用已计划/可用在途」、统计卡改行口径、口径提示与 hint 全部重写（原「未按交期分桶 / 交期取最早」已失效）。设计见 `docs/mrp-demand-split-design.md`（§11.1 实现差异、§11.2 验收记录）

- **M24-G 采购提前期偏移与建议下单日（V39）**：MRP 补「最晚什么时候必须下单」——`md_material.lead_time_days`（V39 镜像 ERP `base_material.lead_time_days`，V24），采购件 `建议下单日 = 需求日 − 提前期`，三态 `OVERDUE` / `SOON`（今天 ~ 今天+3，沿用 M12-D 的阈值）/ `NORMAL`。四条硬口径：① **0 = 未维护，不是当天到货**（ERP 字段注释就这么写的），0 / 空 / 负数一律算不出、回 `null`，页面「—」并计入 `leadTimeMissingCount`+黄色提示条——否则功能上线第一天整列「—」会被当成没生效；② **三态只在净需求 > 0 时判定**，已满足行日期照显示但不标色（不买就没有「该动手」的意义，标红会出现「红了一片但都不用管」，统计卡与红行数也对不上）；③ **自制件不给开工日**：APS-2 倒排已输出 `latest_start` / `feasibility`，MRP 再做一次减法必然与它矛盾（APS 考虑产能/并行/日历），ERP 那个 `lead_time_days` 语义就是采购提前期；④ **实时算不落库**，落单仍推 `deliveryDate=需求日`，不改 PR、不加筛选、不在落单时校验。列定义**不用可空**：`MaterialSyncService` 走 `updateById`（跳过 null），ERP 清空提前期时旧值会残留继续算，故 `NOT NULL DEFAULT 0` + 同步 `null → 0`（专门用例锁住）。ERP 零改动（开放物料接口直出实体，字段自动透出）。前端 MRP 采购件表加「提前期」「建议下单日」两列（日期 + 「已过/临近」标签同行，列宽 140 否则标签换行行高不齐）、统计卡「已过下单日（行）」、未维护提示条、口径与 tooltip 说明来源。设计见 `docs/mrp-lead-time-offset-design.md`（§13 验收记录）

- **M24-F 采购在途按交期分档（无 MES 迁移，ERP V38）**：M24-E 把自制件的在制/已计划分到了「无日期池 + 有日期桶」，采购在途当时只能汇总（ERP 的 PO/PR 没有交期字段）。本段两端一起补：ERP 给 `pur_requisition_item` 加 `delivery_date`（V38，手工建单与开放平台推送两入口、转 PO 按行继承）、新增 `GET /api/v1/open/v1/purchase/in-transit/dated`（`物料 × 到货日（含 null=无交期）` 的桶，与汇总接口共用 `loadInTransit`，**`Σ dated.qty` 恒等于汇总值**，上限 500 桶）；MES 按 `MaterialInTransitDatedPort`（**新端口，不改被 `RequirementPlanServiceImpl` 共用的 `MaterialInTransitPort`**）取分档，`SupplyKind` 三态（WIP/PLANNED/TRANSIT）各自带 `Snapshot.datedTransit`，采购件的「有日期在途只抵它之后的需求」。**晚到的量只展示不抵减**：`MrpLine.laterSupplyQty` 汇总「交期晚于本行需求日」的在途，页面单列「后续到货」——不显示会让人以为没买、重复下单；抵减则会用还没到的货掩盖缺口。**降级三级且必须显式**：分档可用 → 正常；分档不可用（抛）→ 回落汇总并 `inTransitDated=false`（页面黄色提示「已回落汇总口径」）；汇总也失败 → `inTransitUnknown=true`、采购件净需求 null。前端 MRP 页加「后续到货」列（非零黄色斜体）+ 口径提示改写（按到货日分档、晚到的只提示不抵减），落单时每行把 `earliestDate` 作为 `deliveryDate` 推给 ERP。设计见 `docs/mrp-dated-intransit-design.md`（§13 验收记录）

- **M24-D MRP 安全库存与时间围栏（V38）**：两条口径一起补——① **安全库存并入需求侧**：`净需求 = max(0, 毛需求 + 安全库存 − 供给)`，不是「可用量 = 库存 − 安全库存」（数学等价但页面无法核对，还会让人以为库存被改小）。真值在 ERP `base_material.safety_stock`（V37，`NOT NULL DEFAULT 0`），MES 走既有物料增量同步落镜像 `md_material.safety_stock`（**两仓 `ErpMaterialDto` 同名同字段**），所以页面读的是上次同步的快照，提示条要说明来源；对 MAKE / BUY 都生效、**只加一次**，`supplyQty` 明确不含它（防重复扣）；**不设 `safetyStockUnknown`**——物料没同步过来时 BOM 都展不开，轮不到算这一项，加标志只会让前端多一个分支。② **时间围栏只作用于落单入口**：`净需求` 是事实（缺多少就是多少），`围栏` 是决策（什么时候动手），把围栏写进净需求公式会让远期缺口显示成 0，人反而漏单。请求 `fenceDays`（0 = 不限，默认 0 保证向后兼容），判定「需求日 ≤ 今天 + N 且落在 from/to 窗口」，围栏外行 `reasonCode=FENCED` 跳过、批次 `PARTIAL`；**全部被挡时 `10001` 文案带「N 行在时间围栏外」且不写 `mrp_release`**（真的没缺口与「有缺口被挡住」必须能区分）。围栏值落 `mrp_release.fence_days`，**重试不带参数则沿用**（否则同一幂等键前后落出不同的行，ERP 侧追溯断裂）；失败批次在 `markFailed` 里也要带上围栏。`GET /mrp/net-demand` 接收 `fenceDays` 但**只算 `fencedCount`**、不影响任何数量；`releaseableCount` 改为「有缺口 + 供给已知 + 在围栏内」，与落单按钮的实际结果一致。前端：围栏输入（0–365，进 URL query）、安全库存列（0 显示 `—`）、统计卡「围栏外」、落单确认文案带围栏终点与围栏外行数、结果弹窗按 `reasonCode` 配色（FENCED warning / 其余 danger）、落单记录加「围栏」列。设计见 `docs/mrp-safety-stock-fence-design.md`（§11.1 验收记录）

- **M23-APS3C 车间资源池（V36）**：`base_operation.workshop_id`（可空，空 = 不限车间，保持旧行为）。**工序可绑车间**，指定车间的工序**只在本车间内挑工位**，本车间没有类型匹配的可用工位时**不排（`UNSCHEDULED`）且不跨车间兜底**——兜底等于伪造现场做不到的计划。工位归属哪个车间**不新增列**，由 `station.line_id → base_production_line.workshop_id` 推导（避免双份真值）；派生关系算不出时按「不限」处理。三条硬口径：① 首选工位与车间冲突时**以车间为准**（车间是物理约束，首选只是偏好）；② 先按车间筛候选、再按每台工位并行度折算（与 3B 正交，不重复折算）；③ 改车间只影响之后的排程，已 `APPLIED` 的方案不回算。未排原因的文案优先用排程服务自己拼的 `blockedNotes`（`工序「X」未排程：车间「Y」内没有类型为 T 的可用工位`），调度器的通用「无可用工位」只作兜底。`PUT /base/operations/{id}` 传不存在的车间抛 `10001 车间不存在：X`，传 `null` 走显式 `lambdaUpdate().set(workshopId, null)`（`updateById` 跳 null，否则清不掉）。前端工序页加「车间」列（空显示「不限」）+ 表单「归属车间」下拉（clearable，占位「空 = 不限，全厂按类型挑工位」），`CrudList` 的 select 字段新增 `clearable` / `placeholder` 配置位；排程页脚注补「不跨车间兜底」。设计见 `docs/aps-workshop-pool-design.md`（§8 验收记录）

**测试**：58 个测试类、409 个用例（真实 PostgreSQL 18 全量跑通，0 失败 0 跳过；以 surefire 实跑数计，不用注解数估）——**粗能力 20（M26：算法 9 + 流程 11）**、**MRP 预测与独立需求 19（M25：流程 12 + 冲销算法 7）**、**MRP 提前期偏移与建议下单日 9（M24-G）**、**MRP 在途按交期分档 11（M24-F）**、**MRP 需求拆行与供给分档 11（M24-E）**、**MRP 安全库存与围栏 9（M24-D）**、**MRP 落单流程 10（M24-C）**、**MRP 净需求流程 8（M24-B）**、**MRP 毛需求流程 8（M24-A）**、**车间资源池流程 8（M23-APS3C）**、**工位并行产能算法 8（M23-APS3B）**、**工位并行产能流程 6（M23-APS3B）**、产能负荷算法 7（M23-APS3A）、产能负荷流程 9（M23-APS3A）、倒排算法 10（M23-APS2）、倒排流程 11（M23-APS2）、排程算法 10（M23-APS1）、排程流程 15（M23-APS1，含 APS-3B 的接管 2）、制造费用 5（M22-C-2）、人工成本 6（M22-C-1）、产成品成本重估 3（M22-B）、产成品材料成本 4（M22-A）、倒冲净额 6、净需求推送 10（含 M12-A 进度合并/降级 2）、净需求汇总 11（含 M12-B 扣在途/在途未知 2）、多级 BOM 展开 8、BOM 投入工序倒冲 6、采集信号 11（含状态区间 3）、设备 OEE 6、采集认证 5、报表计算 12、领料发料 11（含红冲 3）、HTTP 端到端 8、Outbox 投递 9（含红冲投递 1、M17 生产日期透传 1）、物料同步 8（含 M24-G 提前期 1）、制造 BOM 7、Outbox 运维 5、报表接口 5、倒冲 5、领料建议 4、退料 5、质量流程 5、完工质检载荷 6（含 M17 生产日期 1）、倒冲差异补领 5、退料原因 4（M19）、生产报废 6（M20）、用料成本 5（M21-B）、齐套校验 4、Demo 4、签名 3、工单流程 3、追溯流程 3、用料差异 3、M1 集成 2、冒烟 2。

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

**模块状态**：`yichen-mes-collector` 已完成一期（信号采集 → 自动报工、设备停机事件），后续可加 PLC/OPC-UA 协议适配与独立进程部署。`yichen-mes-openapi` 已完成完工入库 + 领料出库 + 质检判定放行三条回写链路。

**下一步（按顺序）：**
1. 采集二期：PLC/OPC-UA 协议适配、设备实时 OEE（用真实运行/停机时间替换报表里的近似口径）
2. 倒冲"多扣"负差异（实际耗用 < 标准）的成本回冲（**ERP 侧 M21-C-2 已判定不做**：成本差异统一由成本重估与 5001 净额口径覆盖，这条要么取消、要么改成「只记差异不冲成本」，动手前先与 ERP 口径对一次）
3. ~~质检库存维度~~（ERP M14 已完成，V28；放行已由 M15 自动完成，无需人工开转移单）
4. APS-3 余下分段（见 `docs/aps-scheduling-design.md` §7）：**3A 产能负荷图、3B 工位并行产能、3C 车间资源池已完成**；3D 插单增量重排暂缓（用户已决定不做）
5. MRP 后续分段（见 `docs/mrp-sales-demand-design.md` §7、`docs/mrp-net-demand-design.md`、`docs/mrp-release-design.md`）：**M24-A 毛需求、M24-B 净需求抵减、M24-C 落单、M24-D 安全库存与时间围栏、M24-E 按需求日拆行与供给分档、M24-F 在途按交期分档、M24-G 提前期偏移、M25 预测与独立需求、M26 RCCP 粗能力已完成**；下一候选：RCCP 覆盖采购件/外协的占位产能、按具体工位分摊未排程需求（两者在 M26 §9 明确不做，等产能精度要求真提上来）
6. （M13-D 候选，已决定暂缓）与 ERP 合并部署：共享 network + 顶层 `deploy-all.sh` + 开放平台应用种子，见 `docs/deploy-design.md` §8

**验收标准**：`mvn test` 通过（444 tests）；`npm run build` 通过；启动后 `/api/v1/health` 返回 `UP`。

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
105. **Testcontainers 全量跑要「清容器 + 分批」**：同一批 50 个类连跑时 `postgres:18-alpine` 会在 initdb 阶段 `exit code 1`（`Wait strategy failed`），静态初始化抛 `ExceptionInInitializerError`，后面所有类 0.002s 连锁失败——看起来像 88 个用例回归，实际零业务断言失败。稳妥做法：每批 6–12 个类、**每批开始前 `docker rm -f` 只清 `label=org.testcontainers=true` + `ancestor=postgres:18-alpine` 的容器**（别人的 `postgres:16-alpine` 与 ryuk 不碰），失败的批次单独重跑即可定位真实失败
