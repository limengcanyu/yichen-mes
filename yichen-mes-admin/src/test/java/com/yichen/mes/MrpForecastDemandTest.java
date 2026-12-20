package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.MrpDemandConsumption;
import com.yichen.mes.execution.dto.MrpDemandRequest;
import com.yichen.mes.execution.dto.MrpDemandView;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.entity.MrpDemand;
import com.yichen.mes.execution.service.MrpDemandService;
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
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M25：预测 / 独立需求进 MRP，销售订单实时冲销预测。
 *
 * <p>核心语义：<b>销售订单永远全额进需求，冲销只减少预测</b>。所以「预测 100、销售 60 同日」
 * 的需求 = 60（销售）+ 40（预测剩余）= 100，不是 60。
 *
 * <p>夹具号段 {@code 9_993_*}；日期全部相对 {@code LocalDate.now()}（硬编码会在跑测试那天之后失效）。
 */
@Import(MrpForecastDemandTest.DemandStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpForecastDemandTest extends PostgresIntegrationTest {

    private static final Long BUY = 9_993_001L;

    private static final LocalDate NEAR = LocalDate.now().plusDays(3);

    private static final LocalDate MID = LocalDate.now().plusDays(6);

    private static final LocalDate FAR = LocalDate.now().plusDays(60);

    @Autowired
    private MrpPlanService mrpPlanService;

    @Autowired
    private MrpDemandService demandService;

    private final LocalDate from = LocalDate.now();

    private final LocalDate to = LocalDate.now().plusDays(30);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        insertMaterial();
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    @Test
    @DisplayName("只有预测：按 (物料, 需求日) 进需求，来源单号是 FC")
    void forecastAloneEntersDemand() {
        MrpDemandView fc = createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", true);

        MrpResult result = mrpPlanService.salesDemand(from, to);
        MrpLine row = byDate(result.getBuyLines()).get(NEAR);

        assertEquals(0, new BigDecimal("100").compareTo(row.getDemandQty()));
        assertTrue(row.getOrderNos().contains(fc.getDocNo()), "来源订单列要能看到 FC 单号");
        assertEquals(1, result.getForecastLineCount());
        assertEquals(0, result.getIndependentLineCount());
        assertEquals(0, result.getForecastConsumedQty().signum());
        assertEquals(0, new BigDecimal("100").compareTo(result.getForecastRemainingQty()));
        assertEquals(0, result.getOrderCount(), "FC 单号不计入销售订单张数");
    }

    @Test
    @DisplayName("独立需求不参与冲销：销售与独立需求全额相加")
    void independentDemandIsNeverConsumed() {
        createDemand(MrpDemand.TYPE_INDEPENDENT, NEAR, "40", true);
        sale("SO-FD-1", NEAR, "60");

        MrpResult result = mrpPlanService.salesDemand(from, to);
        MrpLine row = byDate(result.getBuyLines()).get(NEAR);

        assertEquals(0, new BigDecimal("100").compareTo(row.getDemandQty()), "40 + 60");
        assertEquals(1, result.getIndependentLineCount());
        assertEquals(0, result.getForecastLineCount());
        assertEquals(0, result.getForecastConsumedQty().signum(), "独立需求不被冲销");
    }

    @Test
    @DisplayName("同日销售冲销预测：需求 = 销售 + 预测剩余，冲销量单独统计")
    void sameDaySaleConsumesForecast() {
        MrpDemandView fc = createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", true);
        sale("SO-FD-2", NEAR, "60");

        MrpResult result = mrpPlanService.salesDemand(from, to);
        MrpLine row = byDate(result.getBuyLines()).get(NEAR);

        assertEquals(0, new BigDecimal("100").compareTo(row.getDemandQty()),
                "60 销售 + 40 预测剩余；销售单本身不因冲销而减少");
        assertTrue(row.getOrderNos().contains("SO-FD-2"));
        assertTrue(row.getOrderNos().contains(fc.getDocNo()), "剩余预测仍要留 FC 来源");
        assertEquals(0, new BigDecimal("60").compareTo(result.getForecastConsumedQty()));
        assertEquals(0, new BigDecimal("40").compareTo(result.getForecastRemainingQty()));
    }

    @Test
    @DisplayName("预测被冲光：既不进需求，也不产生空行")
    void fullyConsumedForecastDisappears() {
        createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", true);
        sale("SO-FD-3", NEAR, "100");

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(1, result.getBuyLines().size(), "只有销售那一行，预测不额外开行");
        assertEquals(0, new BigDecimal("100").compareTo(result.getBuyLines().get(0).getDemandQty()));
        assertEquals(0, result.getForecastRemainingQty().signum());
        assertEquals(0, new BigDecimal("100").compareTo(result.getForecastConsumedQty()));
    }

    @Test
    @DisplayName("窗口边界：差 7 天冲，差 8 天不冲")
    void consumeWindowBoundary() {
        createDemand(MrpDemand.TYPE_FORECAST, NEAR.plusDays(7), "50", true);
        createDemand(MrpDemand.TYPE_FORECAST, NEAR.plusDays(8), "70", true);
        sale("SO-FD-4", NEAR, "50");

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(0, new BigDecimal("50").compareTo(result.getForecastConsumedQty()), "只冲 7 天那条");
        assertEquals(0, new BigDecimal("70").compareTo(result.getForecastRemainingQty()));
        // 差 8 天的仍应作为需求出现
        assertTrue(byDate(result.getBuyLines()).containsKey(NEAR.plusDays(8)));
    }

    @Test
    @DisplayName("只有 ACTIVE 进需求：草稿与作废都不算")
    void onlyActiveEntersDemand() {
        createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", false);
        MrpDemandView cancelled = createDemand(MrpDemand.TYPE_FORECAST, MID, "50", true);
        demandService.cancel(cancelled.getId());

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(0, result.getForecastLineCount());
        assertEquals(0, result.getLineCount(), "没有任何行进入需求");
    }

    @Test
    @DisplayName("窗口外的预测：不进需求，也不被窗口内的销售冲销")
    void outsideWindowNeitherEntersNorConsumed() {
        createDemand(MrpDemand.TYPE_FORECAST, FAR, "100", true);
        sale("SO-FD-5", NEAR, "80");

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(0, result.getForecastLineCount(), "需求日在 [from,to] 外，不参与本次计算");
        assertEquals(0, result.getForecastConsumedQty().signum());
        assertEquals(1, result.getBuyLines().size());
        assertEquals(0, new BigDecimal("80").compareTo(result.getBuyLines().get(0).getDemandQty()));
    }

    @Test
    @DisplayName("一条预测被两张销售单合冲，超出部分照常进需求")
    void oneForecastConsumedByTwoSales() {
        createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", true);
        sale("SO-FD-6", NEAR, "60");
        sale("SO-FD-7", NEAR, "80");

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(0, new BigDecimal("100").compareTo(result.getForecastConsumedQty()), "最多冲掉预测总量");
        assertEquals(0, result.getForecastRemainingQty().signum());
        assertEquals(0, new BigDecimal("140").compareTo(byDate(result.getBuyLines()).get(NEAR).getDemandQty()),
                "两张销售单各 60/80 全额进需求，预测已冲光不再补量");
    }

    @Test
    @DisplayName("统计自证：冲销 + 剩余 = 窗口内生效预测总量")
    void consumptionPlusRemainingIsTotal() {
        createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", true);
        createDemand(MrpDemand.TYPE_FORECAST, MID, "50", true);
        sale("SO-FD-8", NEAR, "30");

        MrpResult result = mrpPlanService.salesDemand(from, to);

        assertEquals(2, result.getForecastLineCount());
        BigDecimal total = result.getForecastConsumedQty().add(result.getForecastRemainingQty());
        assertEquals(0, new BigDecimal("150").compareTo(total));
        assertEquals(0, new BigDecimal("30").compareTo(result.getForecastConsumedQty()));
    }

    @Test
    @DisplayName("冲销预览与 MRP 同口径（同一算法，数字必须一致）")
    void previewMatchesMrp() {
        MrpDemandView fc = createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", true);
        sale("SO-FD-9", NEAR, "60");

        MrpResult result = mrpPlanService.salesDemand(from, to);
        MrpDemandConsumption preview = demandService.consumption(fc.getId());

        assertEquals(0, preview.getConsumedQty().compareTo(result.getForecastConsumedQty()));
        assertEquals(0, preview.getRemainingQty().compareTo(result.getForecastRemainingQty()));
        assertEquals(1, preview.getHits().size());
        assertEquals("SO-FD-9", preview.getHits().get(0).getOrderNo());
        assertEquals(7, preview.getConsumeDays().intValue(), "默认窗口 7 天");
    }

    @Test
    @DisplayName("单号：同日流水递增，删除草稿后不复用（逻辑删除不能撞唯一索引）")
    void docNoIncrementsAndSurvivesDelete() {
        MrpDemandView first = createDemand(MrpDemand.TYPE_FORECAST, NEAR, "10", false);
        MrpDemandView second = createDemand(MrpDemand.TYPE_FORECAST, NEAR, "10", false);
        assertNotEquals(first.getDocNo(), second.getDocNo());

        demandService.delete(first.getId());
        MrpDemandView third = createDemand(MrpDemand.TYPE_FORECAST, NEAR, "10", false);

        assertTrue(third.getDocNo().endsWith("-003"), "删掉 001 后新单必须是 003，实际 " + third.getDocNo());

        MrpDemandView ir = createDemand(MrpDemand.TYPE_INDEPENDENT, NEAR, "10", false);
        assertTrue(ir.getDocNo().startsWith("IR"), "独立需求单号前缀 IR，实际 " + ir.getDocNo());
    }

    @Test
    @DisplayName("状态机：生效后不能改单，作废不能重复")
    void stateMachineGuards() {
        MrpDemandView fc = createDemand(MrpDemand.TYPE_FORECAST, NEAR, "100", true);

        MrpDemandRequest req = new MrpDemandRequest();
        req.setMaterialId(BUY);
        req.setDemandDate(NEAR);
        req.setQuantity(new BigDecimal("120"));
        BusinessException updateError = assertThrows(BusinessException.class,
                () -> demandService.update(fc.getId(), req));
        assertTrue(updateError.getMessage().contains("只有草稿"), updateError.getMessage());

        demandService.cancel(fc.getId());
        BusinessException cancelError = assertThrows(BusinessException.class,
                () -> demandService.cancel(fc.getId()));
        assertTrue(cancelError.getMessage().contains("已作废"), cancelError.getMessage());
    }

    // ---------------------------------------------------------------- 辅助

    private MrpDemandView createDemand(String type, LocalDate date, String qty, boolean activate) {
        MrpDemandRequest req = new MrpDemandRequest();
        req.setDemandType(type);
        req.setMaterialId(BUY);
        req.setDemandDate(date);
        req.setQuantity(new BigDecimal(qty));
        req.setRemark("测试");
        MrpDemandView view = demandService.create(req);
        if (activate) {
            demandService.activate(view.getId());
        }
        return view;
    }

    private void sale(String orderNo, LocalDate date, String qty) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo(orderNo);
        line.setItemId(BUY);
        line.setMaterialId(BUY);
        line.setMaterialCode("FD-BUY");
        line.setMaterialName("预测冲销物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(date);
        DemandStub.lines.add(line);
    }

    private Map<LocalDate, MrpLine> byDate(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getEarliestDate, Function.identity()));
    }

    private void insertMaterial() {
        jdbc.update("DELETE FROM mrp_demand WHERE material_id = ?", BUY);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id = ?", BUY);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, version, deleted) "
                        + "VALUES (?, 1, ?, 'FD-BUY', '预测冲销物料', '件', 1, 0, 0, FALSE)",
                BUY + 1, BUY);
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
}
