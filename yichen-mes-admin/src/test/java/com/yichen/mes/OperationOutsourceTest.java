package com.yichen.mes;

import com.yichen.mes.base.controller.OperationController;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M118 委外工序：工序标记、校验、取消清零、下达快照。
 *
 * <p>四条边界都单独验：不勾委外默认值、勾委外缺供应商、负数、取消委外是否真的清零——
 * 最后一个最容易静默失败（updateById 跳 null，坑 61），结果就是 M119 把残留单价当成在用委外价。</p>
 */
class OperationOutsourceTest extends PostgresIntegrationTest {

    private static final Long ROUTING = 884101L;
    private static final Long OP_MAIN = 884102L;
    private static final Long WO = 884103L;

    @Autowired private OperationController operationController;
    @Autowired private WorkOrderService workOrderService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM wo_operation_task WHERE work_order_id = ?", WO);
        jdbc.update("DELETE FROM wo_order WHERE id = ?", WO);
        jdbc.update("DELETE FROM base_operation WHERE routing_id = ?", ROUTING);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);

        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-SC', 'RT-SC', '委外测试路线', '1.0', 1, 'ACTIVE', 0, FALSE)",
                ROUTING);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-SC-10', ?, 10, 'OP10', '热处理', 'HEAT', 10, 'ENABLED', 0, FALSE)",
                OP_MAIN, ROUTING);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 标记与校验

    @Test
    @DisplayName("默认不委外：新建工序四列为 false / 空 / 0")
    void defaultsToInHouse() {
        Operation op = newOperation("OP-NEW-1");
        operationController.create(op);

        Map<String, Object> row = row(op.getId());
        assertEquals(Boolean.FALSE, row.get("is_outsourced"));
        assertNull(row.get("subcontract_supplier_id"));
        assertEquals(0, new BigDecimal("0").compareTo((BigDecimal) row.get("subcontract_price")));
        assertEquals(0, ((Number) row.get("subcontract_lead_days")).intValue());
    }

    @Test
    @DisplayName("勾了委外但没选供应商：10001，不落库")
    void outsourcedRequiresSupplier() {
        Operation op = newOperation("OP-NEW-2");
        op.setIsOutsourced(true);

        BusinessException e = assertThrows(BusinessException.class, () -> operationController.create(op));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("供应商"), e.getMessage());
        assertEquals(0, countByCode("OP-NEW-2"));
    }

    @Test
    @DisplayName("加工费单价为负：10001")
    void negativePriceRejected() {
        Operation op = newOperation("OP-NEW-3");
        op.setIsOutsourced(true);
        op.setSubcontractSupplierId(900001L);
        op.setSubcontractPrice(new BigDecimal("-1"));

        assertEquals(ErrorCode.PARAM_ERROR.getCode(),
                assertThrows(BusinessException.class, () -> operationController.create(op)).getCode());
        assertEquals(0, countByCode("OP-NEW-3"));
    }

    @Test
    @DisplayName("外协提前期为负：10001")
    void negativeLeadDaysRejected() {
        Operation op = newOperation("OP-NEW-4");
        op.setIsOutsourced(true);
        op.setSubcontractSupplierId(900001L);
        op.setSubcontractPrice(new BigDecimal("10"));
        op.setSubcontractLeadDays(-2);

        assertEquals(ErrorCode.PARAM_ERROR.getCode(),
                assertThrows(BusinessException.class, () -> operationController.create(op)).getCode());
        assertEquals(0, countByCode("OP-NEW-4"));
    }

    @Test
    @DisplayName("保存委外四列：回读与提交一致（含供应商名冗余）")
    void outsourcedFieldsPersist() {
        Operation op = newOperation("OP-NEW-5");
        op.setIsOutsourced(true);
        op.setSubcontractSupplierId(900001L);
        op.setSubcontractSupplierName("热处理外协厂");
        op.setSubcontractPrice(new BigDecimal("12.5"));
        op.setSubcontractLeadDays(3);
        operationController.create(op);

        Map<String, Object> row = row(op.getId());
        assertEquals(Boolean.TRUE, row.get("is_outsourced"));
        assertEquals(900001L, ((Number) row.get("subcontract_supplier_id")).longValue());
        assertEquals("热处理外协厂", row.get("subcontract_supplier_name"));
        assertEquals(0, new BigDecimal("12.5").compareTo((BigDecimal) row.get("subcontract_price")));
        assertEquals(3, ((Number) row.get("subcontract_lead_days")).intValue());
    }

    @Test
    @DisplayName("取消委外：PUT 不勾时四列真的清零（不能靠 updateById 跳 null）")
    void clearingOutsourceResetsColumns() {
        Operation op = newOperation("OP-NEW-6");
        op.setIsOutsourced(true);
        op.setSubcontractSupplierId(900001L);
        op.setSubcontractSupplierName("热处理外协厂");
        op.setSubcontractPrice(new BigDecimal("12.5"));
        op.setSubcontractLeadDays(3);
        operationController.create(op);

        Operation clear = new Operation();
        clear.setIsOutsourced(false);
        // 故意把旧值一起传回来：后端必须按 isOutsourced=false 覆盖，而不是信任前端传的残留
        clear.setSubcontractSupplierId(900001L);
        clear.setSubcontractSupplierName("热处理外协厂");
        clear.setSubcontractPrice(new BigDecimal("12.5"));
        clear.setSubcontractLeadDays(3);
        operationController.update(op.getId(), clear);

        Map<String, Object> row = row(op.getId());
        assertEquals(Boolean.FALSE, row.get("is_outsourced"));
        assertNull(row.get("subcontract_supplier_id"), "供应商必须清空");
        assertNull(row.get("subcontract_supplier_name"), "供应商名必须清空");
        assertEquals(0, new BigDecimal("0").compareTo((BigDecimal) row.get("subcontract_price")), "单价必须归零");
        assertEquals(0, ((Number) row.get("subcontract_lead_days")).intValue(), "提前期必须归零");
    }

    // ------------------------------------------------------------------ 下达快照

    @Test
    @DisplayName("下达快照：任务五列等于下达时的工序主数据")
    void releaseSnapshotsOutsourceFields() {
        jdbc.update("UPDATE base_operation SET is_outsourced = TRUE, subcontract_supplier_id = 900001, "
                + "subcontract_supplier_name = '热处理外协厂', subcontract_price = 12.5, subcontract_lead_days = 3 "
                + "WHERE id = ?", OP_MAIN);
        insertWorkOrder("WO-SC-1");

        workOrderService.release(WO, true);

        Map<String, Object> task = jdbc.queryForMap(
                "SELECT is_outsourced, subcontract_supplier_id, subcontract_supplier_name, "
                        + "subcontract_price, subcontract_lead_days FROM wo_operation_task WHERE work_order_id = ?", WO);
        assertEquals(Boolean.TRUE, task.get("is_outsourced"));
        assertEquals(900001L, ((Number) task.get("subcontract_supplier_id")).longValue());
        assertEquals("热处理外协厂", task.get("subcontract_supplier_name"));
        assertEquals(0, new BigDecimal("12.5").compareTo((BigDecimal) task.get("subcontract_price")));
        assertEquals(3, ((Number) task.get("subcontract_lead_days")).intValue());
    }

    @Test
    @DisplayName("主数据改动不影响已下达任务（快照是事实，不是视图）")
    void masterDataChangeDoesNotAffectReleasedTask() {
        jdbc.update("UPDATE base_operation SET is_outsourced = TRUE, subcontract_supplier_id = 900001, "
                + "subcontract_supplier_name = '热处理外协厂', subcontract_price = 12.5, subcontract_lead_days = 3 "
                + "WHERE id = ?", OP_MAIN);
        insertWorkOrder("WO-SC-2");
        workOrderService.release(WO, true);

        jdbc.update("UPDATE base_operation SET subcontract_price = 99, subcontract_supplier_name = '换了一家' "
                + "WHERE id = ?", OP_MAIN);

        Map<String, Object> task = jdbc.queryForMap(
                "SELECT subcontract_supplier_name, subcontract_price FROM wo_operation_task WHERE work_order_id = ?", WO);
        assertEquals("热处理外协厂", task.get("subcontract_supplier_name"), "已下达任务不该跟着主数据漂移");
        assertEquals(0, new BigDecimal("12.5").compareTo((BigDecimal) task.get("subcontract_price")));
    }

    // ------------------------------------------------------------------ 夹具

    private Operation newOperation(String code) {
        Operation op = new Operation();
        op.setRoutingId(ROUTING);
        op.setSeq(20);
        op.setCode(code);
        op.setName("委外测试工序");
        op.setStationType("HEAT");
        return op;
    }

    private void insertWorkOrder(String docNo) {
        jdbc.update("DELETE FROM wo_operation_task WHERE work_order_id = ?", WO);
        jdbc.update("DELETE FROM wo_order WHERE id = ?", WO);
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, plan_qty, status, version, deleted) "
                + "VALUES (?, 1, ?, ?, 10, 'SCHEDULED', 0, FALSE)", WO, docNo, ROUTING);
    }

    private Map<String, Object> row(Long id) {
        return jdbc.queryForMap("SELECT is_outsourced, subcontract_supplier_id, subcontract_supplier_name, "
                + "subcontract_price, subcontract_lead_days FROM base_operation WHERE id = ?", id);
    }

    private int countByCode(String code) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_operation WHERE code = ?", Integer.class, code);
        return count == null ? 0 : count;
    }
}
