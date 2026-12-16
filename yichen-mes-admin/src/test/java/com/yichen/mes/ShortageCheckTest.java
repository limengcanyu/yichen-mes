package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.ShortageCheck;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.ShortageCheckService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M8-B3 物料齐套校验：需求口径来自领料建议，缺料拦下达，强制下达留异常事件。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(ShortageCheckTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShortageCheckTest {

    private static final Long PRODUCT = 8_920_001L;
    private static final Long COMP_A = 8_920_002L;
    private static final Long ROUTING = 8_920_010L;
    private static final Long OPERATION = 8_920_011L;

    @Autowired private BomService bomService;
    @Autowired private ShortageCheckService checkService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?)", PRODUCT, COMP_A);
        insertMaterial(PRODUCT, "P-300", "减速箱总成", "台");
        insertMaterial(COMP_A, "C-301", "壳体", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                + "product_material_id, status, version, deleted) "
                + "VALUES (?, 1, 'RT202612160002', 'RT-300', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                + "version, deleted) VALUES (?, 1, 'OP202612160001', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        // 需求 2 × 50 = 100
        Long bomId = publishBom();
        assertNotNull(bomId);
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("库存充足：ready=true，下达成功且不开异常")
    void enoughStockReleases() {
        StockStub.values.put(COMP_A, new BigDecimal("200"));
        WorkOrder order = scheduledOrder();

        ShortageCheck check = checkService.check(order.getId());
        assertTrue(check.getReady());
        assertEquals(0, check.getUnknownCount());
        assertEquals(0, check.getLines().get(0).getShortage().compareTo(new BigDecimal("-100")));

        assertEquals(1, workOrderService.release(order.getId()).size());
        assertEquals("RELEASED", workOrderService.getById(order.getId()).getStatus());
        assertEquals(0, countExceptions());
    }

    @Test
    @DisplayName("缺料：下达被拒 30032，状态仍 SCHEDULED，不生成任务")
    void shortageBlocksRelease() {
        StockStub.values.put(COMP_A, new BigDecimal("50"));
        WorkOrder order = scheduledOrder();

        ShortageCheck check = checkService.check(order.getId());
        assertFalse(check.getReady());
        assertEquals(0, check.getLines().get(0).getShortage().compareTo(new BigDecimal("50")));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> workOrderService.release(order.getId()));
        assertEquals(ErrorCode.MATERIAL_SHORTAGE.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("C-301"), "消息应点名缺料物料：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("50"), "消息应带缺口：" + ex.getMessage());

        assertEquals("SCHEDULED", workOrderService.getById(order.getId()).getStatus());
        assertTrue(workOrderService.tasks(order.getId()).isEmpty());
        assertEquals(0, countExceptions());
    }

    @Test
    @DisplayName("强制下达：放行并开一条 MATERIAL_SHORTAGE 异常留痕")
    void forceReleaseOpensException() {
        StockStub.values.put(COMP_A, new BigDecimal("50"));
        WorkOrder order = scheduledOrder();

        assertEquals(1, workOrderService.release(order.getId(), true).size());
        assertEquals("RELEASED", workOrderService.getById(order.getId()).getStatus());
        assertEquals(1, countExceptions());

        Map<String, Object> event = jdbc.queryForMap(
                "SELECT type, status, description FROM wo_exception_event WHERE work_order_id = ?", order.getId());
        assertEquals("MATERIAL_SHORTAGE", event.get("type"));
        assertEquals("OPEN", event.get("status"));
        String desc = String.valueOf(event.get("description"));
        assertTrue(desc.contains("强制下达") && desc.contains("C-301"), desc);
    }

    @Test
    @DisplayName("库存未知：不算缺料，ready=true 且 unknownCount 如实给出，下达照常")
    void unknownStockDoesNotBlock() {
        WorkOrder order = scheduledOrder();

        ShortageCheck check = checkService.check(order.getId());
        assertTrue(check.getReady());
        assertEquals(1, check.getUnknownCount());
        assertNull(check.getLines().get(0).getShortage());

        assertEquals(1, workOrderService.release(order.getId()).size());
        assertEquals(0, countExceptions());
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder scheduledOrder() {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(new BigDecimal("50"));
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        return created;
    }

    private Long publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P300");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(COMP_A);
        line.setQtyPer(new BigDecimal("2"));
        line.setLossRate(BigDecimal.ZERO);
        line.setIsKey(true);
        req.setItems(List.of(line));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
        return id;
    }

    private int countExceptions() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wo_exception_event", Integer.class);
        return n == null ? 0 : n;
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
    }

    @TestConfiguration
    static class StockStub {

        static final Map<Long, BigDecimal> values = new HashMap<>();

        @Bean
        @Primary
        MaterialStockPort stubStockPort() {
            return values::get;
        }
    }
}
