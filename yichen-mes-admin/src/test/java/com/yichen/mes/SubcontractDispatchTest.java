package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.subcontract.SubcontractPending;
import com.yichen.mes.execution.subcontract.SubcontractPendingPort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.execution.mapper.SubcontractDispatchMapper;
import com.yichen.mes.openapi.adapter.SubcontractPendingPortImpl;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import com.yichen.mes.openapi.dto.ErpSubcontractWriteRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractWriteResponse;
import com.yichen.mes.openapi.dto.SubcontractDispatchView;
import com.yichen.mes.openapi.service.SubcontractDispatchService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M119 委外下发与发料：下发台账、ERP 可用性降级、委外发料单的场景准入。
 *
 * <p>这里<b>不</b>覆盖「ERP 真的建单成功」——那要靠真机（本机 18080）验收；
 * 自动测试锁的是「ERP 不可用时不出错账」：不落重复台账、不静默成功、发料单的准入逐条拦住。</p>
 */
class SubcontractDispatchTest extends PostgresIntegrationTest {

    private static final Long ROUTING = 884201L;
    private static final Long OP = 884202L;
    private static final Long WO = 884203L;
    private static final Long MATERIAL = 884204L;
    private static final Long TASK_OUTSOURCED = 884205L;
    private static final Long TASK_INHOUSE = 884206L;

    @Autowired private SubcontractDispatchService dispatchService;
    @Autowired private MaterialIssueService materialIssueService;
    @Autowired private ErpIntegrationProperties erpProperties;
    @Autowired private StubErpClient stubErpClient;
    @Autowired private StubPendingPort stubPendingPort;
    @Autowired private SubcontractDispatchMapper dispatchMapper;

    private boolean originalEnabled;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        originalEnabled = erpProperties.isEnabled();
        cleanup();
        stubErpClient.reset();
        stubPendingPort.reset();
    }

    @AfterEach
    void tearDown() {
        // 共享同一个 Spring 上下文（配置 bean 是单例）：改过的开关必须还原，否则同一 JVM 里
        // 后续测试类会莫名其妙开始调 ERP（MES 既有测试都按 enabled=false 跑）
        erpProperties.setEnabled(originalEnabled);
        cleanup();
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 下发

    @Test
    @DisplayName("工单不存在：10004")
    void missingWorkOrder() {
        BusinessException e = assertThrows(BusinessException.class, () -> dispatchService.dispatch(999999999L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), e.getCode());
    }

    @Test
    @DisplayName("工单未下达（SCHEDULED）：10001，且不落台账")
    void workOrderMustBeReleased() {
        seedWorkOrder("SCHEDULED");

        BusinessException e = assertThrows(BusinessException.class, () -> dispatchService.dispatch(WO));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("已下达"), e.getMessage());
        assertEquals(0, countDispatch());
    }

    @Test
    @DisplayName("没有标记委外的工序：返回空列表，不落台账（不是错误）")
    void noOutsourcedOperation() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_INHOUSE, 20, false, null);

        assertEquals(0, dispatchService.dispatch(WO).size());
        assertEquals(0, countDispatch());
    }

    @Test
    @DisplayName("ERP 集成未启用：10001，不落「假失败」台账")
    void erpDisabledRejected() {
        erpProperties.setEnabled(false);
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);

        BusinessException e = assertThrows(BusinessException.class, () -> dispatchService.dispatch(WO));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("ERP 集成"), e.getMessage());
        assertEquals(0, countDispatch());
    }

    @Test
    @DisplayName("委外工序没设外协供应商：落一条 FAILED 台账并说明原因，不发 ERP 请求")
    void missingSupplierMarkedFailed() {
        erpProperties.setEnabled(true);
        erpProperties.setDefaultIssueWarehouseId(1L);
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, null);

        List<SubcontractDispatchView> views = dispatchService.dispatch(WO);

        assertEquals(1, views.size());
        SubcontractDispatchView view = views.get(0);
        assertEquals("FAILED", view.getStatus());
        assertTrue(view.getErrorMsg().contains("外协供应商"), view.getErrorMsg());
        assertTrue(view.getDocNo().startsWith("SCD"), view.getDocNo());
        assertEquals(10L, view.getQty());
    }

    @Test
    @DisplayName("失败后重发成功：台账行变 SENT 且 error_msg 清空（updateById 跳 null 的老坑）")
    void failedThenSuccessClearsError() {
        erpProperties.setEnabled(true);
        erpProperties.setDefaultIssueWarehouseId(1L);
        seedWorkOrder("RELEASED");
        // 第一次：没设外协供应商 → FAILED，写了一条原因
        seedTask(TASK_OUTSOURCED, 10, true, null);
        assertEquals("FAILED", dispatchService.dispatch(WO).get(0).getStatus());

        // 补上供应商再发一次：同一条台账行（一工序一条），必须变 SENT 且不再挂着上次的失败原因
        jdbc.update("UPDATE wo_operation_task SET subcontract_supplier_id = ? WHERE id = ?", 900001L, TASK_OUTSOURCED);
        SubcontractDispatchView view = dispatchService.dispatch(WO).get(0);

        assertEquals("SENT", view.getStatus());
        assertNull(view.getErrorMsg(), "成功后 error_msg 必须清空，否则页面一直显示上次的失败原因");
        assertEquals(1, countDispatch());
    }

    @Test
    @DisplayName("重复下发：台账不重复插（一工序一条），仍只一条 FAILED")
    void dispatchIsIdempotentPerTask() {
        erpProperties.setEnabled(true);
        erpProperties.setDefaultIssueWarehouseId(1L);
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, null);

        dispatchService.dispatch(WO);
        List<SubcontractDispatchView> second = dispatchService.dispatch(WO);

        assertEquals(1, second.size());
        assertEquals(1, countDispatch());
        assertEquals(second.get(0).getId(), dispatchService.list(WO).get(0).getId());
    }

    // ------------------------------------------------------------------ 委外发料单

    @Test
    @DisplayName("委外发料：不给委外单号 → 10001")
    void subcontractIssueRequiresBizNo() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);

        BusinessException e = assertThrows(BusinessException.class,
                () -> materialIssueService.create(subcontractIssueRequest(null, TASK_OUTSOURCED)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("委外单号"), e.getMessage());
    }

    @Test
    @DisplayName("委外发料：行没挂工序任务 → 10001")
    void subcontractIssueRequiresTask() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);

        BusinessException e = assertThrows(BusinessException.class,
                () -> materialIssueService.create(subcontractIssueRequest("SC202612-001", null)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("工序任务"), e.getMessage());
    }

    @Test
    @DisplayName("委外发料：行挂的是非委外工序 → 10001（提示哪一道）")
    void subcontractIssueRejectsInHouseTask() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_INHOUSE, 20, false, null);

        BusinessException e = assertThrows(BusinessException.class,
                () -> materialIssueService.create(subcontractIssueRequest("SC202612-001", TASK_INHOUSE)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("不是委外工序"), e.getMessage());
    }

    @Test
    @DisplayName("委外发料：行挂别工单的工序任务 → 10001")
    void subcontractIssueRejectsForeignTask() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);
        // 另造一张工单的任务，挂到本工单的领料单上
        jdbc.update("UPDATE wo_operation_task SET work_order_id = ? WHERE id = ?", WO + 1, TASK_OUTSOURCED);

        BusinessException e = assertThrows(BusinessException.class,
                () -> materialIssueService.create(subcontractIssueRequest("SC202612-001", TASK_OUTSOURCED)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("不属于本工单"), e.getMessage());
    }

    @Test
    @DisplayName("合法委外发料单：落 scene=SUBCONTRACT + 委外单号；改回普通领料要把委外单号清空（坑 16）")
    void subcontractSceneSavedAndCleared() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);

        MaterialIssueDetail created = materialIssueService.create(subcontractIssueRequest("SC202612-001", TASK_OUTSOURCED));
        MaterialIssue header = created.getHeader();
        assertEquals(MaterialIssue.SCENE_SUBCONTRACT, header.getIssueScene());
        assertEquals("SC202612-001", header.getSubcontractNo());

        MaterialIssueCreateRequest backToNormal = subcontractIssueRequest(null, TASK_OUTSOURCED);
        backToNormal.setIssueScene(MaterialIssue.SCENE_NORMAL);
        materialIssueService.update(header.getId(), backToNormal);

        MaterialIssue updated = materialIssueService.detail(header.getId()).getHeader();
        assertEquals(MaterialIssue.SCENE_NORMAL, updated.getIssueScene());
        assertNull(updated.getSubcontractNo(), "改回普通领料必须清空委外单号，不能残留");
    }

    @Test
    @DisplayName("普通领料不传场景：默认 NORMAL（老前端不改也照常）")
    void normalSceneByDefault() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_INHOUSE, 20, false, null);

        MaterialIssueCreateRequest request = subcontractIssueRequest(null, TASK_INHOUSE);
        request.setIssueScene(null);
        MaterialIssueDetail created = materialIssueService.create(request);

        assertEquals(MaterialIssue.SCENE_NORMAL, created.getHeader().getIssueScene());
        assertNull(created.getHeader().getSubcontractNo());
    }

    @Test
    @DisplayName("ERP 建单成功：sourceType 必须是 MES_WO（WRO 会被 ERP 以「来源类型」拒掉），组件按工序带过去")
    void dispatchSucceedsWithMesWoSource() {
        erpProperties.setEnabled(true);
        erpProperties.setDefaultIssueWarehouseId(1L);
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);
        stubErpClient.nextBizNo = "SC202612-901";

        List<SubcontractDispatchView> views = dispatchService.dispatch(WO);

        assertEquals(1, views.size());
        assertEquals("SENT", views.get(0).getStatus());
        assertEquals("SC202612-901", views.get(0).getErpBizNo());
        // 真机踩坑：这里曾是 WRO，ERP 直接 10001「来源类型只接受 MES_WO」，之下方的成功分支永不执行
        assertEquals("MES_WO", stubErpClient.lastRequest.getSourceType());
        assertEquals("WO-M119-1", stubErpClient.lastRequest.getSourceRef());
    }

    @Test
    @DisplayName("下发请求按镜像翻译物料：登记了 ERP ID 就传 ERP 的，并带上编码兜底（M121 真机 10001「成品物料不存在」）")
    void dispatchTranslatesMaterialIdToErp() {
        erpProperties.setEnabled(true);
        erpProperties.setDefaultIssueWarehouseId(1L);
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);
        // 真机上 MES 与 ERP 的物料 ID 不同源：MES 884204 在 ERP 侧叫 884299
        jdbc.update("UPDATE md_material SET erp_material_id = ? WHERE id = ?", 884299L, MATERIAL);
        try {
            stubErpClient.nextBizNo = "SC202612-903";
            dispatchService.dispatch(WO);

            ErpSubcontractWriteRequest.Item item = stubErpClient.lastRequest.getItems().get(0);
            assertEquals(884299L, item.getMaterialId(),
                    "必须传 ERP 自己的物料 ID，直接传 MES 的 ID 会让 ERP 报「成品物料不存在」");
            assertEquals("M119-FG", item.getMaterialCode(), "同时带编码，ERP 侧才能兜底解析");
        } finally {
            jdbc.update("UPDATE md_material SET erp_material_id = ? WHERE id = ?", MATERIAL, MATERIAL);
        }
    }

    @Test
    @DisplayName("待发量查询的标识换算：页面填 SC 号时要用台账里的 externalNo（SCD）查 ERP")
    void pendingLookupTranslatesBizNoToExternalNo() {
        erpProperties.setEnabled(true);
        erpProperties.setDefaultIssueWarehouseId(1L);
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);
        stubErpClient.nextBizNo = "SC202612-902";
        stubErpClient.pendingQty = new BigDecimal("6");
        dispatchService.dispatch(WO);
        String externalNo = jdbc.queryForObject(
                "SELECT doc_no FROM wo_subcontract_dispatch WHERE work_order_id = ?", String.class, WO);

        // 用真实实现 + 被 stub 的 ERP 客户端，验证「bizNo → externalNo」这一跳
        SubcontractPendingPortImpl port = new SubcontractPendingPortImpl(stubErpClient, erpProperties, dispatchMapper);
        SubcontractPending pending = port.pendingOf("SC202612-902");

        assertEquals(List.of(externalNo), stubErpClient.lastExternalNos,
                "ERP 只认 externalNos，页面填的 SC 号必须先换成 SCD 号再查");
        assertEquals(0, new BigDecimal("6").compareTo(pending.byId().get(MATERIAL)),
                "按 ERP 物料 ID 应能查到待发量");
        assertEquals(0, new BigDecimal("6").compareTo(pending.byCode().get("CMP-001")),
                "同一份快照必须同时按物料编码索引，页面按 BOM 带出的 MES id 才能靠编码兜底");
    }

    @Test
    @DisplayName("委外发料超出 ERP 待发量：10001，且本地不扣批次、不发 outbox")
    void subcontractIssueRejectsOverPending() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);
        stubPendingPort.pending.put(MATERIAL, new BigDecimal("3"));

        MaterialIssueDetail created = materialIssueService.create(subcontractIssueRequest("SC202612-001", TASK_OUTSOURCED));
        // 页面的最小入参只有 materialId，行上的 materialCode 是空的（真机曾因此提示「物料 null」）
        jdbc.update("UPDATE wo_material_issue_line SET material_code = NULL WHERE issue_id = ?", created.getHeader().getId());

        BusinessException e = assertThrows(BusinessException.class,
                () -> materialIssueService.issue(created.getHeader().getId()));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("还可发 3"), e.getMessage());
        assertFalse(e.getMessage().contains("null"), "提示里物料不能是 null：" + e.getMessage());
        assertEquals("DRAFT",
                materialIssueService.detail(created.getHeader().getId()).getHeader().getStatus(),
                "超发必须在扣批次前拦住，单据保持草稿");
        assertEquals(0, countOutbox(), "被前置拦下的发料不能写 outbox");
    }

    @Test
    @DisplayName("页面按 BOM 带出 MES 的 materialId：按物料编码兜底查到待发量并放行")
    void subcontractIssueFallsBackToMaterialCode() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);
        // ERP 组件的 id 是 ERP 自己的编号，待发量只挂在 id 索引上；页面带出来的是 MES 的 materialId
        stubPendingPort.pending.put(MATERIAL, new BigDecimal("5"));
        stubPendingPort.pendingByCode.put("MAT-002", new BigDecimal("5"));

        MaterialIssueDetail created = materialIssueService.create(subcontractIssueRequest("SC202612-001", TASK_OUTSOURCED));
        jdbc.update("UPDATE wo_material_issue_line SET material_id = ?, material_code = ? WHERE issue_id = ?",
                999_999L, "MAT-002", created.getHeader().getId());

        materialIssueService.issue(created.getHeader().getId());

        assertEquals("ISSUED",
                materialIssueService.detail(created.getHeader().getId()).getHeader().getStatus(),
                "MES 的 materialId 与 ERP 不同源，必须靠物料编码兜底，否则页面委外发料永远被拦「还可发 0」");
        assertEquals(1, countOutbox());
    }

    @Test
    @DisplayName("委外发料在待发量之内：放行发料")
    void subcontractIssueWithinPendingPasses() {
        seedWorkOrder("RELEASED");
        seedTask(TASK_OUTSOURCED, 10, true, 900001L);
        stubPendingPort.pending.put(MATERIAL, new BigDecimal("5"));

        MaterialIssueDetail created = materialIssueService.create(subcontractIssueRequest("SC202612-001", TASK_OUTSOURCED));
        materialIssueService.issue(created.getHeader().getId());

        assertEquals("ISSUED",
                materialIssueService.detail(created.getHeader().getId()).getHeader().getStatus());
        assertEquals(1, countOutbox());
    }

    // ------------------------------------------------------------------ 测试替身

    /** 记录 ERP 建单请求并返回固定单号：真机 bug（sourceType）只能靠这条路径锁住 */
    @TestConfiguration
    static class StubConfig {

        @Bean
        @Primary
        StubErpClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new StubErpClient(properties, objectMapper);
        }

        @Bean
        @Primary
        StubPendingPort stubPendingPort() {
            return new StubPendingPort();
        }
    }

    static class StubErpClient extends ErpOpenApiClient {

        ErpSubcontractWriteRequest lastRequest;
        List<String> lastExternalNos;
        String nextBizNo = "SC202612-900";
        BigDecimal pendingQty = BigDecimal.ZERO;
        String componentCode = "CMP-001";

        StubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            super(properties, objectMapper);
        }

        @Override
        public ErpSubcontractWriteResponse createSubcontract(ErpSubcontractWriteRequest request) {
            this.lastRequest = request;
            ErpSubcontractWriteResponse response = new ErpSubcontractWriteResponse();
            response.setBizNo(nextBizNo);
            response.setExternalNo(request.getExternalNo());
            response.setIdempotent(Boolean.FALSE);
            return response;
        }

        @Override
        public List<ErpSubcontractStatusDto> fetchSubcontracts(List<String> externalNos) {
            this.lastExternalNos = externalNos;
            ErpSubcontractStatusDto dto = new ErpSubcontractStatusDto();
            dto.setExternalNo(externalNos.isEmpty() ? null : externalNos.get(0));
            ErpSubcontractStatusDto.Item item = new ErpSubcontractStatusDto.Item();
            ErpSubcontractStatusDto.Component component = new ErpSubcontractStatusDto.Component();
            component.setMaterialId(MATERIAL);
            component.setMaterialCode(componentCode);
            component.setPendingQty(pendingQty);
            item.setComponents(new ArrayList<>(List.of(component)));
            dto.setItems(new ArrayList<>(List.of(item)));
            return List.of(dto);
        }

        void reset() {
            lastRequest = null;
            lastExternalNos = null;
            nextBizNo = "SC202612-900";
            pendingQty = BigDecimal.ZERO;
            componentCode = "CMP-001";
        }
    }

    static class StubPendingPort implements SubcontractPendingPort {

        final Map<Long, BigDecimal> pending = new LinkedHashMap<>();
        final Map<String, BigDecimal> pendingByCode = new LinkedHashMap<>();

        @Override
        public SubcontractPending pendingOf(String subcontractNo) {
            return new SubcontractPending(new LinkedHashMap<>(pending), new LinkedHashMap<>(pendingByCode));
        }

        void reset() {
            pending.clear();
            pendingByCode.clear();
        }
    }

    // ------------------------------------------------------------------ 夹具

    private void seedWorkOrder(String status) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-M119', 'RT-M119', '委外下发测试路线', '1.0', ?, 'ACTIVE', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                ROUTING, MATERIAL);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-M119-10', ?, 10, 'OP10', '委外热处理', 'HEAT', 10, 'ENABLED', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                OP, ROUTING);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, tracking, "
                        + "status, version, deleted) VALUES (?, 1, ?, 'M119-FG', '委外成品', 'PCS', 'NONE', "
                        + "'ENABLED', 0, FALSE) ON CONFLICT (id) DO NOTHING",
                MATERIAL, MATERIAL);
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, product_material_id, plan_qty, "
                        + "status, version, deleted) VALUES (?, 1, 'WO-M119-1', ?, ?, 10, ?, 0, FALSE)",
                WO, ROUTING, MATERIAL, status);
    }

    private void seedTask(Long taskId, int seq, boolean outsourced, Long supplierId) {
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, plan_qty, "
                        + "status, is_outsourced, subcontract_supplier_id, subcontract_supplier_name, "
                        + "subcontract_price, subcontract_lead_days, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 10, 'PENDING', ?, ?, ?, 10, 3, 0, FALSE)",
                taskId, WO, OP, seq, outsourced, supplierId, supplierId == null ? null : "委外测试供应商");
    }

    private MaterialIssueCreateRequest subcontractIssueRequest(String subcontractNo, Long operationTaskId) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(WO);
        request.setIssueScene(MaterialIssue.SCENE_SUBCONTRACT);
        request.setSubcontractNo(subcontractNo);

        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(MATERIAL);
        line.setMaterialCode("M119-FG");
        line.setIssueQty(new BigDecimal("4"));
        line.setOperationTaskId(operationTaskId);
        request.setLines(new ArrayList<>(List.of(line)));
        return request;
    }

    private int countOutbox() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_outbox WHERE topic = 'MATERIAL_ISSUED' "
                + "AND payload LIKE ?", Integer.class, "%WO-M119-1%");
        return count == null ? 0 : count;
    }

    private int countDispatch() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM wo_subcontract_dispatch WHERE work_order_id = ?",
                Integer.class, WO);
        return count == null ? 0 : count;
    }

    private void cleanup() {
        jdbc.update("DELETE FROM wo_material_issue_line WHERE issue_id IN "
                + "(SELECT id FROM wo_material_issue WHERE work_order_id IN (?, ?))", WO, WO + 1);
        jdbc.update("DELETE FROM wo_material_issue WHERE work_order_id IN (?, ?)", WO, WO + 1);
        jdbc.update("DELETE FROM wo_subcontract_dispatch WHERE work_order_id IN (?, ?)", WO, WO + 1);
        jdbc.update("DELETE FROM wo_operation_task WHERE work_order_id IN (?, ?)", WO, WO + 1);
        jdbc.update("DELETE FROM wo_order WHERE id IN (?, ?)", WO, WO + 1);
    }
}
