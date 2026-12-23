package com.yichen.mes.support;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Set;

/**
 * 集成测试基类：所有 @Test 都跑在真实 PostgreSQL 18 上。
 *
 * <p>与 ERP 仓（yichen-erp）同一套做法，设计与取舍见 ERP 仓 docs/test-db-testcontainers-design.md：
 * <ul>
 *   <li>容器 static 单例，JVM 内所有测试类共用一个库；</li>
 *   <li>数据源由 {@link DynamicPropertySource} 注入，application-test.yml 不再写 datasource；</li>
 *   <li>库结构由 Flyway 迁移创建（与生产同一套脚本），不再有 schema.sql；</li>
 *   <li>每个用例前清业务表（不用 @Transactional 回滚：内层事务会参与外层事务，抛异常时数据不真回滚）。</li>
 * </ul>
 *
 * <p>默认 webEnvironment = RANDOM_PORT：MES 大部分用例走真实 HTTP 调用采集/执行接口。
 * 需要 MockMvc 的类（MOCK 环境）在自己的类上重新声明 @SpringBootTest 即可覆盖。
 *
 * <p>跑测试前需要 Docker Desktop 已启动；镜像 postgres:18-alpine 与生产同版本。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class PostgresIntegrationTest {

    private static final String IMAGE = "postgres:18-alpine";

    /** 保留表：Flyway 历史与平台基础种子（租户 / 角色 / 权限 / admin 账号）。其余表一律每个用例清空。 */
    private static final Set<String> KEEP_TABLES = Set.of(
            "flyway_schema_history",
            "sys_tenant",
            "sys_role",
            "sys_permission",
            "sys_user_role",
            "sys_role_permission",
            "sys_user",
            // M35：停机原因是迁移种子主数据（与 ERP 的 fin_account 同理），清掉就没法验「种子带出 8 条」
            "dev_stop_reason");

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(IMAGE)
            .withDatabaseName("yichen_mes_test")
            .withUsername("yichen")
            .withPassword("yichen")
            // MES 测试的 Spring 上下文种类多（RANDOM_PORT / MOCK / 各种 @Import 桩），
            // 每个上下文一个连接池，默认 100 连接会被打满，这里放开到 300
            .withCommand("postgres", "-c", "max_connections=300");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired
    protected JdbcTemplate jdbc;

    /**
     * 是否在用例之间保留数据。默认 false（每个用例前清业务表）；
     * 需要在 @BeforeAll 里播种、且后续用例依赖同一批数据的类覆盖为 true。
     */
    protected boolean keepDataBetweenTests() {
        return false;
    }

    @BeforeEach
    void cleanBusinessData() {
        if (keepDataBetweenTests()) {
            return;
        }
        // 1. 非 admin 的用户与授权先清（sys_user_role 保留，admin 的角色绑定不能丢）
        jdbc.update("DELETE FROM sys_user_role WHERE user_id NOT IN "
                + "(SELECT id FROM sys_user WHERE username = 'admin')");
        jdbc.update("DELETE FROM sys_user WHERE username <> 'admin'");

        // 2. 其余业务表整表清空
        List<String> tables = jdbc.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename",
                String.class);
        for (String table : tables) {
            if (!KEEP_TABLES.contains(table)) {
                jdbc.execute("TRUNCATE TABLE " + table + " CASCADE");
            }
        }
    }
}
