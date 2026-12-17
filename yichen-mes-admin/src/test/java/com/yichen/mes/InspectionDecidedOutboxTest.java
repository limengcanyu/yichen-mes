package com.yichen.mes;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.mapper.RoutingMapper;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpSignatures;
import com.yichen.mes.openapi.outbox.OutboxDispatcher;
import com.yichen.mes.quality.dto.ItemRequest;
import com.yichen.mes.quality.dto.JudgeRequest;
import com.yichen.mes.quality.entity.InspectionOrder;
import com.yichen.mes.quality.entity.InspectionPlan;
import com.yichen.mes.quality.service.InspectionService;
import com.yichen.mes.quality.service.impl.InspectionPlanService;
import com.yichen.mes.support.PostgresIntegrationTest;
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
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M15 质检判定回写：检验单确认后写 INSPECTION_DECIDED 事件，投递器把它推给 ERP
 * 的 quality-release 接口；跳过结果按成功处理，幂等冲突直接 DEAD。
 *
 * <p>ERP 用本地 HTTP 桩模拟（与 OutboxDispatchTest 同款），这样能验证真实签名与请求体。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InspectionDecidedOutboxTest extends PostgresIntegrationTest {

    private static final String SECRET = "mes-test-secret-0123456789abcdef";
    private static final String RELEASE_PATH = "/api/v1/open/v1/inventory/quality-release";

    private static final HttpServer STUB;
    private static final int PORT;
    private static final AtomicInteger STATUS = new AtomicInteger(200);
    private static final AtomicReference<String> BODY = new AtomicReference<>("{}");
    private static final AtomicReference<String> CAPTURED_PATH = new AtomicReference<>();
    private static final AtomicReference<byte[]> CAPTURED_BODY = new AtomicReference<>();
    private static final Map<String, String> HEADERS = new ConcurrentHashMap<>();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            PORT = STUB.getAddress().getPort();
            STUB.createContext("/", InspectionDecidedOutboxTest::handle);
            STUB.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动 ERP 桩服务", e);
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        CAPTURED_PATH.set(exchange.getRequestURI().getPath());
        HEADERS.clear();
        exchange.getRequestHeaders().forEach((k, v) -> HEADERS.put(k.toLowerCase(), v.get(0)));
        try (InputStream in = exchange.getRequestBody()) {
            CAPTURED_BODY.set(in.readAllBytes());
        }
        byte[] out = BODY.get().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(STATUS.get(), out.length);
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
        registry.add("yichen.mes.erp.max-retry", () -> 5);
        registry.add("yichen.mes.erp.retry-backoff-ms", () -> 60000L);
        registry.add("yichen.mes.erp.dispatch-interval-ms", () -> 3_600_000L);
        registry.add("yichen.mes.erp.dispatch-initial-delay-ms", () -> 3_600_000L);
    }

    @Autowired private InspectionService inspectionService;
    @Autowired private InspectionPlanService planService;
    @Autowired private WorkOrderService orderService;
    @Autowired private OutboxEventMapper outboxMapper;
    @Autowired private RoutingMapper routingMapper;
    @Autowired private OutboxDispatcher dispatcher;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            outboxMapper.delete(new LambdaQueryWrapper<>());
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
        STATUS.set(200);
        BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"bizNo\":\"ST20261217-901\","
                + "\"fromStatus\":\"QC\",\"toStatus\":\"UNRESTRICTED\",\"quantity\":10,"
                + "\"balanceQty\":10,\"skipped\":false,\"idempotent\":false}}");
        CAPTURED_PATH.set(null);
        CAPTURED_BODY.set(null);
        HEADERS.clear();
    }

    @AfterAll
    void stopStub() {
        STUB.stop(0);
        TenantContext.clear();
    }

    @Test
    @DisplayName("成品检确认：写 INSPECTION_DECIDED 事件，载荷带检验单号、工单号与判定")
    void confirmWritesEvent() throws Exception {
        WorkOrder order = createWorkOrder();
        InspectionOrder io = confirmedFinalInspection(order.getId(), "PASS");

        OutboxEvent event = onlyEvent();
        assertEquals("INSPECTION_DECIDED", event.getTopic());
        assertEquals(io.getDocNo(), event.getDocNo());
        assertEquals("NEW", event.getSendStatus());
        assertEquals(0, event.getRetryCount().intValue());

        JsonNode payload = objectMapper.readTree(event.getPayload());
        assertEquals(io.getDocNo(), payload.path("inspectionNo").asText());
        assertEquals(order.getDocNo(), payload.path("workOrderDocNo").asText());
        assertEquals("PASS", payload.path("decision").asText());
        assertEquals(order.getId().longValue(), payload.path("workOrderId").asLong());
    }

    @Test
    @DisplayName("无工单的检验（来料检等）确认后不写事件：不涉及整批库存放行")
    void noWorkOrderNoEvent() {
        InspectionPlan plan = new InspectionPlan();
        plan.setCode("PLAN-M15-" + System.nanoTime());
        plan.setName("来料检验计划");
        plan.setInspectionType("INCOMING");
        Long planId = planService.create(plan).getId();

        InspectionOrder io = inspectionService.create(planId, null, null, null, new BigDecimal("2"), "9001");
        inspectionService.start(io.getId());
        inspectionService.recordItems(io.getId(), List.of(item("外观", "OK")));
        inspectionService.judge(io.getId(), judge("PASS"));
        inspectionService.confirm(io.getId(), 9002L);

        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_outbox", Integer.class);
        assertEquals(0, count, "无工单检验不应产生质量放行事件");
    }

    @Test
    @DisplayName("投递成功：调用 quality-release，签名与幂等键正确，状态置 SENT 并留 ERP 单号")
    void dispatchSuccess() throws Exception {
        WorkOrder order = createWorkOrder();
        InspectionOrder io = confirmedFinalInspection(order.getId(), "FAIL");

        int sent = dispatcher.dispatchOnce();

        assertEquals(1, sent);
        assertEquals(RELEASE_PATH, CAPTURED_PATH.get(), "应调用 ERP 质量放行路径");
        assertEquals("mes-test-app", HEADERS.get("x-app-key"));

        String ts = HEADERS.get("x-timestamp");
        String nonce = HEADERS.get("x-nonce");
        String expected = ErpSignatures.sign(SECRET, "POST", RELEASE_PATH, "", ts, nonce, CAPTURED_BODY.get());
        assertEquals(expected, HEADERS.get("x-signature"), "签名算法须与 ERP 校验一致");

        JsonNode body = objectMapper.readTree(CAPTURED_BODY.get());
        assertEquals("UD:" + io.getDocNo(), body.path("idempotencyKey").asText());
        assertEquals(order.getDocNo(), body.path("externalNo").asText());
        assertEquals(io.getDocNo(), body.path("inspectionNo").asText());
        assertEquals("FAIL", body.path("decision").asText());

        OutboxEvent reloaded = outboxMapper.selectById(onlyEvent().getId());
        assertEquals("SENT", reloaded.getSendStatus());
        assertNotNull(reloaded.getSentAt());
        assertTrue(reloaded.getLastError().contains("ST20261217-901"), "成功记录应留 ERP 单号便于追溯");
    }

    @Test
    @DisplayName("ERP 返回 skipped：按成功处理，原因写进 last_error")
    void skippedCountsAsSent() {
        BODY.set("{\"code\":0,\"message\":\"success\",\"data\":{\"skipped\":true,"
                + "\"reason\":\"已处于非限制使用，无需重复放行\",\"quantity\":0,\"balanceQty\":0}}");
        WorkOrder order = createWorkOrder();
        confirmedFinalInspection(order.getId(), "PASS");

        int sent = dispatcher.dispatchOnce();

        assertEquals(1, sent, "跳过是正常结果，不能算失败");
        OutboxEvent reloaded = outboxMapper.selectById(onlyEvent().getId());
        assertEquals("SENT", reloaded.getSendStatus());
        assertTrue(reloaded.getLastError().contains("无需重复放行"), "实际：" + reloaded.getLastError());
    }

    @Test
    @DisplayName("幂等冲突 40001 直接 DEAD；5xx 可重试 FAILED")
    void failureClassification() {
        WorkOrder order = createWorkOrder();
        confirmedFinalInspection(order.getId(), "PASS");

        STATUS.set(400);
        BODY.set("{\"code\":40001,\"message\":\"幂等键已用于不同的请求内容\"}");
        dispatcher.dispatchOnce();
        OutboxEvent dead = outboxMapper.selectById(onlyEvent().getId());
        assertEquals("DEAD", dead.getSendStatus());
        assertNull(dead.getNextRetryAt());
        assertFalse(dead.getLastError().isBlank());

        // 换一张检验单再造事件，验证 5xx 是可重试的
        STATUS.set(500);
        BODY.set("{\"code\":500,\"message\":\"ERP 暂时不可用\"}");
        InspectionOrder another = confirmedFinalInspection(order.getId(), "PASS");
        dispatcher.dispatchOnce();
        TenantContext.setTenantId(1L);
        OutboxEvent failed = outboxMapper.selectList(new LambdaQueryWrapper<OutboxEvent>()
                .eq(OutboxEvent::getDocNo, another.getDocNo())).get(0);
        assertEquals("FAILED", failed.getSendStatus());
        assertEquals(1, failed.getRetryCount().intValue());
        assertNotNull(failed.getNextRetryAt());
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder createWorkOrder() {
        // 建单校验要求必须引用工艺路线；本用例只关心质量放行，路线内容留空即可
        Routing routing = new Routing();
        routing.setCode("RT-M15-" + System.nanoTime());
        routing.setName("M15 判定放行路线");
        routing.setRouteVersion("1.0");
        routing.setStatus("ACTIVE");
        routingMapper.insert(routing);

        WorkOrder order = new WorkOrder();
        order.setRoutingId(routing.getId());
        order.setPlanQty(new BigDecimal("10"));
        order.setProductMaterialId(778001L);
        WorkOrder created = orderService.create(order);
        assertNotNull(created.getDocNo(), "工单必须有单号，ERP 靠它反查入库流水");
        return created;
    }

    private InspectionOrder confirmedFinalInspection(Long workOrderId, String result) {
        InspectionPlan plan = new InspectionPlan();
        plan.setCode("PLAN-M15-" + System.nanoTime());
        plan.setName("成品检验计划");
        plan.setInspectionType("FINAL");
        Long planId = planService.create(plan).getId();

        InspectionOrder io = inspectionService.create(planId, workOrderId, null, "B-M15",
                new BigDecimal("3"), "9001");
        inspectionService.start(io.getId());
        inspectionService.recordItems(io.getId(), List.of(item("尺寸", "OK")));
        inspectionService.judge(io.getId(), judge(result));
        inspectionService.confirm(io.getId(), 9002L);
        return inspectionService.getById(io.getId());
    }

    private ItemRequest item(String name, String judgement) {
        ItemRequest i = new ItemRequest();
        i.setItemName(name);
        i.setMeasuredValue("10.0");
        i.setSpec("9.5~10.5");
        i.setJudgement(judgement);
        return i;
    }

    private JudgeRequest judge(String result) {
        JudgeRequest judge = new JudgeRequest();
        judge.setResult(result);
        return judge;
    }

    private OutboxEvent onlyEvent() {
        // 投递器在 finally 里清了租户上下文，查事件前必须重新设置，否则被租户拦截器过滤成 0 条
        TenantContext.setTenantId(1L);
        List<OutboxEvent> events = outboxMapper.selectList(new LambdaQueryWrapper<OutboxEvent>()
                .eq(OutboxEvent::getTopic, "INSPECTION_DECIDED"));
        assertEquals(1, events.size(), "应恰好一条判定事件");
        return events.get(0);
    }
}
