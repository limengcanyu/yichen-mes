package com.yichen.mes.openapi.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.BomLine;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.BomLineMapper;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.SubcontractDispatch;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.SubcontractDispatchMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import com.yichen.mes.openapi.dto.ErpSubcontractWriteRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractWriteResponse;
import com.yichen.mes.openapi.dto.SubcontractDispatchView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M119 委外工序下发：把工单上标记了委外的工序变成 ERP 委外加工单。
 *
 * <p>六条设计约束（{@code docs/subcontract-issue-design.md}）：</p>
 * <ul>
 *   <li>D1 手动触发（工单详情页按钮），不在 release 里自动跑——release 不该被 ERP 可用性拖死；</li>
 *   <li>D2 组件 = BOM 里 {@code operationSeq == 工序 seq} 的行；该工序无用料行<b>不拦</b>，
 *       生成无组件委外单（纯加工费场景）；</li>
 *   <li>幂等三层：台账部分唯一索引（一任务一行）+ 外部单号复用 + ERP 侧 (external_no, source_ref) 去重；</li>
 *   <li>失败不抛给调用方（一次下发多道工序，一道失败不该中断其它），落 FAILED + 原因，页面可重试；</li>
 *   <li>ERP 是委外单权威：组件需求量、待发量都读 ERP，不在 MES 重算；</li>
 *   <li>下发只是「建单」，不改库存、不记账（发料是 M119 发料单的事，D4）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SubcontractDispatchService {

    private static final String DOC_NO_PREFIX = "SCD";
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");
    /** 下发要求工单已下达：只有下达后才有 wo_operation_task，也才有可委外的工序 */
    private static final Set<String> DISPATCHABLE_STATUS = Set.of("RELEASED", "IN_PROGRESS", "ON_HOLD");
    /** ERP 查询 externalNos 一次最多 20 个 */
    private static final int MAX_QUERY_BATCH = 20;

    private final WorkOrderMapper workOrderMapper;
    private final OperationTaskMapper operationTaskMapper;
    private final BomLineMapper bomLineMapper;
    private final MaterialMapper materialMapper;
    private final OperationMapper operationMapper;
    private final SubcontractDispatchMapper dispatchMapper;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;

    /**
     * 下发工单的全部委外工序（可重复调用：已 SENT 跳过，FAILED 重试）。
     *
     * <p>不返回「下发了几条」而是返回台账全貌，因为页面真正要展示的是每道工序能不能发料——
     * 这取决于 ERP 侧组件待发量，只有把 ERP 数据带回来才说得清。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public List<SubcontractDispatchView> dispatch(Long workOrderId) {
        WorkOrder order = workOrderMapper.selectById(workOrderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在：" + workOrderId);
        }
        if (!DISPATCHABLE_STATUS.contains(order.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "工单当前状态为 " + order.getStatus() + "，只有已下达/生产中/暂停的工单才能下发委外");
        }
        List<OperationTask> outsourced = operationTaskMapper.selectList(Wrappers.<OperationTask>lambdaQuery()
                .eq(OperationTask::getWorkOrderId, workOrderId)
                .eq(OperationTask::getIsOutsourced, true)
                .orderByAsc(OperationTask::getSeq));
        if (outsourced.isEmpty()) {
            return List.of();
        }
        if (!properties.isEnabled()) {
            // 未启用 ERP 集成就别留「失败的台账」：用户看到一条 FAILED 会以为是 ERP 拒了
            throw new BusinessException(ErrorCode.PARAM_ERROR, "未启用 ERP 集成（yichen.mes.erp.enabled），无法下发委外单");
        }

        for (OperationTask task : outsourced) {
            SubcontractDispatch existing = latestOf(task.getId());
            if (existing != null && SubcontractDispatch.STATUS_SENT.equals(existing.getStatus())) {
                continue;
            }
            SubcontractDispatch record = existing == null ? newRecord(order, task) : existing;
            send(record, order, task);
        }
        return views(workOrderId);
    }

    /** 工单已下发的委外台账（读接口；SENT 的行顺手刷新 ERP 状态与组件待发量） */
    public List<SubcontractDispatchView> list(Long workOrderId) {
        return views(workOrderId);
    }

    // ---------------------------------------------------------------- 内部

    private void send(SubcontractDispatch record, WorkOrder order, OperationTask task) {
        if (task.getSubcontractSupplierId() == null) {
            markFailed(record, "第 " + task.getSeq() + " 道工序未设外协供应商，无法建委外单");
            return;
        }
        Long warehouseId = properties.getDefaultIssueWarehouseId();
        if (warehouseId == null) {
            markFailed(record, "未配置 yichen.mes.erp.default-issue-warehouse-id，无法建委外单");
            return;
        }

        ErpSubcontractWriteRequest request = new ErpSubcontractWriteRequest();
        request.setIdempotencyKey(record.getDocNo());
        request.setExternalNo(record.getDocNo());
        request.setSourceType("MES_WO");
        request.setSourceRef(order.getDocNo());
        request.setSupplierId(task.getSubcontractSupplierId());
        request.setWarehouseId(warehouseId);
        request.setSubcontractDate(LocalDate.now());
        request.setRemark("MES 委外下发：工单 " + order.getDocNo() + " 第 " + task.getSeq() + " 道工序");

        ErpSubcontractWriteRequest.Item item = new ErpSubcontractWriteRequest.Item();
        Material product = findMesMaterial(order.getProductMaterialId());
        // 镜像里登记了 ERP ID 就用 ERP 的；没登记（历史真机造数存的就是 ERP ID）才原样透传
        item.setMaterialId(product != null && product.getErpMaterialId() != null
                ? product.getErpMaterialId() : order.getProductMaterialId());
        item.setMaterialCode(product == null ? null : product.getCode());
        item.setQuantity(task.getPlanQty() == null ? BigDecimal.ZERO : task.getPlanQty());
        item.setUnitPrice(task.getSubcontractPrice() == null ? BigDecimal.ZERO : task.getSubcontractPrice());
        item.setComponents(componentsOf(order, task));
        request.setItems(new ArrayList<>(List.of(item)));

        try {
            ErpSubcontractWriteResponse response = client.createSubcontract(request);
            if (!StringUtils.hasText(response.getBizNo())) {
                markFailed(record, "ERP 未返回委外单号");
                return;
            }
            record.setErpBizNo(response.getBizNo());
            record.setStatus(SubcontractDispatch.STATUS_SENT);
            record.setIdempotencyKey(record.getDocNo());
            save(record);
            // updateById 跳过 null（AGENTS 坑 16）：上次失败写进 error_msg 的原因不清，页面会一直挂着旧错误
            dispatchMapper.update(null, Wrappers.<SubcontractDispatch>lambdaUpdate()
                    .eq(SubcontractDispatch::getId, record.getId())
                    .set(SubcontractDispatch::getErrorMsg, null)
                    .set(SubcontractDispatch::getUpdatedTime, LocalDateTime.now()));
            log.info("委外下发成功：工单 {} 工序 {} → ERP {}（幂等重放={}）", order.getDocNo(), task.getSeq(),
                    response.getBizNo(), Boolean.TRUE.equals(response.getIdempotent()));
        } catch (ErpCallException e) {
            markFailed(record, e.getMessage());
        }
    }

    /**
     * D2：取 BOM 中挂在该工序上的用料行。
     *
     * <p>没有 BOM 或该工序没有用料行时返回空列表——委外单允许无组件（纯加工费），
     * 不能因为 BOM 不全就卡住下发（设计文档 D2 明说不拦）。</p>
     */
    private List<ErpSubcontractWriteRequest.Component> componentsOf(WorkOrder order, OperationTask task) {
        List<ErpSubcontractWriteRequest.Component> components = new ArrayList<>();
        if (order.getBomId() == null || task.getSeq() == null) {
            return components;
        }
        List<BomLine> lines = bomLineMapper.selectList(Wrappers.<BomLine>lambdaQuery()
                .eq(BomLine::getBomId, order.getBomId())
                .eq(BomLine::getOperationSeq, task.getSeq())
                .orderByAsc(BomLine::getLineNo));
        for (BomLine line : lines) {
            ErpSubcontractWriteRequest.Component component = new ErpSubcontractWriteRequest.Component();
            Material componentMaterial = findMesMaterial(line.getComponentMaterialId());
            component.setMaterialId(componentMaterial != null && componentMaterial.getErpMaterialId() != null
                    ? componentMaterial.getErpMaterialId() : line.getComponentMaterialId());
            component.setMaterialCode(componentMaterial == null ? null : componentMaterial.getCode());
            // 单位用量要含损耗：ERP 组件需求量 = qtyPer × (1 + lossRate) × 数量，少算会让现场发不出料
            component.setQtyPerUnit(qtyPerUnitWithLoss(line));
            components.add(component);
        }
        return components;
    }

    /**
     * M121 真机：MES 与 ERP 的物料 ID 不同源，直接把 MES 的 ID 当 ERP 主键传过去会让 ERP
     * 报「成品物料不存在」；更危险的是恰好撞上 ERP 另一颗物料的 ID 而静默建错单。
     *
     * <p>所以这里按镜像关系翻译：查到 MES 物料且登记了 {@code erpMaterialId} 就用它，
     * 没有镜像（历史真机 BOM 行存的就是 ERP ID）才原样透传，并一并带上编码让 ERP 侧兜底。</p>
     *
     * <p>返回 null 表示「查不到 MES 物料」——调用方原样透传 ID。</p>
     */
    private Material findMesMaterial(Long materialId) {
        return materialId == null ? null : materialMapper.selectById(materialId);
    }

    private BigDecimal qtyPerUnitWithLoss(BomLine line) {
        BigDecimal qtyPer = line.getQtyPer() == null ? BigDecimal.ONE : line.getQtyPer();
        BigDecimal lossRate = line.getLossRate() == null ? BigDecimal.ZERO : line.getLossRate();
        return qtyPer.multiply(BigDecimal.ONE.add(lossRate)).setScale(4, java.math.RoundingMode.HALF_UP);
    }

    private SubcontractDispatch newRecord(WorkOrder order, OperationTask task) {
        SubcontractDispatch record = new SubcontractDispatch();
        record.setDocNo(nextDocNo());
        record.setExternalNo(record.getDocNo());
        record.setWorkOrderId(order.getId());
        record.setWorkOrderDocNo(order.getDocNo());
        record.setOperationTaskId(task.getId());
        record.setOperationSeq(task.getSeq());
        Operation operation = task.getOperationId() == null ? null : operationMapper.selectById(task.getOperationId());
        record.setOperationCode(operation == null ? null : operation.getCode());
        record.setOperationName(operation == null ? null : operation.getName());
        record.setSupplierId(task.getSubcontractSupplierId());
        record.setSupplierName(task.getSubcontractSupplierName());
        record.setQty(task.getPlanQty() == null ? 0L : task.getPlanQty().longValue());
        record.setUnitPrice(task.getSubcontractPrice() == null ? BigDecimal.ZERO : task.getSubcontractPrice());
        record.setProcessingAmount(record.getUnitPrice().multiply(BigDecimal.valueOf(record.getQty())));
        record.setStatus(SubcontractDispatch.STATUS_NEW);
        return record;
    }

    private void markFailed(SubcontractDispatch record, String message) {
        record.setStatus(SubcontractDispatch.STATUS_FAILED);
        record.setErrorMsg(message == null ? null : message.substring(0, Math.min(500, message.length())));
        save(record);
        log.warn("委外下发失败：{} {}", record.getDocNo(), message);
    }

    /** 新建或更新：insert 与 updateById 走两条路（updateById 会把未改字段留空，这里场全量 set） */
    private void save(SubcontractDispatch record) {
        if (record.getId() == null) {
            dispatchMapper.insert(record);
        } else {
            dispatchMapper.updateById(record);
        }
    }

    private SubcontractDispatch latestOf(Long operationTaskId) {
        List<SubcontractDispatch> list = dispatchMapper.selectList(Wrappers.<SubcontractDispatch>lambdaQuery()
                .eq(SubcontractDispatch::getOperationTaskId, operationTaskId)
                .orderByDesc(SubcontractDispatch::getId)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    private String nextDocNo() {
        String head = DOC_NO_PREFIX + LocalDate.now().format(MONTH);
        Long count = dispatchMapper.selectCount(Wrappers.<SubcontractDispatch>lambdaQuery()
                .likeRight(SubcontractDispatch::getDocNo, head));
        return head + String.format("%04d", (count == null ? 0 : count) + 1);
    }

    private List<SubcontractDispatchView> views(Long workOrderId) {
        List<SubcontractDispatch> records = dispatchMapper.selectList(Wrappers.<SubcontractDispatch>lambdaQuery()
                .eq(SubcontractDispatch::getWorkOrderId, workOrderId)
                .orderByAsc(SubcontractDispatch::getOperationSeq));
        Map<String, ErpSubcontractStatusDto> remote = remoteByExternalNo(records);
        List<SubcontractDispatchView> result = new ArrayList<>();
        for (SubcontractDispatch record : records) {
            result.add(toView(record, remote.get(record.getExternalNo())));
        }
        return result;
    }

    /** 批量查 ERP（≤20 一批）；ERP 不可用时只记日志，页面仍能看到台账本身的下发状态 */
    private Map<String, ErpSubcontractStatusDto> remoteByExternalNo(List<SubcontractDispatch> records) {
        Map<String, ErpSubcontractStatusDto> result = new LinkedHashMap<>();
        if (!properties.isEnabled() || records.isEmpty()) {
            return result;
        }
        List<String> externalNos = records.stream()
                .filter(r -> SubcontractDispatch.STATUS_SENT.equals(r.getStatus()))
                .map(SubcontractDispatch::getExternalNo)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        for (int i = 0; i < externalNos.size(); i += MAX_QUERY_BATCH) {
            List<String> batch = externalNos.subList(i, Math.min(externalNos.size(), i + MAX_QUERY_BATCH));
            try {
                for (ErpSubcontractStatusDto dto : client.fetchSubcontracts(batch)) {
                    result.put(dto.getExternalNo(), dto);
                }
            } catch (ErpCallException e) {
                log.warn("查询 ERP 委外单失败（台账照常展示）：{}", e.getMessage());
            }
        }
        return result;
    }

    private SubcontractDispatchView toView(SubcontractDispatch record, ErpSubcontractStatusDto remote) {
        SubcontractDispatchView view = new SubcontractDispatchView();
        view.setId(record.getId());
        view.setDocNo(record.getDocNo());
        view.setOperationTaskId(record.getOperationTaskId());
        view.setOperationSeq(record.getOperationSeq());
        view.setOperationCode(record.getOperationCode());
        view.setOperationName(record.getOperationName());
        view.setSupplierId(record.getSupplierId());
        view.setSupplierName(record.getSupplierName());
        view.setQty(record.getQty());
        view.setUnitPrice(record.getUnitPrice());
        view.setProcessingAmount(record.getProcessingAmount());
        view.setErpBizNo(record.getErpBizNo());
        view.setStatus(record.getStatus());
        view.setErrorMsg(record.getErrorMsg());
        // M121：台账镜像的累计退料量（ERP 不可用时页面回落用）
        view.setReturnedQty(record.getReturnedQty());
        if (remote != null) {
            view.setErpStatus(remote.getStatus());
            // ERP 侧单号以查询结果为准：下发时 ERP 可能已按业务键回了一张老单
            if (StringUtils.hasText(remote.getBizNo())) {
                view.setErpBizNo(remote.getBizNo());
            }
            view.setComponents(componentsOf(remote));
            // M120：成品级收货量取 ERP 行（本单只一行；多行时以首行为准，页面收货也按单行走）
            if (remote.getItems() != null && !remote.getItems().isEmpty()) {
                ErpSubcontractStatusDto.Item finished = remote.getItems().get(0);
                view.setReceivedQty(finished.getReceivedQty());
                view.setPendingQty(finished.getPendingQty());
            }
        }
        return view;
    }

    private List<SubcontractDispatchView.Component> componentsOf(ErpSubcontractStatusDto remote) {
        List<SubcontractDispatchView.Component> result = new ArrayList<>();
        if (remote.getItems() == null) {
            return result;
        }
        for (ErpSubcontractStatusDto.Item item : remote.getItems()) {
            if (item.getComponents() == null) {
                continue;
            }
            for (ErpSubcontractStatusDto.Component comp : item.getComponents()) {
                SubcontractDispatchView.Component view = new SubcontractDispatchView.Component();
                view.setMaterialId(comp.getMaterialId());
                view.setMaterialCode(comp.getMaterialCode());
                view.setMaterialName(comp.getMaterialName());
                view.setRequiredQty(comp.getRequiredQty());
                view.setIssuedQty(comp.getIssuedQty());
                // M121：已退 / 可退——可退量取 ERP 口径（MES 不算 consumed，收货比例只有 ERP 知道）
                view.setReturnedQty(comp.getReturnedQty());
                view.setReturnableQty(comp.getReturnableQty());
                view.setPendingQty(comp.getPendingQty());
                result.add(view);
            }
        }
        return result;
    }
}
