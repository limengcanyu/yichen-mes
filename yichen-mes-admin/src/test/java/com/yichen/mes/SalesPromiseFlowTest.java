package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.SalesOpenItemView;
import com.yichen.mes.execution.dto.SalesPromiseRequest;
import com.yichen.mes.execution.service.SalesPromiseService;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import com.yichen.mes.execution.stock.SalesPromiseLine;
import com.yichen.mes.execution.stock.SalesPromiseResult;
import com.yichen.mes.execution.stock.SalesPromiseWritePort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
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
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M28 销售承诺：待交行透传 + 承诺日写回 ERP。
 *
 * <p>要守住的三条（改动前对照 {@code docs/sales-promise-writeback-design.md}）：
 * <ul>
 *   <li><b>ERP 不可用不能变成空列表</b>：空列表会被读成「订单都交完了」，计划员据此不排产；</li>
 *   <li><b>写失败必须抛</b>：写没写进去是二值事实，吞掉异常会让页面显示「已承诺」而 ERP 里什么都没有；</li>
 *   <li><b>幂等键按「分钟 + 内容指纹」</b>：同一次点击的自动重试复用同键，换内容换键。</li>
 * </ul>
 *
 * <p>号段 9_997_*（9_996_* 是 M27 ATP 的、9_995_* 是 M26 RCCP 的，别复用）。
 */
@Import({SalesPromiseFlowTest.DemandStub.class, SalesPromiseFlowTest.WriteStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SalesPromiseFlowTest extends PostgresIntegrationTest {

    private static final long ERP_MATERIAL = 9_997_001L;
    private static final long ERP_MATERIAL_UNSYNCED = 9_997_999L;
    /** md_material 的本地 id 规则与 AtpCheckFlowTest 一致：erpMaterialId + 1 */
    private static final long LOCAL_MATERIAL = ERP_MATERIAL + 1;

    @Autowired
    private SalesPromiseService salesPromiseService;

    private final LocalDate today = LocalDate.now();

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        WriteStub.reset();
        jdbc.update("DELETE FROM md_material WHERE erp_material_id BETWEEN 999700000 AND 999799999");
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, lead_time_days, version, deleted) "
                        + "VALUES (?, 1, ?, 'PROMISE-M1', '承诺测试物料', '件', 1, 0, 0, 0, FALSE)",
                LOCAL_MATERIAL, ERP_MATERIAL);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ================================================================ 待交行

    @Test
    @DisplayName("待交行带上已有承诺日与 MES 物料映射（写回按钮要靠 materialId 才能算交期）")
    void openItemsCarriesPromiseAndMapping() {
        SalesDemandLine line = demand(ERP_MATERIAL, "10", today.plusDays(3));
        line.setPromisedDate(today.plusDays(5));
        DemandStub.lines.add(line);

        List<SalesOpenItemView> views = salesPromiseService.openItems();

        assertEquals(1, views.size());
        SalesOpenItemView v = views.get(0);
        // MES 全域 materialId = ERP 物料 id：页面要把它原样喂回 /atp/check，
        // 一旦换成 md_material.id，ATP 按错 id 查库存，结论会变成「窗口内给不出」
        assertEquals(ERP_MATERIAL, v.getMaterialId(), "materialId 必须是 ERP 物料 id（不能换成本地雪花 id）");
        assertTrue(v.getMapped());
        assertEquals(today.plusDays(5), v.getPromisedDate());
        assertEquals(today.plusDays(3), v.getDeliveryDate());
        assertEquals("SO-M28-1", v.getOrderNo());
    }

    @Test
    @DisplayName("物料没同步到 MES：mapped=false（页面禁用算交期），id 仍是 ERP id 便于排查")
    void unmappedMaterialMarked() {
        DemandStub.lines.add(demand(ERP_MATERIAL_UNSYNCED, "5", today.plusDays(1)));

        SalesOpenItemView v = salesPromiseService.openItems().get(0);

        assertFalse(v.getMapped());
        assertEquals(ERP_MATERIAL_UNSYNCED, v.getErpMaterialId());
        assertEquals(ERP_MATERIAL_UNSYNCED, v.getMaterialId(), "未同步也不换 id：按 id 域统一才不会有第二个口径");
    }

    @Test
    @DisplayName("ERP 不可用抛 40001，不返回空列表（空列表等于告诉计划员「订单都交完了」）")
    void erpDownIsNotAnEmptyList() {
        DemandStub.available = false;

        BusinessException ex = assertThrows(BusinessException.class, () -> salesPromiseService.openItems());
        assertEquals(ErrorCode.ERP_UNAVAILABLE.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("多行按要求日升序排列（计划员先看最紧的单）")
    void openItemsSortedByRequestDate() {
        DemandStub.lines.add(demand(ERP_MATERIAL, "10", today.plusDays(9)));
        SalesDemandLine early = demand(ERP_MATERIAL, "3", today.plusDays(1));
        early.setOrderNo("SO-M28-EARLY");
        DemandStub.lines.add(early);

        List<SalesOpenItemView> views = salesPromiseService.openItems();

        assertEquals("SO-M28-EARLY", views.get(0).getOrderNo());
    }

    // ================================================================ 写回

    @Test
    @DisplayName("写回走端口：承诺日原样传出，幂等键前缀/指纹格式正确")
    void promiseWritesThroughPort() {
        SalesPromiseResult result = salesPromiseService.promise(request(promise(101L, today.plusDays(4))));

        assertEquals(1, result.getAccepted());
        assertEquals(1, WriteStub.calls.size());
        assertEquals(today.plusDays(4), WriteStub.lastLines().get(0).getPromisedDate());
        assertTrue(Pattern.matches("MES-PROMISE-\\d{12}-[0-9a-f]{8}", WriteStub.lastKey()),
                "幂等键应为 MES-PROMISE-<分钟>-<8 位指纹>，实际：" + WriteStub.lastKey());
    }

    @Test
    @DisplayName("同内容重复提交复用同一个幂等键（ERP 侧直接回放，不会写两次）")
    void idemKeyStableForSameContent() {
        salesPromiseService.promise(request(promise(101L, today.plusDays(4))));
        salesPromiseService.promise(request(promise(101L, today.plusDays(4))));

        assertEquals(2, WriteStub.keys.size());
        assertEquals(WriteStub.keys.get(0), WriteStub.keys.get(1));
    }

    @Test
    @DisplayName("写回失败原样抛出（静默成功会让销售以为已经答复客户）")
    void writeFailurePropagates() {
        WriteStub.failure = new ErpCallException(30002, "ERP 返回错误：第 1 行已交完，无需承诺", false);

        ErpCallException ex = assertThrows(ErpCallException.class,
                () -> salesPromiseService.promise(request(promise(101L, today.plusDays(4)))));
        assertTrue(ex.getMessage().contains("已交完"), ex.getMessage());
    }

    // ================================================================ 校验

    @Test
    @DisplayName("空行、超 50 行、过去日期、重复明细都被拒（且不触碰 ERP）")
    void validationRejectsBadRequests() {
        BusinessException empty = assertThrows(BusinessException.class,
                () -> salesPromiseService.promise(new SalesPromiseRequest()));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), empty.getCode());

        SalesPromiseRequest tooMany = new SalesPromiseRequest();
        List<SalesPromiseRequest.Line> lines = new ArrayList<>();
        for (long i = 1; i <= 51; i++) {
            lines.add(promise(i, today.plusDays(2)));
        }
        tooMany.setItems(lines);
        assertThrows(BusinessException.class, () -> salesPromiseService.promise(tooMany));

        BusinessException past = assertThrows(BusinessException.class,
                () -> salesPromiseService.promise(request(promise(101L, today.minusDays(1)))));
        assertTrue(past.getMessage().contains("早于今天"), past.getMessage());

        BusinessException dup = assertThrows(BusinessException.class,
                () -> salesPromiseService.promise(request(promise(101L, today.plusDays(2)),
                        promise(101L, today.plusDays(3)))));
        assertTrue(dup.getMessage().contains("重复"), dup.getMessage());

        assertTrue(WriteStub.calls.isEmpty(), "校验不过就绝不能调 ERP");
    }

    // ================================================================ 夹具

    private SalesDemandLine demand(Long erpMaterialId, String qty, LocalDate deliveryDate) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-M28-1");
        line.setItemId(101L);
        line.setMaterialId(erpMaterialId);
        line.setMaterialCode("PROMISE-M1");
        line.setMaterialName("承诺测试物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        line.setDateFallback(false);
        return line;
    }

    private SalesPromiseRequest.Line promise(Long itemId, LocalDate date) {
        SalesPromiseRequest.Line line = new SalesPromiseRequest.Line();
        line.setItemId(itemId);
        line.setPromisedDate(date);
        return line;
    }

    private SalesPromiseRequest request(SalesPromiseRequest.Line... lines) {
        SalesPromiseRequest req = new SalesPromiseRequest();
        req.setItems(List.of(lines));
        return req;
    }

    @TestConfiguration
    static class DemandStub {

        static final List<SalesDemandLine> lines = new ArrayList<>();
        /** false = 模拟 ERP 不可用（端口约定返回 null） */
        static boolean available = true;

        static void reset() {
            lines.clear();
            available = true;
        }

        @Bean
        @Primary
        SalesDemandPort stubSalesDemandPort() {
            return (from, to) -> available ? new ArrayList<>(lines) : null;
        }
    }

    @TestConfiguration
    static class WriteStub {

        static final List<List<SalesPromiseLine>> calls = new ArrayList<>();
        static final List<String> keys = new ArrayList<>();
        static RuntimeException failure;

        static void reset() {
            calls.clear();
            keys.clear();
            failure = null;
        }

        static List<SalesPromiseLine> lastLines() {
            return calls.get(calls.size() - 1);
        }

        static String lastKey() {
            return keys.get(keys.size() - 1);
        }

        @Bean
        @Primary
        SalesPromiseWritePort stubSalesPromiseWritePort() {
            return (idempotencyKey, lines) -> {
                keys.add(idempotencyKey);
                calls.add(new ArrayList<>(lines));
                if (failure != null) {
                    throw failure;
                }
                SalesPromiseResult result = new SalesPromiseResult();
                result.setAccepted(lines.size());
                List<SalesPromiseResult.Item> items = new ArrayList<>();
                for (SalesPromiseLine line : lines) {
                    SalesPromiseResult.Item item = new SalesPromiseResult.Item();
                    item.setItemId(line.getItemId());
                    item.setOrderNo("SO-M28-1");
                    item.setPromisedDate(line.getPromisedDate());
                    item.setDeliveryDate(LocalDate.now().plusDays(1));
                    item.setLateVsRequest(true);
                    items.add(item);
                }
                result.setItems(items);
                return result;
            };
        }
    }
}
