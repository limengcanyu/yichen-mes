# M13-B 测试底座迁移：H2 内存库 → 真实 PostgreSQL（Testcontainers）

## 1. 背景

MES 仓 173 个 `@Test` 原先全部跑 H2 内存库（`jdbc:h2:mem:mes;MODE=PostgreSQL`），库结构靠手写 `schema.sql`（39 张表）与 Flyway 迁移两份维护。代价已经在 AGENTS.md 里记了多条：

- 新增迁移忘了同步 `schema.sql`，测试就 `Column "DOC_NO" not found`；
- H2 不支持部分唯一索引，测试建普通索引、唯一性靠代码保证，与真库行为不一致；
- `AND (:equipmentId IS NULL OR col = :equipmentId)` 这类写法 H2 能跑、PG 报 `could not determine data type of parameter`——**只在真机暴露，H2 测试永远绿**；
- 测试共用同一个 H2 库，夹具编号必须独占号段，撞号就在全量跑时才炸。

ERP 仓已先完成同一件事（M13-A，见 `yichen-erp/docs/test-db-testcontainers-design.md`），MES 沿用它。

## 2. 方案

与 ERP 同构，差异点只有三处：

| 项 | ERP | MES |
|----|-----|-----|
| 库名 | `yichen_test` | `yichen_mes_test` |
| 基类 | `com.yichen.support.PostgresIntegrationTest` | `com.yichen.mes.support.PostgresIntegrationTest` |
| 默认 webEnvironment | MOCK | **RANDOM_PORT**（多数用例走真实 HTTP 打采集/执行接口） |

要点：

1. 容器 `postgres:18-alpine`，static 单例，JVM 内共用一个库；`@DynamicPropertySource` 注入数据源，`application-test.yml` 不再写 datasource，`flyway.enabled: true`，删除 `schema.sql`。
2. `@BeforeEach` 清业务表：查 `pg_tables`，保留 `flyway_schema_history`、`sys_tenant`、`sys_role`、`sys_permission`、`sys_user(_role)`、`sys_role_permission`，其余 `TRUNCATE CASCADE`；非 admin 用户先删授权再删用户。
3. 需要 MockMvc 的类（`HttpE2ETest` / `ReportApiTest` / `RequirementPushTest`）在自己的类上重新声明 `@SpringBootTest`（MOCK），覆盖基类的 RANDOM_PORT。
4. 依赖 `@BeforeAll` 播一次种、后续用例共享同一批数据的类（`DemoDataIntegrationTest`、`ReportApiTest`），覆盖 `keepDataBetweenTests()` 返回 `true` 关掉清表；它们各自用独立租户（88 / 89），与其它用例的 tenant=1 数据天然隔离。
5. 连接数：MES 的 Spring 上下文种类多（RANDOM_PORT / MOCK / 各种 `@Import` 桩），每个上下文一个连接池，默认 `max_connections=100` 会被打满（`FATAL: sorry, too many clients already`）。对策两头收：容器启动参数 `-c max_connections=300`，测试 Hikari `maximum-pool-size: 3`。

## 3. 版本坑（同 ERP）

Spring Boot 3.2.5 的 BOM 通过**嵌套 import** `testcontainers-bom:1.19.7` 管理版本，覆盖 `testcontainers.version` 属性无效；1.19.7 的 docker-java 发低版本 API，本机 Docker Desktop（Engine 29，MinAPIVersion 1.40）对 `GET /info` 直接 400，表现为 `Could not find a valid Docker environment`。

解决：根 pom `dependencyManagement` 里把 `testcontainers-bom:1.21.4` **排在 `spring-boot-dependencies` 之前**导入。

## 4. 验收

- `mvn clean package`：**173 tests 全绿**，Flyway 25 个迁移在干净库上完整跑通；
- `docker ps` 可见 `label=org.testcontainers=true` 的 `postgres:18-alpine`，跑完按约定清理，用户自己的 `yichen-mes-postgres` / `yc-redis` 一个未动；
- 删除 `schema.sql` 后全绿，证明没有隐式依赖。

## 5. 运行前提

跑测试前 Docker Desktop 必须已启动；镜像 `postgres:18-alpine` 与生产同版本。残留容器清理：

```bash
docker rm -f $(docker ps -a --filter "label=org.testcontainers=true" --format "{{.ID}}")
```
