package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.MaterialSuggest;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialSuggestService;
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
 * M8-B2 工单 ↔ BOM 联动：工单自动带出 ACTIVE BOM，按 BOM 生成领料建议。
 * 库存走 MaterialStockPort 端口，测试用内存桩替掉 ERP 适配器（ERP 不参与单测）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(MaterialSuggestTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialSuggestTest {

    private static final Long PRODUCT = 8_910_001L;
    private static final Long COMP_A = 8_910_002L;
    private static final Long COMP_B = 8_910_003L;
    private static final Long ROUTING = 8_910_010L;

    @Autowired private BomService bomService;
    @Autowired private MaterialSuggestService suggestService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?)", PRODUCT, COMP_A, COMP_B);
        insertMaterial(PRODUCT, "P-200", "减速箱总成", "台");
        insertMaterial(COMP_A, "C-201", "壳体", "件");
        insertMaterial(COMP_B, "C-202", "齿轮", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                + "product_material_id, status, version, deleted) "
                + "VALUES (?, 1, 'RT202612160001', 'RT-200', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("建工单自动带出生效 BOM 的 id")
    void createWorkOrderBindsActiveBom() {
        Long bomId = publishBom("BOM-P200", new BigDecimal("100"),
                line(COMP_A, "2", "0.05"));
        WorkOrder order = createOrder(null);

        assertEquals(bomId, order.getBomId(), "工单应自动绑定当前生效 BOM");
    }

    @Test
    @DisplayName("建议量 = qtyPer × planQty ÷ baseQty × (1+lossRate)，并给出缺口")
    void suggestWithBaseQtyAndShortage() {
        Long bomId = publishBom("BOM-P200", new BigDecimal("100"),
                line(COMP_A, "2", "0.05"), line(COMP_B, "1", "0"));
        WorkOrder order = createOrder(null);
        // 壳体库存 0.5：建议 2×50÷100×1.05 = 1.05，缺口 0.55
        StockStub.values.put(COMP_A, new BigDecimal("0.5"));

        MaterialSuggest suggest = suggestService.suggest(order.getId());

        assertEquals(bomId, suggest.getBomId());
        assertEquals("BOM-P200", suggest.getBomCode());
        assertEquals(2, suggest.getLines().size());
        assertEquals(0, suggest.getBaseQty().compareTo(new BigDecimal("100")));

        var first = suggest.getLines().get(0);
        assertEquals(0, first.getSuggestQty().compareTo(new BigDecimal("1.05")), "建议量按 baseQty 折算损耗");
        assertEquals(0, first.getOnHandQty().compareTo(new BigDecimal("0.5")));
        assertEquals(0, first.getShortage().compareTo(new BigDecimal("0.55")));
        assertEquals(1, first.getLevel());
        assertEquals("C-201", first.getMaterialCode());

        var second = suggest.getLines().get(1);
        assertEquals(0, second.getSuggestQty().compareTo(new BigDecimal("0.5")));
        assertNull(second.getOnHandQty(), "测试桩未给库存即为未知");
        assertNull(second.getShortage(), "库存未知时不报缺口");
    }

    @Test
    @DisplayName("工单没带 bomId 时按产品回退查 ACTIVE BOM；产品无 BOM 则返回提示且不给行")
    void fallbackByProductAndNoBom() {
        publishBom("BOM-P200", BigDecimal.ONE, line(COMP_A, "3", "0"));
        WorkOrder withBom = createOrder(null);
        // 手工清掉 bom_id，模拟老数据（V16 之前创建的工单）
        jdbc.update("UPDATE wo_order SET bom_id = NULL WHERE id = ?", withBom.getId());

        MaterialSuggest fallback = suggestService.suggest(withBom.getId());
        assertNotNull(fallback.getBomId());
        assertEquals(1, fallback.getLines().size());
        assertEquals(0, fallback.getLines().get(0).getSuggestQty().compareTo(new BigDecimal("150")));

        // 换一个没有 BOM 的产品
        Long other = 8_910_009L;
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, version, deleted) "
                + "VALUES (?, 1, ?, 'P-209', '无 BOM 产品', '台', 0, FALSE)", other + 1, other);
        WorkOrder noBom = createOrder(other);

        MaterialSuggest empty = suggestService.suggest(noBom.getId());
        assertNull(empty.getBomId());
        assertTrue(empty.getLines().isEmpty());
        assertNotNull(empty.getMessage(), "应提示未配置生效 BOM");
        assertEquals(0, empty.getPlanQty().compareTo(new BigDecimal("50")));
        jdbc.update("DELETE FROM md_material WHERE erp_material_id = ?", other);
    }

    @Test
    @DisplayName("工单引用的 BOM 已归档：返回提示，不给建议行")
    void archivedBomIsRejected() {
        Long bomId = publishBom("BOM-P200", BigDecimal.ONE, line(COMP_A, "1", "0"));
        WorkOrder order = createOrder(null);
        bomService.archive(bomId);

        MaterialSuggest suggest = suggestService.suggest(order.getId());

        assertTrue(suggest.getLines().isEmpty());
        assertTrue(suggest.getMessage().contains("归档"), "提示语应说明 BOM 已归档：" + suggest.getMessage());
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder createOrder(Long productMaterialId) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(productMaterialId == null ? PRODUCT : productMaterialId);
        order.setRoutingId(ROUTING);
        order.setPlanQty(new BigDecimal("50"));
        return workOrderService.create(order);
    }

    private Long publishBom(String code, BigDecimal baseQty, BomLineRequest... lines) {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode(code);
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(baseQty);
        req.setRoutingId(ROUTING);
        req.setItems(List.of(lines));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
        return id;
    }

    private BomLineRequest line(Long materialId, String qtyPer, String lossRate) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qtyPer));
        line.setLossRate(new BigDecimal(lossRate));
        line.setIsKey(false);
        return line;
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
