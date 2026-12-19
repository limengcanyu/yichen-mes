package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M24-A 销售订单驱动 MRP 毛需求。
 *
 * <p>夹具（号段 9_980_*，勿与其它测试类复用）：
 * <pre>
 * FG-A(成品) ─┬─ SA(半成品, 自制) ×2  ── RAW1 ×3
 *             └─ RAW2(采购)     ×1
 * FG-B(成品, 无 BOM) → 按采购处理
 * FG-C(成品) ─── RAW1 ×1（与 FG-A 共用 RAW1，验证跨订单按物料合并）
 * </pre>
 */
@Import(MrpSalesDemandFlowTest.SalesStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpSalesDemandFlowTest extends PostgresIntegrationTest {

    private static final Long FG_A = 9_980_001L;
    private static final Long FG_B = 9_980_002L;
    private static final Long FG_C = 9_980_003L;
    private static final Long SA = 9_980_004L;
    private static final Long RAW1 = 9_980_005L;
    private static final Long RAW2 = 9_980_006L;

    private static final Long RT_A = 9_980_010L;
    private static final Long RT_C = 9_980_011L;

    @Autowired
    private MrpPlanService mrpPlanService;

    @Autowired
    private BomService bomService;

    private final LocalDate from = LocalDate.of(2026, 12, 19);
    private final LocalDate to = LocalDate.of(2027, 1, 18);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SalesStub.reset();
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE routing_id IN (?,?)", RT_A, RT_C);
        jdbc.update("DELETE FROM base_routing WHERE id IN (?,?)", RT_A, RT_C);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?,?,?,?)",
                FG_A, FG_B, FG_C, SA, RAW1, RAW2);

        insertMaterial(FG_A, "MR-FG-A", "成品A", "台");
        insertMaterial(FG_B, "MR-FG-B", "成品B", "台");
        insertMaterial(FG_C, "MR-FG-C", "成品C", "台");
        insertMaterial(SA, "MR-SA", "半成品总成", "件");
        insertMaterial(RAW1, "MR-RAW1", "原料1", "件");
        insertMaterial(RAW2, "MR-RAW2", "原料2", "件");

        insertRouting(RT_A, "RT-MR-A", FG_A);
        insertRouting(RT_C, "RT-MR-C", FG_C);

        createBom("BOM-MR-SA", SA, null, line(RAW1, "3", "0"));
        createBom("BOM-MR-FG-A", FG_A, RT_A, line(SA, "2", "0"), line(RAW2, "1", "0"));
        createBom("BOM-MR-FG-C", FG_C, RT_C, line(SA, "1", "0"), line(RAW1, "1", "0"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        SalesStub.reset();
        TenantContext.clear();
    }

    @Test
    @DisplayName("单张订单两层展开：成品/半成品进自制，原料进采购")
    void explodesTwoLevels() {
        SalesStub.lines.add(demand("SO-001", 1L, FG_A, "MR-FG-A", "10", LocalDate.of(2026, 12, 25)));
        SalesStub.lines.add(demand("SO-001", 2L, RAW1, "MR-RAW1", "5", LocalDate.of(2026, 12, 25)));

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertFalse(result.isErpMissing());
        assertEquals(1, result.getOrderCount());
        assertEquals(2, result.getDemandLineCount());

        Map<Long, MrpLine> make = byId(result.getMakeLines());
        assertEquals(0, make.get(FG_A).getDemandQty().compareTo(new BigDecimal("10.0000")));
        assertEquals(0, make.get(SA).getDemandQty().compareTo(new BigDecimal("20.0000")));
        assertEquals(1, make.get(SA).getMinLevel());
        assertEquals(LocalDate.of(2026, 12, 25), make.get(FG_A).getEarliestDate());
        assertNotNull(make.get(SA).getBomId());

        Map<Long, MrpLine> buy = byId(result.getBuyLines());
        assertEquals(0, buy.get(RAW1).getDemandQty().compareTo(new BigDecimal("65.0000")),
                "20×3 = 60 来自 FG-A 的展开，+5 来自顶层直接卖 RAW1");
        assertEquals(0, buy.get(RAW2).getDemandQty().compareTo(new BigDecimal("10.0000")));
        assertNull(buy.get(RAW1).getBomId());
        assertEquals(4, result.getMaterialCount());
    }

    @Test
    @DisplayName("同物料同交期的多张销单合并：数量相加、订单号全留（不同交期会拆行，见 MrpDemandSplitTest）")
    void mergesTopDemandByMaterial() {
        SalesStub.lines.add(demand("SO-101", 1L, FG_A, "MR-FG-A", "10", LocalDate.of(2026, 12, 22)));
        SalesStub.lines.add(demand("SO-102", 1L, FG_A, "MR-FG-A", "5", LocalDate.of(2026, 12, 22)));

        MrpResult result = mrpPlanService.salesDemand(from, to);
        MrpLine fg = byId(result.getMakeLines()).get(FG_A);

        assertEquals(0, fg.getDemandQty().compareTo(new BigDecimal("15.0000")));
        assertEquals(LocalDate.of(2026, 12, 22), fg.getEarliestDate());
        assertEquals(List.of("SO-101", "SO-102"), fg.getOrderNos());
        assertEquals(2, result.getOrderCount());
        // 15 × 2 = 30
        assertEquals(0, byId(result.getMakeLines()).get(SA).getDemandQty().compareTo(new BigDecimal("30.0000")));
    }

    @Test
    @DisplayName("无生效 BOM 的顶层物料按采购处理，并用 notes 留痕")
    void treatsNoBomAsBuy() {
        SalesStub.lines.add(demand("SO-201", 1L, FG_B, "MR-FG-B", "7", LocalDate.of(2026, 12, 30)));

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(0, result.getMakeLines().size());
        assertEquals(1, result.getBuyLines().size());
        assertEquals(0, byId(result.getBuyLines()).get(FG_B).getDemandQty().compareTo(new BigDecimal("7.0000")));
        assertTrue(result.getNotes().stream().anyMatch(n -> n.contains("MR-FG-B") && n.contains("按采购处理")),
                String.valueOf(result.getNotes()));
    }

    @Test
    @DisplayName("跨订单共用组件：按物料合并数量，层级取最浅，路径最多 3 条")
    void mergesSharedComponents() {
        // 两个成品同交期：共用组件才会合并成一行（不同交期按 M24-E 会拆两行）
        SalesStub.lines.add(demand("SO-301", 1L, FG_A, "MR-FG-A", "10", LocalDate.of(2026, 12, 24)));
        SalesStub.lines.add(demand("SO-302", 1L, FG_C, "MR-FG-C", "4", LocalDate.of(2026, 12, 24)));

        MrpResult result = mrpPlanService.salesDemand(from, to);
        Map<Long, MrpLine> make = byId(result.getMakeLines());
        Map<Long, MrpLine> buy = byId(result.getBuyLines());

        // SA：FG-A 展开 20 + FG-C 展开 4
        assertEquals(0, make.get(SA).getDemandQty().compareTo(new BigDecimal("24.0000")));
        assertEquals(1, make.get(SA).getMinLevel());
        // RAW1：FG-A→SA 60 + FG-C 直接 4 + FG-C→SA 12 = 76
        assertEquals(0, buy.get(RAW1).getDemandQty().compareTo(new BigDecimal("76.0000")));
        assertEquals(1, buy.get(RAW1).getMinLevel(), "两条路径里最浅是 1 层（FG-C > RAW1）");
        assertEquals(List.of("SO-301", "SO-302"), buy.get(RAW1).getOrderNos());
        assertTrue(buy.get(RAW1).getPaths().size() <= 3);
        assertEquals(LocalDate.of(2026, 12, 24), buy.get(RAW1).getEarliestDate());
    }

    @Test
    @DisplayName("ERP 不可用返回 erpMissing，不当成「没有需求」")
    void marksErpMissing() {
        SalesStub.unavailable = true;

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertTrue(result.isErpMissing());
        assertNotNull(result.getMessage());
        assertEquals(0, result.getMaterialCount());
        assertEquals(0, result.getOrderCount());
    }

    @Test
    @DisplayName("确实没有待交行：erpMissing=false 且清单为空")
    void emptyDemandIsNotAnError() {
        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertFalse(result.isErpMissing());
        assertEquals(0, result.getMaterialCount());
        assertEquals(0, result.getDemandLineCount());
    }

    @Test
    @DisplayName("默认窗口 30 天；区间倒置或超过 180 天报 10001")
    void validatesWindow() {
        MrpResult def = mrpPlanService.salesDemand(null, null);
        assertEquals(LocalDate.now(), def.getFrom());
        assertEquals(LocalDate.now().plusDays(30), def.getTo());

        BusinessException reversed = assertThrows(BusinessException.class,
                () -> mrpPlanService.salesDemand(to, from));
        assertEquals(10001, reversed.getCode());

        BusinessException tooLong = assertThrows(BusinessException.class,
                () -> mrpPlanService.salesDemand(from, from.plusDays(200)));
        assertEquals(10001, tooLong.getCode());
        assertTrue(tooLong.getMessage().contains("180"), tooLong.getMessage());
    }

    @Test
    @DisplayName("BOM 展开失败（历史脏数据成环）：进 skipped，且顶层不自制行")
    void reportsExplodeFailure() {
        SalesStub.lines.add(demand("SO-401", 1L, FG_A, "MR-FG-A", "3", LocalDate.of(2026, 12, 27)));
        // 绕过保存期校验直接改库制造环：SA 的 BOM 里塞回 FG-A
        Long saBom = jdbc.queryForObject("SELECT id FROM base_bom WHERE code = ?", Long.class, "BOM-MR-SA");
        jdbc.update("INSERT INTO base_bom_line (id, tenant_id, bom_id, line_no, component_material_id, qty_per, "
                        + "loss_rate, is_key, backflush, status, version, deleted) "
                        + "VALUES (9980001, 1, ?, 90, ?, 1, 0, FALSE, FALSE, 'ACTIVE', 0, FALSE)",
                saBom, FG_A);

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(1, result.getSkipped().size());
        assertEquals("BOM_ERROR", result.getSkipped().get(0).getReason());
        assertEquals("MR-FG-A", result.getSkipped().get(0).getMaterialCode());
        assertEquals(0, result.getMaterialCount(), "展开失败整体不计入，避免只出成品不出料");
    }

    // ---------------------------------------------------------------- 辅助

    private SalesDemandLine demand(String orderNo, Long itemId, Long materialId, String code,
                                   String qty, LocalDate deliveryDate) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo(orderNo);
        line.setItemId(itemId);
        line.setMaterialId(materialId);
        line.setMaterialCode(code);
        line.setMaterialName(code);
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        return line;
    }

    /**
     * 按物料取行。M24-E 起同一物料会按交期拆成多行，这里遇到重复直接报错并点明原因——
     * 本类用例一律用「单交期 / 同交期」数据，多行的口径由 {@code MrpDemandSplitTest} 覆盖。
     */
    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        Map<Long, MrpLine> map = new LinkedHashMap<>();
        for (MrpLine line : lines) {
            MrpLine exist = map.putIfAbsent(line.getMaterialId(), line);
            if (exist != null) {
                throw new IllegalStateException("同一物料出现多行（M24-E 按交期拆行），本用例请改用同交期数据："
                        + line.getMaterialCode() + " " + exist.getEarliestDate()
                        + " / " + line.getEarliestDate());
            }
        }
        return map;
    }

    private Long createBom(String code, Long productId, Long routingId, BomLineRequest... lines) {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode(code);
        req.setBomVersion("1.0");
        req.setProductMaterialId(productId);
        req.setRoutingId(routingId);
        req.setBaseQty(BigDecimal.ONE);
        req.setItems(List.of(lines));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
        return id;
    }

    private BomLineRequest line(Long materialId, String qty, String lossRate) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(new BigDecimal(lossRate));
        return line;
    }

    private void insertRouting(Long id, String code, Long productId) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '1.0', ?, 'ACTIVE', 0, FALSE)",
                id, "RT" + id, code, code, productId);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 10, 'OP10', '加工', 0, FALSE)",
                id + 100, "OP" + (id + 100), id);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
    }

    @TestConfiguration
    static class SalesStub {

        static final List<SalesDemandLine> lines = new ArrayList<>();
        static boolean unavailable;
        static LocalDate lastFrom;
        static LocalDate lastTo;

        static void reset() {
            lines.clear();
            unavailable = false;
            lastFrom = null;
            lastTo = null;
        }

        @Bean
        @Primary
        SalesDemandPort stubSalesDemandPort() {
            return (from, to) -> {
                lastFrom = from;
                lastTo = to;
                return unavailable ? null : new ArrayList<>(lines);
            };
        }
    }
}
