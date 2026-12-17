package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpSignatures;
import com.yichen.mes.openapi.outbox.OutboxDispatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M7 Outbox 投递闭环：用本地 HTTP 桩模拟 ERP 开放接口，验证
 * 签名头、请求体映射、SENT/FAILED/DEAD 状态流转与不可恢复错误不重试。
 *
 * 定时任务初始延迟设成 1 小时，避免后台线程抢在断言前消费事件（保证用例确定性）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxDispatchTest extends PostgresIntegrationTest {

    private static final String SECRET = "mes-test-secret-0123456789abcdef";
    private static final String INBOUND_PATH = "/api/v1/open/v1/inventory/inbound";
    private static final String OUTBOUND_PATH = "/api/v1/open/v1/inventory/outbound";
    private static final String ERROR_BODY = "{\"code\":500,\"message\":\"ERP 暂时不可用\"}";

    private static final HttpServer STUB;
    private static final int PORT;
    private static final AtomicReference<Integer> STUB_STATUS = new AtomicReference<>(200);
    private static final AtomicReference<String> STUB_BODY = new AtomicReference<>("{}");
    private static final AtomicReference<String> CAPTURED_PATH = new AtomicReference<>();
    private static final AtomicReference<byte[]> CAPTURED_BODY = new AtomicReference<>();
    private static final Map<String, String> CAPTURED_HEADERS = new ConcurrentHashMap<>();
    private static final List<String> REQUEST_LOG = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicInteger CALLS = new AtomicInteger();
    /** 第 N 次调用强制返回 500（0 表示不注入故障） */
    private static final AtomicInteger FAIL_ON_CALL = new AtomicInteger();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            PORT = STUB.getAddress().getPort();
            STUB.createContext("/", OutboxDispatchTest::handleStub);
            STUB.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动 ERP 桩服务", e);
        }
    }

    private static void handleStub(HttpExchange exchange) throws IOException {
        CAPTURED_PATH.set(exchange.getRequestURI().getPath());
        CAPTURED_HEADERS.clear();
        exchange.getRequestHeaders().forEach((k, v) -> CAPTURED_HEADERS.put(k.toLowerCase(), v.get(0)));
        try (InputStream in = exchange.getRequestBody()) {
            CAPTURED_BODY.set(in.readAllBytes());
        }
        String body = STUB_BODY.get();
        int status = STUB_STATUS.get();
        int call = CALLS.incrementAndGet();
        if (FAIL_ON_CALL.get() > 0 && call == FAIL_ON_CALL.get()) {
            status = 500;
            body = ERROR_BODY;
        }
        REQUEST_LOG.add(new String(CAPTURED_BODY.get(), StandardCharsets.UTF_8));
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, out.length);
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
        registry.add("yichen.mes.erp.default-warehouse-id", () -> 9001L);
        registry.add("yichen.mes.erp.default-issue-warehouse-id", () -> 9002L);
        registry.add("yichen.mes.erp.default-inbound-price", () -> "12.5");
        registry.add("yichen.mes.erp.max-retry", () -> 5);
        registry.add("yichen.mes.erp.retry-backoff-ms", () -> 60000L);
        registry.add("yichen.mes.erp.dispatch-interval-ms", () -> 3_600_000L);
        registry.add("yichen.mes.erp.dispatch-initial-delay-ms", () -> 3_600_000L);
    }

    @Autowired private OutboxDispatcher dispatcher;
    @Autowired private OutboxEventMapper outboxMapper;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        // 同一 H2 内存库被整个测试套件共享，其他用例的完工事件也落在 sys_outbox，
        // 会混进本轮投递（dispatchOnce 返回多条）。这里先清空，保证用例独立。
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            outboxMapper.delete(new LambdaQueryWrapper<>());
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
        STUB_STATUS.set(200);
        STUB_BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"bizNo\":\"MI20261215-001\","
                + "\"materialId\":5001,\"warehouseId\":9001,\"quantity\":10,\"balanceQty\":110,"
                + "\"idempotent\":false}}");
        CAPTURED_PATH.set(null);
        CAPTURED_BODY.set(null);
        CAPTURED_HEADERS.clear();
        REQUEST_LOG.clear();
        CALLS.set(0);
        FAIL_ON_CALL.set(0);
    }

    @AfterAll
    void stopStub() {
        STUB.stop(0);
        TenantContext.clear();
    }

    @Test
    @DisplayName("完工事件投递成功：签名正确、字段映射正确、状态置 SENT")
    void dispatchSuccess() throws Exception {
        OutboxEvent event = insertEvent("WO_COMPLETED", "WO20261215001", "10");

        int sent = dispatcher.dispatchOnce();

        assertEquals(1, sent);
        assertEquals(INBOUND_PATH, CAPTURED_PATH.get(), "应调用 ERP 完工入库路径");
        assertEquals("mes-test-app", CAPTURED_HEADERS.get("x-app-key"));

        // 用桩收到的请求头与原始 body 重算签名，验证客户端签名与 ERP 校验算法一致
        String ts = CAPTURED_HEADERS.get("x-timestamp");
        String nonce = CAPTURED_HEADERS.get("x-nonce");
        String expected = ErpSignatures.sign(SECRET, "POST", INBOUND_PATH, "", ts, nonce, CAPTURED_BODY.get());
        assertEquals(expected, CAPTURED_HEADERS.get("x-signature"));
        assertTrue(ts.matches("\\d{13}"), "时间戳必须是毫秒");

        JsonNode body = objectMapper.readTree(CAPTURED_BODY.get());
        assertEquals("WO:WO20261215001:FIN", body.path("idempotencyKey").asText());
        assertEquals(5001L, body.path("materialId").asLong());
        assertEquals(9001L, body.path("warehouseId").asLong());
        assertEquals(0, body.path("quantity").decimalValue().compareTo(new java.math.BigDecimal("10")));
        assertEquals(0, body.path("price").decimalValue().compareTo(new java.math.BigDecimal("12.5")));
        assertEquals("WO20261215001", body.path("externalNo").asText());

        TenantContext.setTenantId(1L);
        OutboxEvent reloaded = outboxMapper.selectById(event.getId());
        assertEquals("SENT", reloaded.getSendStatus());
        assertNotNull(reloaded.getSentAt());
        assertEquals(0, reloaded.getRetryCount().intValue());
        assertTrue(reloaded.getLastError().contains("MI20261215-001"), "成功记录应留 ERP 单号便于追溯");
    }

    @Test
    @DisplayName("ERP 5xx：状态 FAILED，重试次数累加并设置退避时间")
    void dispatchRetryableFailure() {
        STUB_STATUS.set(500);
        STUB_BODY.set("{\"code\":500,\"message\":\"ERP 暂时不可用\"}");
        OutboxEvent event = insertEvent("WO_COMPLETED", "WO20261215002", "3");

        int sent = dispatcher.dispatchOnce();

        assertEquals(0, sent);
        TenantContext.setTenantId(1L);
        OutboxEvent reloaded = outboxMapper.selectById(event.getId());
        assertEquals("FAILED", reloaded.getSendStatus());
        assertEquals(1, reloaded.getRetryCount().intValue());
        assertTrue(reloaded.getLastError().contains("ERP 暂时不可用"));
        assertNotNull(reloaded.getNextRetryAt());
        assertTrue(reloaded.getNextRetryAt().isAfter(LocalDateTime.now()), "退避时间应在未来");
    }

    @Test
    @DisplayName("幂等冲突 40001 属不可恢复错误：首次即 DEAD，不再重试")
    void dispatchNonRetryableFailure() {
        STUB_STATUS.set(400);
        STUB_BODY.set("{\"code\":40001,\"message\":\"幂等键已用于不同的请求内容\"}");
        OutboxEvent event = insertEvent("WO_COMPLETED", "WO20261215003", "5");

        dispatcher.dispatchOnce();

        TenantContext.setTenantId(1L);
        OutboxEvent reloaded = outboxMapper.selectById(event.getId());
        assertEquals("DEAD", reloaded.getSendStatus(), "lastError=" + reloaded.getLastError() + ", retry=" + reloaded.getRetryCount());
        assertEquals(1, reloaded.getRetryCount().intValue());
        assertNull(reloaded.getNextRetryAt());
        assertTrue(reloaded.getLastError().contains("40001") || reloaded.getLastError().contains("幂等键"));

        // 再跑一轮也不应重复请求（状态已不是 NEW/FAILED）
        CAPTURED_PATH.set(null);
        assertEquals(0, dispatcher.dispatchOnce());
        assertNull(CAPTURED_PATH.get());
    }

    @Test
    @DisplayName("非 WO_COMPLETED 主题保持 NEW，不误投也不误标 SENT")
    void skipOtherTopics() {
        OutboxEvent event = insertEvent("BATCH_CONSUMED", "WO20261215004", "1");

        dispatcher.dispatchOnce();

        TenantContext.setTenantId(1L);
        OutboxEvent reloaded = outboxMapper.selectById(event.getId());
        assertEquals("NEW", reloaded.getSendStatus());
        assertNull(CAPTURED_PATH.get());
    }

    @Test
    @DisplayName("产出数量为 0：跳过入库但标记 SENT，避免无意义重试")
    void skipZeroQuantity() {
        OutboxEvent event = insertEvent("WO_COMPLETED", "WO20261215005", "0");

        int sent = dispatcher.dispatchOnce();

        assertEquals(1, sent);
        assertNull(CAPTURED_PATH.get(), "数量为 0 不应调用 ERP");
        TenantContext.setTenantId(1L);
        OutboxEvent reloaded = outboxMapper.selectById(event.getId());
        assertEquals("SENT", reloaded.getSendStatus());
        assertTrue(reloaded.getLastError().contains("数量为 0"));
    }

    @Test
    @DisplayName("领料事件：按行推送出库，幂等键带行号，仓库用原料仓")
    void dispatchMaterialIssuedPerLine() throws Exception {
        OutboxEvent event = insertMaterialIssueEvent("MR202612150001", "WO202612150010");

        int sent = dispatcher.dispatchOnce();

        assertEquals(1, sent);
        assertEquals(OUTBOUND_PATH, CAPTURED_PATH.get());
        assertEquals(2, REQUEST_LOG.size(), "两行应调用两次出库接口");
        JsonNode first = objectMapper.readTree(REQUEST_LOG.get(0));
        JsonNode second = objectMapper.readTree(REQUEST_LOG.get(1));
        assertEquals("MR:MR202612150001:1", first.path("idempotencyKey").asText());
        assertEquals("MR:MR202612150001:2", second.path("idempotencyKey").asText());
        assertEquals(9002L, first.path("warehouseId").asLong());
        assertEquals("MR202612150001", first.path("externalNo").asText());
        assertEquals(0, first.path("quantity").decimalValue().compareTo(new java.math.BigDecimal("12.5")));
        assertTrue(first.path("remark").asText().contains("STEEL-001"), "批次号应进备注");

        TenantContext.setTenantId(1L);
        OutboxEvent reloaded = outboxMapper.selectById(event.getId());
        assertEquals("SENT", reloaded.getSendStatus());
        assertEquals(2, REQUEST_LOG.size(), "成功后不应再重发");
    }

    @Test
    @DisplayName("领料事件部分成功：整条 FAILED 重试，重试后全部成功置 SENT")
    void dispatchMaterialIssuedPartialFailure() {
        FAIL_ON_CALL.set(2);
        OutboxEvent event = insertMaterialIssueEvent("MR202612150002", "WO202612150011");

        assertEquals(0, dispatcher.dispatchOnce());
        TenantContext.setTenantId(1L);
        OutboxEvent failed = outboxMapper.selectById(event.getId());
        assertEquals("FAILED", failed.getSendStatus());
        assertEquals(1, failed.getRetryCount().intValue());
        assertNotNull(failed.getNextRetryAt());

        // 清空退避时间模拟到点，下一轮应整条重发（已成功行由 ERP 幂等拦住）
        outboxMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<OutboxEvent>()
                .eq(OutboxEvent::getId, event.getId())
                .set(OutboxEvent::getNextRetryAt, null));

        assertEquals(1, dispatcher.dispatchOnce());
        TenantContext.setTenantId(1L);
        assertEquals("SENT", outboxMapper.selectById(event.getId()).getSendStatus());
    }

    @Test
    @DisplayName("红冲事件：走入库接口，幂等键带 :RET 后缀，不传 price")
    void dispatchMaterialReturnedPerLine() throws Exception {
        OutboxEvent event = insertMaterialReturnEvent("MR202612150003", "WO202612150012");

        int sent = dispatcher.dispatchOnce();

        assertEquals(1, sent);
        assertEquals(INBOUND_PATH, CAPTURED_PATH.get(), "红冲应调用反向入库接口");
        assertEquals(2, REQUEST_LOG.size(), "两行应调用两次入库接口");
        JsonNode first = objectMapper.readTree(REQUEST_LOG.get(0));
        JsonNode second = objectMapper.readTree(REQUEST_LOG.get(1));
        assertEquals("MR:MR202612150003:1:RET", first.path("idempotencyKey").asText());
        assertEquals("MR:MR202612150003:2:RET", second.path("idempotencyKey").asText());
        assertEquals(9002L, first.path("warehouseId").asLong(), "从哪个仓出就从哪个仓回");
        assertEquals("MR202612150003", first.path("externalNo").asText());
        assertEquals(0, first.path("quantity").decimalValue().compareTo(new java.math.BigDecimal("12.5")));
        assertTrue(first.path("price").isMissingNode() || first.path("price").isNull(),
                "不传 price，由 ERP 沿用当前结存成本");

        TenantContext.setTenantId(1L);
        assertEquals("SENT", outboxMapper.selectById(event.getId()).getSendStatus());
    }

    private OutboxEvent insertMaterialReturnEvent(String issueDocNo, String workOrderDocNo) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("MATERIAL_RETURNED");
        event.setPayload("{\"issueDocNo\":\"" + issueDocNo + "\",\"workOrderDocNo\":\"" + workOrderDocNo + "\","
                + "\"lines\":[{\"lineNo\":1,\"materialId\":5001,\"quantity\":12.5,\"batchNo\":\"STEEL-001\"},"
                + "{\"lineNo\":2,\"materialId\":5002,\"quantity\":3,\"batchNo\":null}]}");
        event.setSendStatus("NEW");
        event.setRetryCount(0);
        outboxMapper.insert(event);
        return event;
    }

    private OutboxEvent insertMaterialIssueEvent(String issueDocNo, String workOrderDocNo) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("MATERIAL_ISSUED");
        event.setPayload("{\"issueDocNo\":\"" + issueDocNo + "\",\"workOrderDocNo\":\"" + workOrderDocNo + "\","
                + "\"lines\":[{\"lineNo\":1,\"materialId\":5001,\"quantity\":12.5,\"batchNo\":\"STEEL-001\"},"
                + "{\"lineNo\":2,\"materialId\":5002,\"quantity\":3,\"batchNo\":null}]}");
        event.setSendStatus("NEW");
        event.setRetryCount(0);
        outboxMapper.insert(event);
        return event;
    }

    @Test
    @DisplayName("M17 完工投递带生产日期：payload 的 completedDate 透传为 ERP 请求体 productionDate")
    void dispatchCarriesProductionDate() throws Exception {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("WO_COMPLETED");
        event.setPayload("{\"orderId\":7002,\"docNo\":\"WO20261217009\",\"productMaterialId\":5001,"
                + "\"productBatchNo\":\"B-PD-1\",\"producedQty\":6,\"scrapQty\":0,"
                + "\"completedDate\":\"2026-12-10\"}");
        event.setSendStatus("NEW");
        event.setRetryCount(0);
        outboxMapper.insert(event);

        assertEquals(1, dispatcher.dispatchOnce());

        JsonNode body = objectMapper.readTree(CAPTURED_BODY.get());
        assertEquals("2026-12-10", body.path("productionDate").asText(),
                "生产日期必须落到请求体，否则 ERP 批次没有效期来源");
        assertEquals("B-PD-1", body.path("batchNo").asText());
    }

    private OutboxEvent insertEvent(String topic, String docNo, String producedQty) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic(topic);
        event.setPayload("{\"orderId\":7001,\"docNo\":\"" + docNo + "\",\"productMaterialId\":5001,"
                + "\"productBatchNo\":\"B-" + docNo + "\",\"producedQty\":" + producedQty + ",\"scrapQty\":0}");
        event.setSendStatus("NEW");
        event.setRetryCount(0);
        outboxMapper.insert(event);
        return event;
    }
}
