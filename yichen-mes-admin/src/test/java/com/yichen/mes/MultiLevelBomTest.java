package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomExplodeLine;
import com.yichen.mes.base.dto.BomExplodeResult;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.SubOrderItem;
import com.yichen.mes.execution.dto.SubOrderResult;
import com.yichen.mes.execution.entity.WorkOrder;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10-B 多级 BOM 展开 + 半成品子工单。
 * <p>夹具结构（号段 9_910_*，勿与其它测试类复用）：
 * <pre>
 * ROOT(整机) ─┬─ SUB(半成品)   ×2 损耗10%  ─── BOLT   ×4 损耗5%
 *             ├─ SHELL2(自制)  ×1           ─── SUB2   ×1         ─── WASHER ×3
 *             └─ LABEL(采购)   ×1
 * </pre>
 * 展开 10 台：SUB=22 / BOLT=92.4 / SHELL2=10 / SUB2=10 / WASHER=30 / LABEL=10，最深 3 层。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(MultiLevelBomTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MultiLevelBomTest {

    private static final Long ROOT = 9_910_001L;
    private static final Long SUB = 9_910_002L;
    private static final Long BOLT = 9_910_003L;
    private static final Long LABEL = 9_910_004L;
    private static final Long SHELL2 = 9_910_005L;
    private static final Long SUB2 = 9_910_006L;
    private static final Long WASHER = 9_910_007L;

    private static final Long RT_ROOT = 9_910_010L;
    private static final Long RT_SUB = 9_910_011L;
    private static final Long RT_SHELL2 = 9_910_012L;
    private static final Long RT_SUB2 = 9_910_013L;

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private JdbcTemplate jdbc;

    private Long rootBomId;
    private Long subBomId;
    private Long shell2BomId;
    private Long sub2BomId;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM wo_backflush");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE routing_id IN (?,?,?,?)", RT_ROOT, RT_SUB, RT_SHELL2, RT_SUB2);
        jdbc.update("DELETE FROM base_routing WHERE id IN (?,?,?,?)", RT_ROOT, RT_SUB, RT_SHELL2, RT_SUB2);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?,?,?,?,?)",
                ROOT, SUB, BOLT, LABEL, SHELL2, SUB2, WASHER);

        insertMaterial(ROOT, "ML-ROOT", "整机", "台");
        insertMaterial(SUB, "ML-SUB", "半成品总成", "件");
        insertMaterial(BOLT, "ML-BOLT", "螺栓", "件");
        insertMaterial(LABEL, "ML-LABEL", "铭牌", "件");
        insertMaterial(SHELL2, "ML-SHELL2", "机壳组件", "件");
        insertMaterial(SUB2, "ML-SUB2", "壳体内衬", "件");
        insertMaterial(WASHER, "ML-WASHER", "垫圈", "件");

        insertRouting(RT_ROOT, "RT-ML-ROOT", ROOT, 9_910_020L);
        insertRouting(RT_SUB, "RT-ML-SUB", SUB, 9_910_021L);
        insertRouting(RT_SHELL2, "RT-ML-SHELL2", SHELL2, 9_910_022L);
        insertRouting(RT_SUB2, "RT-ML-SUB2", SUB2, 9_910_023L);

        sub2BomId = createBom("BOM-ML-SUB2", SUB2, RT_SUB2, line(WASHER, "3", "0"));
        shell2BomId = createBom("BOM-ML-SHELL2", SHELL2, RT_SHELL2, line(SUB2, "1", "0"));
        subBomId = createBom("BOM-ML-SUB", SUB, RT_SUB, line(BOLT, "4", "0.05"));
        rootBomId = createBom("BOM-ML-ROOT", ROOT, RT_ROOT,
                line(SUB, "2", "0.1"), line(SHELL2, "1", "0"), line(LABEL, "1", "0"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("两级数量正确，损耗逐层累乘")
    void explodeTwoLevelsWithCumulativeLoss() {
        BomExplodeResult result = bomService.explode(rootBomId, new BigDecimal("10"));

        Map<String, BomExplodeLine> byCode = byCode(result);
        // 10 × 2 × 1.1 = 22；22 × 4 × 1.05 = 92.4
        assertEquals(0, byCode.get("ML-SUB").getDemandQty().compareTo(new BigDecimal("22.0000")));
        assertEquals(0, byCode.get("ML-BOLT").getDemandQty().compareTo(new BigDecimal("92.4000")));
        assertEquals(0, byCode.get("ML-LABEL").getDemandQty().compareTo(new BigDecimal("10.0000")));
        assertEquals(1, byCode.get("ML-SUB").getLevel());
        assertEquals(2, byCode.get("ML-BOLT").getLevel());
        assertEquals(result.getRootMaterialCode() + " > ML-SUB > ML-BOLT",
                byCode.get("ML-BOLT").getPath());
        assertEquals(3, result.getMaxLevel());
    }

    @Test
    @DisplayName("三级展开：层级、路径与自制/采购判定")
    void explodeThreeLevels() {
        BomExplodeResult result = bomService.explode(rootBomId, new BigDecimal("10"));
        Map<String, BomExplodeLine> byCode = byCode(result);

        assertEquals("MAKE", byCode.get("ML-SUB").getMakeOrBuy());
        assertEquals("MAKE", byCode.get("ML-SHELL2").getMakeOrBuy());
        assertEquals("MAKE", byCode.get("ML-SUB2").getMakeOrBuy());
        assertEquals("BUY", byCode.get("ML-BOLT").getMakeOrBuy());
        assertEquals("BUY", byCode.get("ML-WASHER").getMakeOrBuy());
        assertEquals("BUY", byCode.get("ML-LABEL").getMakeOrBuy());

        assertEquals(3, byCode.get("ML-WASHER").getLevel());
        assertEquals(0, byCode.get("ML-WASHER").getDemandQty().compareTo(new BigDecimal("30.0000")));
        assertEquals(subBomId, byCode.get("ML-SUB").getBomId());
        assertEquals(RT_SUB, byCode.get("ML-SUB").getRoutingId());
        assertNull(byCode.get("ML-BOLT").getBomId(), "采购件没有 BOM");
        assertTrue(byCode.get("ML-WASHER").getPath().endsWith("ML-SHELL2 > ML-SUB2 > ML-WASHER"),
                byCode.get("ML-WASHER").getPath());
    }

    @Test
    @DisplayName("存量数据成环：展开抛 30030")
    void explodeRejectsCycle() {
        // 绕过保存期校验直接改库，模拟历史脏数据
        jdbc.update("INSERT INTO base_bom_line (id, tenant_id, bom_id, line_no, component_material_id, qty_per, "
                        + "loss_rate, is_key, backflush, status, version, deleted) "
                        + "VALUES (9910999, 1, ?, 90, ?, 1, 0, FALSE, FALSE, 'ACTIVE', 0, FALSE)",
                sub2BomId, ROOT);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> bomService.explode(rootBomId, BigDecimal.ONE));
        assertEquals(30030, ex.getCode());
        assertTrue(ex.getMessage().contains("成环"), ex.getMessage());
    }

    @Test
    @DisplayName("生成子工单：数量、层级、父子、BOM 与路线继承")
    void generateSubOrders() {
        WorkOrder root = createRootOrder("10");
        SubOrderResult result = workOrderService.explodeSubOrders(root.getId(), false);
        assertEquals(3, result.getCreated().size(), "SUB / SHELL2 / SUB2 各一张");
        assertEquals(0, result.getReused().size());
        assertEquals(0, result.getSkipped().size());
        assertEquals(2, result.getMaxLevel());

        Map<String, SubOrderItem> byCode = new HashMap<>();
        result.getCreated().forEach(i -> byCode.put(i.getMaterialCode(), i));

        assertEquals(0, byCode.get("ML-SUB").getPlanQty().compareTo(new BigDecimal("22.0000")));
        assertEquals(1, byCode.get("ML-SUB").getBomLevel());
        assertEquals(subBomId, byCode.get("ML-SUB").getBomId());
        assertEquals(RT_SUB, byCode.get("ML-SUB").getRoutingId());

        assertEquals(2, byCode.get("ML-SUB2").getBomLevel());
        assertEquals(0, byCode.get("ML-SUB2").getPlanQty().compareTo(new BigDecimal("10.0000")));

        // 父子链：SUB 的父是根工单，SUB2 的父是 SHELL2 子单
        Long subOrderId = byCode.get("ML-SUB").getOrderId();
        Long shell2OrderId = byCode.get("ML-SHELL2").getOrderId();
        Long sub2OrderId = byCode.get("ML-SUB2").getOrderId();
        assertEquals(root.getId(), orderOf(subOrderId).getParentOrderId());
        assertEquals(shell2OrderId, orderOf(sub2OrderId).getParentOrderId());
        assertEquals(root.getId(), orderOf(sub2OrderId).getRootOrderId());
        assertEquals("BOM_EXPLODE", orderOf(subOrderId).getSourceType());
        assertEquals("CREATED", orderOf(subOrderId).getStatus());
        assertEquals(0, orderOf(root.getId()).getBomLevel());
        assertEquals(2, workOrderService.subOrders(root.getId()).size(), "直接下级是 SUB 与 SHELL2");
    }

    @Test
    @DisplayName("重复展开幂等：同父同件只建一次")
    void subOrdersAreIdempotent() {
        WorkOrder root = createRootOrder("10");
        workOrderService.explodeSubOrders(root.getId(), false);
        SubOrderResult again = workOrderService.explodeSubOrders(root.getId(), false);

        assertEquals(0, again.getCreated().size());
        assertEquals(3, again.getReused().size());
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM wo_order WHERE root_order_id = ? AND deleted = FALSE", Integer.class, root.getId());
        assertEquals(4, count, "根 + 3 张子工单");
    }

    @Test
    @DisplayName("自制件缺路线：跳过该分支且不下探，兄弟节点照常建单")
    void skipBranchWithoutRouting() {
        jdbc.update("DELETE FROM base_operation WHERE routing_id = ?", RT_SUB);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", RT_SUB);

        WorkOrder root = createRootOrder("10");
        SubOrderResult result = workOrderService.explodeSubOrders(root.getId(), false);

        assertEquals(2, result.getCreated().size(), "SHELL2 与 SUB2 照常");
        assertEquals(1, result.getSkipped().size());
        assertEquals("NO_ROUTING", result.getSkipped().get(0).getReason());
        assertEquals("ML-SUB", result.getSkipped().get(0).getMaterialCode());
        assertNull(findByCode(result.getCreated(), "ML-BOLT"), "缺路线分支不再下探");
    }

    @Test
    @DisplayName("replan：未开工子单重算数量，已下达的跳过")
    void replanUpdatesPlanQty() {
        WorkOrder root = createRootOrder("10");
        workOrderService.explodeSubOrders(root.getId(), false);

        jdbc.update("UPDATE wo_order SET plan_qty = 20 WHERE id = ?", root.getId());
        SubOrderResult result = workOrderService.explodeSubOrders(root.getId(), true);

        assertEquals(3, result.getUpdated().size());
        Map<String, SubOrderItem> byCode = new HashMap<>();
        result.getUpdated().forEach(i -> byCode.put(i.getMaterialCode(), i));
        assertEquals(0, byCode.get("ML-SUB").getPlanQty().compareTo(new BigDecimal("44.0000")));
        assertEquals(0, byCode.get("ML-SUB2").getPlanQty().compareTo(new BigDecimal("20.0000")));

        // 把 SHELL2 子单推进到已下达，再 replan 应跳过
        Long shell2 = byCode.get("ML-SHELL2").getOrderId();
        jdbc.update("UPDATE wo_order SET status = 'RELEASED' WHERE id = ?", shell2);
        jdbc.update("UPDATE wo_order SET plan_qty = 30 WHERE id = ?", root.getId());
        SubOrderResult again = workOrderService.explodeSubOrders(root.getId(), true);
        assertTrue(again.getSkipped().stream().anyMatch(s -> "ORDER_STARTED".equals(s.getReason())
                && "ML-SHELL2".equals(s.getMaterialCode())));
        assertEquals(0, orderOf(shell2).getPlanQty().compareTo(new BigDecimal("20.0000")),
                "已下达子单数量不被改写");
    }

    @Test
    @DisplayName("根工单已下达不能展开；无 BOM 不能展开")
    void rejectUnusableRootOrder() {
        WorkOrder root = createRootOrder("10");
        workOrderService.schedule(root.getId());
        workOrderService.release(root.getId());

        BusinessException released = assertThrows(BusinessException.class,
                () -> workOrderService.explodeSubOrders(root.getId(), false));
        assertEquals(30001, released.getCode());

        WorkOrder noBom = new WorkOrder();
        noBom.setProductMaterialId(LABEL);
        noBom.setRoutingId(RT_ROOT);
        noBom.setPlanQty(BigDecimal.ONE);
        WorkOrder created = workOrderService.create(noBom);
        BusinessException missing = assertThrows(BusinessException.class,
                () -> workOrderService.explodeSubOrders(created.getId(), false));
        assertEquals(10004, missing.getCode());
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder createRootOrder(String qty) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(ROOT);
        order.setRoutingId(RT_ROOT);
        order.setPlanQty(new BigDecimal(qty));
        return workOrderService.create(order);
    }

    private WorkOrder orderOf(Long id) {
        return workOrderService.getById(id);
    }

    private SubOrderItem findByCode(List<SubOrderItem> items, String code) {
        return items.stream().filter(i -> code.equals(i.getMaterialCode())).findFirst().orElse(null);
    }

    private Map<String, BomExplodeLine> byCode(BomExplodeResult result) {
        Map<String, BomExplodeLine> map = new HashMap<>();
        result.getLines().forEach(l -> map.put(l.getMaterialCode(), l));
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

    private void insertRouting(Long id, String code, Long productId, Long opId) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '1.0', ?, 'ACTIVE', 0, FALSE)",
                id, "RT" + id, code, code, productId);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 10, 'OP10', '加工', 0, FALSE)",
                opId, "OP" + opId, id);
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
