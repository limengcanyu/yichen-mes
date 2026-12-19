package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpReleaseRequest;
import com.yichen.mes.execution.dto.MrpReleaseResult;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.dto.MrpSkipLine;
import com.yichen.mes.execution.procurement.PurchaseRequisitionPort;
import com.yichen.mes.execution.procurement.RequisitionPushCommand;
import com.yichen.mes.execution.procurement.RequisitionPushResult;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.service.MrpReleaseService;
import com.yichen.mes.execution.stock.MaterialInTransitPort;
import com.yichen.mes.execution.stock.MaterialStockSummaryPort;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M24-D：MRP 安全库存（并入需求侧）+ 落单时间围栏。
 *
 * <p>夹具（号段 9_992_*，勿与其它测试类复用）：
 * <pre>
 * SF-FG(成品, 有 BOM + 路线) ── SF-COMP(采购)   BOM 用量 2
 * SF-FAR(无 BOM → 按采购处理)                   只用来造「远期需求」
 * </pre>
 *
 * <p>日期一律相对 {@code LocalDate.now()} 生成：近需求日 = 今天 + 3（围栏 7 天内），
 * 远需求日 = 今天 + 30（围栏 7 天外）。硬编码日期会在跑测试的那天之后失效。
 */
@Import({MrpSafetyStockFenceTest.DemandStub.class, MrpSafetyStockFenceTest.SupplyStub.class,
        MrpSafetyStockFenceTest.PortStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpSafetyStockFenceTest extends PostgresIntegrationTest {

    private static final Long FG = 9_992_001L;
    private static final Long COMP = 9_992_002L;
    private static final Long FAR = 9_992_003L;
    private static final Long ROUTING = 9_992_010L;

    /** 围栏内：今天 + 3 */
    private static final LocalDate NEAR = LocalDate.now().plusDays(3);

    /** 围栏外：今天 + 30 */
    private static final LocalDate FAR_DATE = LocalDate.now().plusDays(30);

    @Autowired
    private MrpPlanService mrpPlanService;

    @Autowired
    private MrpReleaseService mrpReleaseService;

    @Autowired
    private BomService bomService;

    private final LocalDate from = LocalDate.now();

    private final LocalDate to = LocalDate.now().plusDays(60);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        PortStub.reset();

        insertMaterial(FG, "SF-FG", "围栏成品", "0");
        insertMaterial(COMP, "SF-COMP", "围栏组件", "0");
        insertMaterial(FAR, "SF-FAR", "远期物料", "0");
        insertRouting(ROUTING, "RT-SF", FG);
        createBom("BOM-SF-FG", FG, ROUTING, line(COMP, "2"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 安全库存

    @Test
    @DisplayName("安全库存 0：净需求与 M24-B 完全一致（回归闸）")
    void zeroSafetyKeepsOriginalFormula() {
        demand(FG, "100", NEAR);
        SupplyStub.stock.put(FG, new BigDecimal("20"));

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine fg = byId(result.getMakeLines()).get(FG);

        assertEquals(0, fg.getSafetyStockQty().signum(), "未设安全库存按 0，不是 null");
        assertEquals(0, new BigDecimal("80").compareTo(fg.getNetQty()), "100 − 20 = 80");
    }

    @Test
    @DisplayName("安全库存 50：净需求 = 毛需求 + 安全库存 − 供给")
    void safetyStockAddsToDemand() {
        demand(FG, "100", NEAR);
        SupplyStub.stock.put(FG, new BigDecimal("20"));
        setSafetyStock(FG, "50");

        MrpLine fg = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);

        assertEquals(0, new BigDecimal("50").compareTo(fg.getSafetyStockQty()));
        assertEquals(0, new BigDecimal("130").compareTo(fg.getNetQty()), "100 + 50 − 20 = 130");
        assertEquals(0, new BigDecimal("20").compareTo(fg.getSupplyQty()), "供给不含安全库存，避免重复扣");
    }

    @Test
    @DisplayName("安全库存大于缺口：100 需求 + 安全 500 − 库存 300 → 净 300")
    void safetyStockLargerThanShortage() {
        demand(FG, "100", NEAR);
        SupplyStub.stock.put(FG, new BigDecimal("300"));
        setSafetyStock(FG, "500");

        MrpLine fg = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);

        assertEquals(0, new BigDecimal("300").compareTo(fg.getNetQty()));
    }

    @Test
    @DisplayName("需求被库存满足但低于安全库存：10 + 安全 100 − 库存 50 → 净 60")
    void satisfiedButBelowSafetyStock() {
        demand(FG, "10", NEAR);
        // 无安全库存时 10 − 50 < 0 → 净 0
        SupplyStub.stock.put(FG, new BigDecimal("50"));
        MrpLine before = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);
        assertEquals(0, before.getNetQty().signum(), "没设安全库存时已被库存满足");

        setSafetyStock(FG, "100");
        MrpLine after = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);
        assertEquals(0, new BigDecimal("60").compareTo(after.getNetQty()), "10 + 100 − 50 = 60");
    }

    @Test
    @DisplayName("安全库存对自制件与采购件都生效，供给侧都不含它")
    void safetyStockOnBothKinds() {
        demand(FG, "10", NEAR);
        SupplyStub.stock.put(FG, BigDecimal.ZERO);
        SupplyStub.stock.put(COMP, BigDecimal.ZERO);
        setSafetyStock(FG, "5");
        setSafetyStock(COMP, "7");

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine fg = byId(result.getMakeLines()).get(FG);
        MrpLine comp = byId(result.getBuyLines()).get(COMP);

        assertEquals(0, new BigDecimal("15").compareTo(fg.getNetQty()), "自制件 10 + 5");
        assertEquals(0, new BigDecimal("27").compareTo(comp.getNetQty()), "采购件 20 + 7");
        assertEquals(0, new BigDecimal("5").compareTo(fg.getSafetyStockQty()));
        assertEquals(0, new BigDecimal("7").compareTo(comp.getSafetyStockQty()));
        assertEquals(0, fg.getSupplyQty().signum());
        assertEquals(0, comp.getSupplyQty().signum());
    }

    // ---------------------------------------------------------------- 时间围栏

    @Test
    @DisplayName("围栏 0：远期需求照常落单，fencedCount 恒为 0（向后兼容 M24-C）")
    void fenceZeroReleasesEverything() {
        demand(FAR, "5", FAR_DATE);

        MrpResult plan = mrpPlanService.netDemand(from, to, 0);
        assertEquals(0, plan.getFencedCount(), "围栏 0 = 不限，不统计围栏外");
        assertEquals(1, plan.getReleaseableCount());

        MrpReleaseResult result = mrpReleaseService.release(request(null));
        assertEquals("SUCCESS", result.getStatus());
        assertTrue(result.getSkipped().isEmpty());
        assertEquals(1, PortStub.commands.size(), "远期采购行照常推请购单");
    }

    @Test
    @DisplayName("围栏 7：近需求落单、远需求标 FENCED，批次 PARTIAL")
    void fenceSkipsFarDueLine() {
        demand(FG, "10", NEAR);
        demand(FAR, "5", FAR_DATE);

        MrpResult plan = mrpPlanService.netDemand(from, to, 7);
        assertEquals(1, plan.getFencedCount(), "SF-FAR 在围栏外");
        // 围栏内的两行都可落单：SF-FG（自制）+ 由它展开的 SF-COMP（采购，需求日继承 SF-FG）
        assertEquals(2, plan.getReleaseableCount(), "围栏内两行可落单");

        MrpReleaseResult result = mrpReleaseService.release(request(7));

        assertEquals("PARTIAL", result.getStatus());
        assertEquals(1, result.getMakeOrders().size(), "只有 SF-FG 生成工单");
        assertEquals(1, result.getSkipped().size());
        MrpSkipLine skipped = result.getSkipped().get(0);
        assertEquals("FENCED", skipped.getReasonCode());
        assertEquals(FAR, skipped.getMaterialId());
        assertTrue(skipped.getReason().contains("超出落单围栏"), skipped.getReason());
        assertEquals(1, PortStub.commands.size());
        assertEquals(1, PortStub.commands.get(0).getLines().size(), "远期物料不进请购单");
        assertEquals(7, jdbc.queryForObject(
                "SELECT fence_days FROM mrp_release WHERE doc_no = ?", Integer.class, result.getDocNo()),
                "围栏必须落库，重试才能沿用");
        assertEquals(7, result.getFenceDays());
    }

    @Test
    @DisplayName("全部被围栏挡住：10001 且文案带数量，不产生工单也不写批次")
    void allFencedFailsWithCount() {
        demand(FAR, "5", FAR_DATE);

        BusinessException e = assertThrows(BusinessException.class,
                () -> mrpReleaseService.release(request(7)));

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("在时间围栏外"), e.getMessage());
        assertTrue(e.getMessage().contains("1 行"), e.getMessage());
        assertEquals(0, count("SELECT COUNT(*) FROM wo_order WHERE source_type = 'MRP' AND deleted = FALSE"));
        assertEquals(0, count("SELECT COUNT(*) FROM mrp_release"));
        assertTrue(PortStub.commands.isEmpty(), "被挡住的采购行不能推到 ERP");
    }

    @Test
    @DisplayName("重试沿用批次围栏：请求不带 fenceDays 时用 7 天而不是 0")
    void retryKeepsFenceFromBatch() {
        demand(FG, "10", NEAR);
        demand(FAR, "5", FAR_DATE);
        PortStub.fail = true;

        MrpReleaseRequest first = request(7);
        assertThrows(BusinessException.class, () -> mrpReleaseService.release(first));

        String docNo = jdbc.queryForObject(
                "SELECT doc_no FROM mrp_release WHERE status = 'FAILED' ORDER BY created_time DESC LIMIT 1",
                String.class);
        assertEquals(7, jdbc.queryForObject(
                "SELECT fence_days FROM mrp_release WHERE doc_no = ?", Integer.class, docNo),
                "失败批次也要留下围栏，否则重试无法沿用");

        PortStub.fail = false;
        // 第一次失败时那条推送命令也算进去了，清掉才能只断言重试这一次
        PortStub.commands.clear();
        MrpReleaseRequest retry = new MrpReleaseRequest();
        retry.setReleaseNo(docNo);
        // 故意不带 from/to/fenceDays：全部沿用批次记录
        MrpReleaseResult result = mrpReleaseService.release(retry);

        assertEquals(docNo, result.getDocNo());
        assertEquals(7, result.getFenceDays(), "重试沿用 7 天");
        assertEquals(1, PortStub.commands.size(), "只有围栏内的 SF-COMP 推到 ERP");
        assertEquals(1, PortStub.commands.get(0).getLines().size(), "远期 SF-FAR 仍被围栏挡住");
        assertTrue(result.getSkipped().stream().anyMatch(s -> "FENCED".equals(s.getReasonCode())));
    }

    // ---------------------------------------------------------------- 辅助

    private MrpReleaseRequest request(Integer fenceDays) {
        MrpReleaseRequest req = new MrpReleaseRequest();
        req.setFrom(from);
        req.setTo(to);
        req.setFenceDays(fenceDays);
        return req;
    }

    private void demand(Long materialId, String qty, LocalDate deliveryDate) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-SF-" + materialId);
        line.setItemId(materialId);
        line.setMaterialId(materialId);
        line.setMaterialCode("SF-" + materialId);
        line.setMaterialName("围栏物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        DemandStub.lines.add(line);
    }

    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getMaterialId, Function.identity()));
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    private void setSafetyStock(Long erpMaterialId, String value) {
        jdbc.update("UPDATE md_material SET safety_stock = ? WHERE erp_material_id = ?",
                new BigDecimal(value), erpMaterialId);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String safetyStock) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, new BigDecimal(safetyStock));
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

    private BomLineRequest line(Long materialId, String qty) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(BigDecimal.ZERO);
        return line;
    }

    @TestConfiguration
    static class DemandStub {

        static final List<SalesDemandLine> lines = new ArrayList<>();

        static void reset() {
            lines.clear();
        }

        @Bean
        @Primary
        SalesDemandPort stubSalesDemandPort() {
            return (from, to) -> new ArrayList<>(lines);
        }
    }

    @TestConfiguration
    static class SupplyStub {

        static final Map<Long, BigDecimal> stock = new HashMap<>();

        static void reset() {
            stock.clear();
        }

        @Bean
        @Primary
        MaterialStockSummaryPort stubStockSummaryPort() {
            return ids -> {
                Map<Long, BigDecimal> copy = new LinkedHashMap<>();
                for (Long id : ids) {
                    copy.put(id, stock.getOrDefault(id, BigDecimal.ZERO));
                }
                return copy;
            };
        }

        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return ids -> new LinkedHashMap<>();
        }
    }

    @TestConfiguration
    static class PortStub {

        static final List<RequisitionPushCommand> commands = new ArrayList<>();
        static boolean fail;

        static void reset() {
            commands.clear();
            fail = false;
        }

        @Bean
        @Primary
        PurchaseRequisitionPort stubPort() {
            return command -> {
                commands.add(command);
                if (fail) {
                    throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "模拟 ERP 不可用");
                }
                RequisitionPushResult result = new RequisitionPushResult();
                result.setBizNo("PR-SF-" + String.format("%03d", commands.size()));
                result.setExternalNo(command.getExternalNo());
                result.setStatus("SUBMITTED");
                result.setLineCount(command.getLines().size());
                result.setIdempotent(false);
                return result;
            };
        }
    }
}
