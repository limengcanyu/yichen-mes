package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.service.MaterialService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpSignatures;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.masterdata.MaterialSyncResult;
import com.yichen.mes.openapi.masterdata.MaterialSyncService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M7-C 物料缓存同步：用本地 HTTP 桩模拟 ERP 读接口，验证
 * GET 签名、增量水位、分页合并、幂等 upsert 与开关跳过。
 *
 * 定时同步初始延迟设成 1 小时，避免后台线程抢在断言前写入数据。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialSyncTest extends PostgresIntegrationTest {

    private static final String SECRET = "mes-test-secret-material-0123456789";
    private static final String MATERIALS_PATH = "/api/v1/open/v1/base/materials";

    private static final HttpServer STUB;
    private static final int PORT;

    /** 按 pageNum 返回不同响应：key=页码，value=响应体；缺省用 DEFAULT_BODY */
    private static final Map<String, String> PAGE_BODIES = new ConcurrentHashMap<>();
    private static final AtomicReference<String> DEFAULT_BODY = new AtomicReference<>("{}");
    private static final AtomicReference<String> CAPTURED_PATH = new AtomicReference<>();
    private static final AtomicReference<String> CAPTURED_QUERY = new AtomicReference<>();
    private static final Map<String, String> CAPTURED_HEADERS = new ConcurrentHashMap<>();
    private static final AtomicInteger CALLS = new AtomicInteger();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            PORT = STUB.getAddress().getPort();
            STUB.createContext("/", MaterialSyncTest::handleStub);
            STUB.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动 ERP 桩服务", e);
        }
    }

    private static void handleStub(HttpExchange exchange) throws IOException {
        CAPTURED_PATH.set(exchange.getRequestURI().getPath());
        CAPTURED_QUERY.set(exchange.getRequestURI().getRawQuery() == null ? "" : exchange.getRequestURI().getRawQuery());
        CAPTURED_HEADERS.clear();
        exchange.getRequestHeaders().forEach((k, v) -> CAPTURED_HEADERS.put(k.toLowerCase(), v.get(0)));
        CALLS.incrementAndGet();
        String pageNum = "1";
        for (String pair : CAPTURED_QUERY.get().split("&")) {
            if (pair.startsWith("pageNum=")) {
                pageNum = pair.substring("pageNum=".length());
            }
        }
        String body = PAGE_BODIES.getOrDefault(pageNum, DEFAULT_BODY.get());
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(200, out.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(out);
        }
    }

    @DynamicPropertySource
    static void erpProperties(DynamicPropertyRegistry registry) {
        registry.add("yichen.mes.erp.enabled", () -> true);
        registry.add("yichen.mes.erp.base-url", () -> "http://127.0.0.1:" + PORT);
        registry.add("yichen.mes.erp.app-key", () -> "mes-test-app");
        registry.add("yichen.mes.erp.app-secret", () -> SECRET);
        registry.add("yichen.mes.erp.sync-tenant-id", () -> 1L);
        registry.add("yichen.mes.erp.material-sync-enabled", () -> true);
        registry.add("yichen.mes.erp.material-sync-interval-ms", () -> 3_600_000L);
        registry.add("yichen.mes.erp.material-sync-initial-delay-ms", () -> 3_600_000L);
        registry.add("yichen.mes.erp.dispatch-interval-ms", () -> 3_600_000L);
        registry.add("yichen.mes.erp.dispatch-initial-delay-ms", () -> 3_600_000L);
    }

    @Autowired private MaterialSyncService syncService;
    @Autowired private MaterialMapper materialMapper;
    @Autowired private ErpIntegrationProperties properties;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MaterialService materialService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        // 整个测试套件共享同一个 H2 内存库，先清空物料缓存保证用例独立。
        // 这里用物理删除：逻辑删除会把已删行重复置为 deleted=true，撞上测试库的唯一索引。
        jdbcTemplate.execute("DELETE FROM md_material");
        PAGE_BODIES.clear();
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":[],\"total\":0,"
                + "\"pageNum\":1,\"pageSize\":200}}");
        CAPTURED_PATH.set(null);
        CAPTURED_QUERY.set(null);
        CAPTURED_HEADERS.clear();
        CALLS.set(0);
        properties.setMaterialSyncEnabled(true);
    }

    @AfterAll
    void stopStub() {
        STUB.stop(0);
        TenantContext.clear();
    }

    @Test
    @DisplayName("首次全量同步：GET 签名正确、字段落库、水位取 ERP 更新时间")
    void fullSync() {
        // ERP 实际把 Long 序列化成字符串，这里用字符串 id/total 模拟真实响应
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"2132780654155288577\",\"code\":\"MES-E2E-001\",\"name\":\"测试原料\","
                + "\"category\":\"RAW\",\"unit\":\"KG\",\"spec\":\"25kg/袋\","
                + "\"purchasePrice\":10.5,\"salePrice\":12,\"updatedTime\":\"2026-12-15T10:00:00\",\"deleted\":false},"
                + "{\"id\":\"2132780654155288578\",\"code\":\"MES-E2E-002\",\"name\":\"测试成品\","
                + "\"category\":\"FIN\",\"unit\":\"PCS\",\"spec\":\"标准\","
                + "\"purchasePrice\":0,\"salePrice\":99.9,\"updatedTime\":\"2026-12-15T11:00:00\",\"deleted\":false}"
                + "],\"total\":\"2\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");

        MaterialSyncResult result = syncService.syncOnce();

        assertFalse(result.isSkipped(), "ERP 已启用，不应跳过");
        assertEquals(2, result.getFetched());
        assertEquals(2, result.getInserted());
        assertEquals(0, result.getUpdated());
        assertEquals("2026-12-15T11:00:00", result.getWatermark(), "水位应取最大 erp_updated_time");

        assertEquals(MATERIALS_PATH, CAPTURED_PATH.get());
        assertEquals("mes-test-app", CAPTURED_HEADERS.get("x-app-key"));
        String ts = CAPTURED_HEADERS.get("x-timestamp");
        String nonce = CAPTURED_HEADERS.get("x-nonce");
        String expected = ErpSignatures.sign(SECRET, "GET", MATERIALS_PATH, CAPTURED_QUERY.get(),
                ts, nonce, new byte[0]);
        assertEquals(expected, CAPTURED_HEADERS.get("x-signature"), "GET 签名必须与 ERP 校验算法一致");
        assertFalse(CAPTURED_QUERY.get().contains("updatedTimeAfter"), "首次全量不该带增量水位");

        List<Material> all = selectAll();
        assertEquals(2, all.size());
        Material first = all.stream().filter(m -> "MES-E2E-001".equals(m.getCode())).findFirst().orElseThrow();
        assertEquals(2132780654155288577L, first.getErpMaterialId());
        assertEquals("测试原料", first.getName());
        assertEquals("25kg/袋", first.getSpec());
        assertEquals(0, first.getPurchasePrice().compareTo(new java.math.BigDecimal("10.5")));
        assertNotNull(first.getSyncTime());
    }

    @Test
    @DisplayName("增量同步：请求携带水位，已有物料被更新而不是重复插入")
    void incrementalSync() {
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"2132780654155288577\",\"code\":\"MES-E2E-001\",\"name\":\"改名后的原料\","
                + "\"category\":\"RAW\",\"unit\":\"KG\",\"spec\":\"25kg/袋\","
                + "\"purchasePrice\":10.5,\"salePrice\":12,\"updatedTime\":\"2026-12-15T10:00:00\",\"deleted\":false}"
                + "],\"total\":\"1\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");
        syncService.syncOnce();

        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"2132780654155288577\",\"code\":\"MES-E2E-001\",\"name\":\"再改一次\","
                + "\"category\":\"RAW\",\"unit\":\"KG\",\"spec\":\"25kg/袋\","
                + "\"purchasePrice\":11,\"salePrice\":12,\"updatedTime\":\"2026-12-15T12:30:00\",\"deleted\":false}"
                + "],\"total\":\"1\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");

        MaterialSyncResult second = syncService.syncOnce();

        assertEquals(1, second.getFetched());
        assertEquals(0, second.getInserted());
        assertEquals(1, second.getUpdated());
        assertTrue(CAPTURED_QUERY.get().contains("updatedTimeAfter=2026-12-15T10%3A00%3A00"),
                "增量请求必须带上一次的水位，实际：" + CAPTURED_QUERY.get());

        List<Material> all = selectAll();
        assertEquals(1, all.size(), "同一 ERP 物料只能有一条缓存");
        assertEquals("再改一次", all.get(0).getName());
        assertEquals(0, all.get(0).getPurchasePrice().compareTo(new java.math.BigDecimal("11")));
    }

    @Test
    @DisplayName("分页合并：单页拉满 200 条后继续翻页，直到凑满 total")
    void pagedSync() {
        // 单页 200 条才是"未拉完"的信号，所以第一页必须真的给满 200 条
        StringBuilder page1 = new StringBuilder();
        for (int i = 1; i <= 200; i++) {
            if (i > 1) page1.append(',');
            page1.append("{\"id\":\"").append(8000 + i).append("\",\"code\":\"M-").append(i)
                    .append("\",\"name\":\"料").append(i).append("\",\"unit\":\"KG\",")
                    .append("\"updatedTime\":\"2026-12-01T08:00:00\",\"deleted\":false}");
        }
        String body1 = "{\"code\":0,\"message\":\"success\",\"data\":{\"records\":[" + page1
                + "],\"total\":\"201\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}";
        String body2 = "{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"9003\",\"code\":\"M-201\",\"name\":\"料201\",\"unit\":\"KG\","
                + "\"updatedTime\":\"2026-12-01T08:20:00\",\"deleted\":false}"
                + "],\"total\":\"201\",\"pageNum\":\"2\",\"pageSize\":\"200\"}}";
        PAGE_BODIES.put("1", body1);
        PAGE_BODIES.put("2", body2);
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":[],\"total\":0,"
                + "\"pageNum\":3,\"pageSize\":200}}");

        MaterialSyncResult result = syncService.syncOnce();

        assertEquals(201, result.getFetched(), "两页合并应为 201 条");
        assertEquals(201, result.getInserted());
        assertEquals(201, selectAll().size());
        assertTrue(CALLS.get() >= 2, "应至少请求两次");
    }

    @Test
    @DisplayName("物料同步关闭时直接跳过，不发任何请求")
    void skippedWhenDisabled() {
        properties.setMaterialSyncEnabled(false);

        MaterialSyncResult result = syncService.syncOnce();

        assertTrue(result.isSkipped());
        assertNotNull(result.getMessage());
        assertEquals(0, CALLS.get(), "跳过时不该访问 ERP");
    }

    @Test
    @DisplayName("重复同步幂等：条数不变，第二次全部走更新")
    void idempotent() {
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"9101\",\"code\":\"M-101\",\"name\":\"甲\",\"unit\":\"KG\","
                + "\"updatedTime\":\"2026-12-02T09:00:00\",\"deleted\":false},"
                + "{\"id\":\"9102\",\"code\":\"M-102\",\"name\":\"乙\",\"unit\":\"PCS\","
                + "\"updatedTime\":\"2026-12-02T09:05:00\",\"deleted\":false}"
                + "],\"total\":\"2\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");

        assertAll(
                () -> assertEquals(2, syncService.syncOnce().getInserted()),
                () -> assertEquals(2, syncService.syncOnce().getUpdated()),
                () -> assertEquals(2, selectAll().size())
        );
    }

    @Test
    @DisplayName("ERP 逻辑删除的物料：本地缓存同步删除")
    void removedMaterial() {
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"9201\",\"code\":\"M-201\",\"name\":\"待删除\",\"unit\":\"KG\","
                + "\"updatedTime\":\"2026-12-03T09:00:00\",\"deleted\":false}"
                + "],\"total\":\"1\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");
        syncService.syncOnce();
        assertEquals(1, selectAll().size());

        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"9201\",\"code\":\"M-201\",\"name\":\"待删除\",\"unit\":\"KG\","
                + "\"updatedTime\":\"2026-12-03T10:00:00\",\"deleted\":true}"
                + "],\"total\":\"1\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");
        MaterialSyncResult result = syncService.syncOnce();

        assertEquals(1, result.getRemoved());
        assertEquals(0, selectAll().size(), "ERP 删除后本地缓存不应再出现");
    }

    @Test
    @DisplayName("关键字搜索不区分大小写：小写编码也能命中")
    void searchIgnoreCase() {
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"9301\",\"code\":\"MES-E2E-001\",\"name\":\"成品\",\"unit\":\"PCS\","
                + "\"updatedTime\":\"2026-12-04T09:00:00\",\"deleted\":false}"
                + "],\"total\":\"1\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");
        syncService.syncOnce();

        assertEquals(1, materialService.search("mes-e2e", 1, 20).getRecords().size(),
                "小写关键字应命中大写编码");
        assertEquals(0, materialService.search("不存在的料", 1, 20).getRecords().size());
    }

    @Test
    @DisplayName("采购提前期同步（M24-G）：原值落库，ERP 回 null 时归 0 而不是保留旧值")
    void leadTimeDaysSync() {
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"9401\",\"code\":\"M-401\",\"name\":\"有提前期\",\"unit\":\"KG\","
                + "\"leadTimeDays\":7,\"updatedTime\":\"2026-12-05T09:00:00\",\"deleted\":false},"
                + "{\"id\":\"9402\",\"code\":\"M-402\",\"name\":\"无提前期\",\"unit\":\"KG\","
                + "\"updatedTime\":\"2026-12-05T09:00:00\",\"deleted\":false}"
                + "],\"total\":\"2\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");
        syncService.syncOnce();

        assertEquals(7, materialByCode("M-401").getLeadTimeDays());
        assertEquals(0, materialByCode("M-402").getLeadTimeDays(), "字段缺省 → 0（列 NOT NULL 默认 0）");

        // ERP 把提前期清空：JSON 里给 null，旧值 7 必须被覆盖成 0
        DEFAULT_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"records\":["
                + "{\"id\":\"9401\",\"code\":\"M-401\",\"name\":\"有提前期\",\"unit\":\"KG\","
                + "\"leadTimeDays\":null,\"updatedTime\":\"2026-12-05T10:00:00\",\"deleted\":false}"
                + "],\"total\":\"1\",\"pageNum\":\"1\",\"pageSize\":\"200\"}}");
        syncService.syncOnce();

        assertEquals(0, materialByCode("M-401").getLeadTimeDays(),
                "updateById 跳过 null，清空必须在 copy 里归 0，否则 MRP 会按已下线的旧提前期算建议日");
    }

    private Material materialByCode(String code) {
        return selectAll().stream().filter(m -> code.equals(m.getCode())).findFirst().orElseThrow();
    }

    private List<Material> selectAll() {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            return materialMapper.selectList(new LambdaQueryWrapper<Material>().eq(Material::getTenantId, 1L));
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }
}
