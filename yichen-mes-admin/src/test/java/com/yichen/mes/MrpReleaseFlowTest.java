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
import com.yichen.mes.execution.procurement.RequisitionPushLine;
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
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M24-C MRP 落单：净需求 → 工单草稿 + 请购单。
 *
 * <p>夹具（号段 9_991_*，勿与其它测试类复用）：
 * <pre>
 * RL-FG(成品, 有路线) ─┬─ RL-SA(半成品, BOM 无路线) ×2 ── RL-RAW1(采购) ×3
 *                      └─ RL-RAW2(采购)              ×1
 * </pre>
 * 订单 10 → 自制 RL-FG 10 / RL-SA 20，采购 RL-RAW1 60 / RL-RAW2 10。
 * RL-SA 故意不绑路线：落单时它是「数据不完整被跳过」的那一行。
 */
@Import({MrpReleaseFlowTest.DemandStub.class, MrpReleaseFlowTest.SupplyStub.class,
        MrpReleaseFlowTest.PortStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpReleaseFlowTest extends PostgresIntegrationTest {

    private static final Long FG = 9_991_001L;
    private static final Long SA = 9_991_002L;
    private static final Long RAW1 = 9_991_003L;
    private static final Long RAW2 = 9_991_004L;
    private static final Long ROUTING = 9_991_010L;

    private static final LocalDate DEMAND_DATE = LocalDate.of(2026, 12, 25);

    @Autowired
    private MrpPlanService mrpPlanService;

    @Autowired
    private MrpReleaseService mrpReleaseService;

    @Autowired
    private BomService bomService;

    private final LocalDate from = LocalDate.of(2026, 12, 19);
    private final LocalDate to = LocalDate.of(2027, 1, 18);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        PortStub.reset();

        insertMaterial(FG, "RL-FG", "落单成品");
        insertMaterial(SA, "RL-SA", "落单半成品");
        insertMaterial(RAW1, "RL-RAW1", "落单原料1");
        insertMaterial(RAW2, "RL-RAW2", "落单原料2");
        insertRouting(ROUTING, "RT-RL", FG);
        // SA 的 BOM 不绑路线：落单时该行必须被跳过，而不是整批失败
        createBom("BOM-RL-SA", SA, null, line(RAW1, "3"));
        createBom("BOM-RL-FG", FG, ROUTING, line(SA, "2"), line(RAW2, "1"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("自制件落单：生成 CREATED 工单，数量=净需求、交期=需求日 23:59:59、来源落 MRP 批次")
    void makeReleaseCreatesDraftWorkOrder() {
        demand("10");

        MrpReleaseResult result = mrpReleaseService.release(request(FG));

        assertEquals("SUCCESS", result.getStatus());
        assertEquals(1, result.getMakeOrders().size());
        assertNotNull(result.getDocNo());
        assertTrue(result.getDocNo().startsWith("MR"));

        Map<String, Object> wo = jdbc.queryForMap(
                "SELECT * FROM wo_order WHERE doc_no = ?", result.getMakeOrders().get(0).getWorkOrderNo());
        assertEquals("CREATED", wo.get("status"));
        assertEquals(0, new BigDecimal("10").compareTo((BigDecimal) wo.get("plan_qty")));
        assertEquals(dueTime(), ((Timestamp) wo.get("due_time")).toLocalDateTime());
        assertEquals("MRP", wo.get("source_type"));
        assertEquals(result.getDocNo(), wo.get("source_order_no"));
        assertEquals(FG, ((Number) wo.get("product_material_id")).longValue(), "工单物料 = 净需求行物料");
        assertEquals(ROUTING, ((Number) wo.get("routing_id")).longValue());
        assertNotNull(wo.get("bom_id"), "工单必须带 BOM");
        assertNull(wo.get("plan_start_time"), "计划开始归排程，建单不写");
        assertNull(wo.get("plan_end_time"), "计划完成归排程，建单不写");

        Map<String, Object> batch = jdbc.queryForMap(
                "SELECT * FROM mrp_release WHERE doc_no = ?", result.getDocNo());
        assertEquals("SUCCESS", batch.get("status"));
        assertEquals(1, ((Number) batch.get("make_count")).intValue());
        assertEquals(0, new BigDecimal("10").compareTo((BigDecimal) batch.get("make_qty")));
        assertTrue(PortStub.commands.isEmpty(), "只落自制件时不该调 ERP");
    }

    @Test
    @DisplayName("采购件落单：合成一张请购单，幂等键 MES-<批次号>，单价留空由 ERP 回退主数据价")
    void buyReleasePushesRequisition() {
        demand("10");

        MrpReleaseResult result = mrpReleaseService.release(request(RAW1, RAW2));

        assertEquals("SUCCESS", result.getStatus());
        assertTrue(result.getMakeOrders().isEmpty());
        assertEquals(1, PortStub.commands.size());
        RequisitionPushCommand command = PortStub.commands.get(0);
        assertEquals(result.getDocNo(), command.getDocNo());
        assertEquals("MES-" + result.getDocNo(), command.getIdempotencyKey());
        assertEquals(result.getDocNo(), command.getExternalNo());
        assertEquals(2, command.getLines().size());
        Map<Long, RequisitionPushLine> byMaterial = command.getLines().stream()
                .collect(Collectors.toMap(RequisitionPushLine::getMaterialId, Function.identity()));
        assertEquals(0, new BigDecimal("60").compareTo(byMaterial.get(RAW1).getQuantity()), "10 × 2 × 3");
        assertEquals(0, new BigDecimal("10").compareTo(byMaterial.get(RAW2).getQuantity()));
        assertNull(byMaterial.get(RAW1).getPrice(), "单价不传，避免两套定价口径");
        assertEquals("PR-STUB-001", result.getRequisitionNo());
        assertEquals(2, result.getBuyCount());
        assertEquals(0, new BigDecimal("70").compareTo(result.getBuyQty()));
    }

    @Test
    @DisplayName("全量落单：可落行建单/推送，缺路线的半成品被跳过，批次 PARTIAL")
    void skippedRowKeepsOthersGoing() {
        demand("10");

        MrpReleaseResult result = mrpReleaseService.release(request());

        assertEquals("PARTIAL", result.getStatus());
        assertEquals(1, result.getMakeOrders().size(), "只有 RL-FG 能建单");
        assertEquals(1, result.getSkipped().size());
        MrpSkipLine skip = result.getSkipped().get(0);
        assertEquals(SA, skip.getMaterialId());
        assertTrue(skip.getReason().contains("工艺路线"), "原因要点名缺路线：" + skip.getReason());
        assertEquals(1, PortStub.commands.size());

        // 落单后净需求必须被「已计划量」抵掉，否则人会反复落单
        MrpResult after = mrpPlanService.netDemand(from, to);
        MrpLine fg = byId(after.getMakeLines()).get(FG);
        assertEquals(0, new BigDecimal("10").compareTo(fg.getPlannedQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(fg.getNetQty()));
        MrpLine sa = byId(after.getMakeLines()).get(SA);
        assertEquals(0, new BigDecimal("20").compareTo(sa.getNetQty()), "被跳过的半成品缺口仍在");
        assertEquals(1, after.getPlannedCount());
    }

    @Test
    @DisplayName("已计划量只算 CREATED/SCHEDULED：RELEASED 归在制、CANCELED/COMPLETED 两边都不算")
    void plannedOnlyCountsCreatedAndScheduled() {
        demand("10");
        workOrder(9_991_101L, FG, "CREATED", "3");
        workOrder(9_991_102L, FG, "SCHEDULED", "2");
        workOrder(9_991_103L, FG, "RELEASED", "4");
        workOrder(9_991_104L, FG, "CANCELED", "6");
        workOrder(9_991_105L, FG, "COMPLETED", "8");

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine fg = byId(result.getMakeLines()).get(FG);

        assertEquals(0, new BigDecimal("5").compareTo(fg.getPlannedQty()), "3 + 2");
        assertEquals(0, new BigDecimal("4").compareTo(fg.getWipQty()), "只有 RELEASED 算在制");
        assertEquals(0, new BigDecimal("1").compareTo(fg.getNetQty()), "10 - (0 + 4 + 5)");
    }

    @Test
    @DisplayName("下达后供给无缝隙：草稿转 RELEASED，planned 归零、wip 接上，净需求仍 0")
    void plannedMovesToWipOnRelease() {
        demand("10");
        MrpReleaseResult result = mrpReleaseService.release(request(FG));
        String woNo = result.getMakeOrders().get(0).getWorkOrderNo();

        MrpLine before = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);
        assertEquals(0, new BigDecimal("10").compareTo(before.getPlannedQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(before.getWipQty()));

        jdbc.update("UPDATE wo_order SET status = 'RELEASED' WHERE doc_no = ?", woNo);

        MrpLine after = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getPlannedQty()), "下达后不算已计划");
        assertEquals(0, new BigDecimal("10").compareTo(after.getWipQty()), "转为在制");
        assertEquals(0, BigDecimal.ZERO.compareTo(after.getNetQty()), "供给总额不变，缺口仍是 0");
    }

    @Test
    @DisplayName("重复落单被挡：再点报没有可落单；工单取消后缺口恢复、可再落（新批次号）")
    void secondReleaseRejectedAndRecoversAfterCancel() {
        demand("10");
        MrpReleaseResult first = mrpReleaseService.release(request(FG));

        BusinessException twice = assertThrows(BusinessException.class,
                () -> mrpReleaseService.release(request(FG)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), twice.getCode());
        assertTrue(twice.getMessage().contains("没有可落单"));

        // 计划员取消工单 = 缺口重新暴露，必须允许再落单（快照回放会把这里锁死）
        jdbc.update("UPDATE wo_order SET status = 'CANCELED' WHERE doc_no = ?",
                first.getMakeOrders().get(0).getWorkOrderNo());
        MrpLine afterCancel = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);
        assertEquals(0, new BigDecimal("10").compareTo(afterCancel.getNetQty()), "取消后缺口恢复");

        MrpReleaseResult second = mrpReleaseService.release(request(FG));
        assertEquals("SUCCESS", second.getStatus());
        assertNotEquals(first.getDocNo(), second.getDocNo(), "另起批次号");
        assertEquals(1, second.getMakeOrders().size());
    }

    @Test
    @DisplayName("在途未知：采购行跳过并点名原因，自制件照常落单")
    void unknownInTransitSkipsBuyRows() {
        demand("10");
        SupplyStub.inTransitFails = true;

        MrpReleaseResult result = mrpReleaseService.release(request());

        assertEquals("PARTIAL", result.getStatus());
        assertEquals(1, result.getMakeOrders().size(), "自制件不受在途影响");
        assertTrue(PortStub.commands.isEmpty(), "在途未知时不推请购单，否则可能重复下单");
        List<MrpSkipLine> buys = result.getSkipped().stream()
                .filter(s -> "BUY".equals(s.getKind())).toList();
        assertEquals(2, buys.size());
        assertTrue(buys.get(0).getReason().contains("在途"), buys.get(0).getReason());
    }

    @Test
    @DisplayName("库存未知：一律不落单（未知不能当 0，否则会把已有库存再买一遍）")
    void unknownStockRejectsRelease() {
        demand("10");
        SupplyStub.stockUnknown = true;

        BusinessException ex = assertThrows(BusinessException.class,
                () -> mrpReleaseService.release(request()));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("没有可落单"));
        assertEquals(0, countMrpWorkOrders(), "不能建任何工单");
        assertEquals(0, count("SELECT COUNT(*) FROM mrp_release"), "拒绝时不写批次");
    }

    @Test
    @DisplayName("推送失败整批回滚：工单不落库、批次记 FAILED；同批次号重试成功且复用单号")
    void pushFailureRollsBackThenRetrySucceeds() {
        demand("10");
        PortStub.fail = true;

        BusinessException ex = assertThrows(BusinessException.class,
                () -> mrpReleaseService.release(request()));
        assertEquals(ErrorCode.ERP_UNAVAILABLE.getCode(), ex.getCode());
        assertEquals(0, countMrpWorkOrders(), "请购单推不出去，工单要一起回滚");
        Map<String, Object> failed = jdbc.queryForMap(
                "SELECT * FROM mrp_release WHERE status = 'FAILED' ORDER BY created_time DESC LIMIT 1");
        String docNo = (String) failed.get("doc_no");
        assertNotNull(docNo);
        assertTrue(((String) failed.get("error_msg")).contains("模拟 ERP 不可用"));

        PortStub.fail = false;
        MrpReleaseRequest retry = request();
        retry.setReleaseNo(docNo);
        MrpReleaseResult result = mrpReleaseService.release(retry);

        assertEquals(docNo, result.getDocNo(), "重试必须复用批次号，否则 ERP 会重复建请购单");
        assertEquals("PARTIAL", result.getStatus(), "半成品仍因缺路线被跳过");
        assertEquals(1, result.getMakeOrders().size());
        assertEquals(2, PortStub.commands.size(), "一次失败一次成功，两次都打到端口");
        assertEquals(docNo, PortStub.commands.get(1).getDocNo(), "重试复用同一批次号");
        assertEquals(PortStub.commands.get(0).getIdempotencyKey(),
                PortStub.commands.get(1).getIdempotencyKey(), "两次幂等键必须一致，ERP 才不会重复建单");
        Map<String, Object> ok = jdbc.queryForMap("SELECT * FROM mrp_release WHERE doc_no = ?", docNo);
        assertEquals("PARTIAL", ok.get("status"));
        assertEquals(1, ((Number) ok.get("make_count")).intValue());
        assertNotNull(ok.get("requisition_no"));
    }

    @Test
    @DisplayName("批次列表：最近批次按时间倒序，含状态与单号串")
    void listsRecentBatches() {
        demand("10");
        MrpReleaseResult first = mrpReleaseService.release(request(FG));
        jdbc.update("UPDATE wo_order SET status = 'CANCELED' WHERE doc_no = ?",
                first.getMakeOrders().get(0).getWorkOrderNo());
        MrpReleaseResult second = mrpReleaseService.release(request(FG));

        List<Map<String, Object>> rows = mrpReleaseService.recent(10).stream()
                .map(v -> Map.<String, Object>of("docNo", v.getDocNo(), "status", v.getStatus()))
                .toList();
        assertEquals(2, rows.size());
        assertEquals(second.getDocNo(), rows.get(0).get("docNo"), "新的在前");
        assertEquals(first.getDocNo(), rows.get(1).get("docNo"));
        assertTrue(allBatchesHaveWorkOrderNos());
    }

    // ---------------------------------------------------------------- 辅助

    private MrpReleaseRequest request(Long... materialIds) {
        MrpReleaseRequest req = new MrpReleaseRequest();
        req.setFrom(from);
        req.setTo(to);
        if (materialIds != null && materialIds.length > 0) {
            req.setMaterialIds(List.of(materialIds));
        }
        return req;
    }

    private void demand(String qty) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-RL-001");
        line.setItemId(1L);
        line.setMaterialId(FG);
        line.setMaterialCode("RL-FG");
        line.setMaterialName("落单成品");
        line.setUnit("台");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(DEMAND_DATE);
        DemandStub.lines.add(line);
        SupplyStub.stock.clear();
    }

    private LocalDateTime dueTime() {
        return DEMAND_DATE.atTime(23, 59, 59);
    }

    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getMaterialId, Function.identity()));
    }

    private long countMrpWorkOrders() {
        return count("SELECT COUNT(*) FROM wo_order WHERE source_type = 'MRP' AND deleted = FALSE");
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    private boolean allBatchesHaveWorkOrderNos() {
        Long missing = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mrp_release WHERE (work_order_nos IS NULL OR work_order_nos = '') "
                        + "AND make_count > 0", Long.class);
        return missing == null || missing == 0;
    }

    private void workOrder(Long id, Long materialId, String status, String plan) {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, product_material_id, routing_id, plan_qty, "
                        + "produced_qty, scrap_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, 0, 0, ?, 0, FALSE)",
                id, "WO-RL-" + id, materialId, ROUTING, new BigDecimal(plan), status);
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

    private void insertRouting(Long id, String code, Long productId) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '1.0', ?, 'ACTIVE', 0, FALSE)",
                id, "RT" + id, code, code, productId);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 10, 'OP10', '加工', 0, FALSE)",
                id + 100, "OP" + (id + 100), id);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, version, deleted) VALUES (?, 1, ?, ?, ?, '件', 1, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name);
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
        static boolean stockUnknown;
        static boolean inTransitFails;

        static void reset() {
            stock.clear();
            stockUnknown = false;
            inTransitFails = false;
        }

        @Bean
        @Primary
        MaterialStockSummaryPort stubStockSummaryPort() {
            return ids -> {
                if (stockUnknown) {
                    return null;
                }
                Map<Long, BigDecimal> copy = new LinkedHashMap<>();
                for (Long id : ids) {
                    if (stock.containsKey(id)) {
                        copy.put(id, stock.get(id));
                    }
                }
                return copy;
            };
        }

        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return ids -> {
                if (inTransitFails) {
                    throw new IllegalStateException("ERP 在途查询超时（测试模拟）");
                }
                return new LinkedHashMap<>();
            };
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
                result.setBizNo("PR-STUB-" + String.format("%03d", commands.size()));
                result.setExternalNo(command.getExternalNo());
                result.setStatus("SUBMITTED");
                result.setLineCount(command.getLines().size());
                result.setIdempotent(false);
                return result;
            };
        }
    }
}
