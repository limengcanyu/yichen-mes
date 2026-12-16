package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Factory;
import com.yichen.mes.base.mapper.FactoryMapper;
import com.yichen.mes.config.DemoDataSeeder;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.mapper.BatchMapper;
import com.yichen.mes.trace.mapper.GenealogyEdgeMapper;
import com.yichen.mes.trace.service.TraceService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** M5 集成测试：demo 数据通过真实 Service 跑通三大闭环（工厂/工单/质量/追溯） */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DemoDataIntegrationTest extends PostgresIntegrationTest {

    /** 独立租户，避免与其它测试的 tenant=1 数据互相干扰 */
    private static final long TENANT = 88L;

    @Autowired private DemoDataSeeder seeder;
    @Autowired private FactoryMapper factoryMapper;
    @Autowired private WorkOrderService orderService;
    @Autowired private BatchMapper batchMapper;
    @Autowired private GenealogyEdgeMapper edgeMapper;
    @Autowired private TraceService traceService;

    private Map<String, Object> result;

    /** 按 M5 闭环口径依赖 demo 播种数据（@BeforeAll 播一次种，用例间不能清库），故关闭基类的用例前清表 */
    @Override
    protected boolean keepDataBetweenTests() {
        return true;
    }

    @BeforeAll
    void seedDemoData() {
        TenantContext.setTenantId(TENANT);
        result = seeder.seed(TENANT);
        TenantContext.clear();
    }

    @BeforeEach void setUp() { TenantContext.setTenantId(TENANT); }
    @AfterEach void tearDown() { TenantContext.clear(); }

    @Test
    @Order(1)
    void seedIsIdempotent() {
        assertEquals(true, result.get("seeded"));
        Map<String, Object> again = seeder.seed(TENANT);
        assertEquals(false, again.get("seeded"), "重复播种应跳过");
    }

    @Test
    @Order(2)
    void factoryModelAndRoutingSeeded() {
        long factories = factoryMapper.selectCount(Wrappers.<Factory>lambdaQuery()
                .eq(Factory::getCode, DemoDataSeeder.DEMO_FACTORY_CODE));
        assertEquals(1, factories);
        assertNotNull(result.get("lineId"));
        @SuppressWarnings("unchecked")
        List<?> stations = (List<?>) result.get("stationIds");
        assertEquals(3, stations.size(), "应建 3 个工位");
        assertNotNull(result.get("routingId"));
    }

    @Test
    @Order(3)
    void workOrderClosedLoopWithQualityAndScrap() {
        Long orderId = ((Number) result.get("completedOrderId")).longValue();
        WorkOrder order = orderService.getById(orderId);
        assertEquals("CLOSED", order.getStatus());
        assertEquals(0, new BigDecimal("98").compareTo(order.getProducedQty()), "末工序合格=98");
        assertEquals(0, new BigDecimal("2").compareTo(order.getScrapQty()), "报废=2");
        assertEquals("SO-DEMO-2026-001", order.getSourceOrderNo());

        // 在制工单：首工序已开工（PDA 待办）
        Long wipId = ((Number) result.get("wipOrderId")).longValue();
        assertEquals("IN_PROGRESS", orderService.getById(wipId).getStatus());
        assertNotNull(result.get("wipTaskId"));
    }

    @Test
    @Order(4)
    void traceClosedLoopWithProductBatchAndGenealogy() {
        Long orderId = ((Number) result.get("completedOrderId")).longValue();
        // 成品批次
        List<Batch> products = batchMapper.selectList(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getWorkOrderId, orderId).eq(Batch::getBatchType, "PRODUCT"));
        assertEquals(1, products.size(), "工单完工应生成 1 个成品批次");
        assertEquals(0, new BigDecimal("98").compareTo(products.get(0).getQty()));

        // 来料批次已锁定并部分消耗
        Long rawId = ((Number) result.get("rawBatchId")).longValue();
        Batch raw = batchMapper.selectById(rawId);
        assertEquals("LOCKED", raw.getStatus(), "部分消耗后保持 LOCKED");
        assertEquals(0, new BigDecimal("20").compareTo(raw.getRemainingQty()), "120-100=20 剩余");

        // 谱系边已从来料闭合到成品批次
        long closedEdges = edgeMapper.selectCount(Wrappers.<GenealogyEdge>lambdaQuery()
                .eq(GenealogyEdge::getInputBatchId, rawId)
                .eq(GenealogyEdge::getOutputBatchId, products.get(0).getId()));
        assertTrue(closedEdges >= 1, "来料→成品谱系边应闭合");

        // 正向追溯：来料批次能找到成品
        List<Map<String, Object>> forward = traceService.forward(rawId);
        assertTrue(forward.stream().anyMatch(m -> products.get(0).getId().equals(m.get("batchId"))),
                "正向追溯应找到成品批次");

        // 反向追溯：成品能找到来料
        List<Map<String, Object>> backward = traceService.backward(products.get(0).getId());
        assertTrue(backward.stream().anyMatch(m -> rawId.equals(m.get("batchId"))),
                "反向追溯应找到来料批次");
    }
}
