package com.yichen.mes.openapi.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.SubcontractDispatch;
import com.yichen.mes.execution.entity.SubcontractReceipt;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.SubcontractDispatchMapper;
import com.yichen.mes.execution.mapper.SubcontractReceiptMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSubcontractReceiptRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractReceiptResponse;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import com.yichen.mes.openapi.dto.SubcontractReceiptCreateRequest;
import com.yichen.mes.openapi.dto.SubcontractReceiptView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * M120 委外收货：外协厂送回成品 → ERP 委外收货（入库 + 凭证 + 加工费应付）→ MES 落台账。
 *
 * <p>五条约束（{@code docs/subcontract-receipt-design.md}）：</p>
 * <ul>
 *   <li>D1 只做末工序委外收货：中间工序回收进在制的语义留 M121，本期明确不支持；</li>
 *   <li>D2 唯一入库点是 ERP 委外收货：MES 完工入库按「已收量」扣减（见 {@code WorkOrderCompletedHandler}），
 *       所以这里<b>绝不能</b>再调 {@code /inventory/inbound}；</li>
 *   <li>D3 成本不重算：料钱、加工费、合计全部取 ERP 回执；</li>
 *   <li>D5 同步调用、不新增 outbox topic：收货没有本地扣减，只有「外部写 + 落台账」；失败把
 *       ERP 的 code/message 原样抛给页面（不吞、不落失败台账）；</li>
 *   <li>幂等：key = {@code SUBCON_RCPT:{dispatchId}:{seqNo}}，seqNo = 台账已有行数 + 1。并发连点时
 *       第二次插入撞 {@code uk_wo_subcontract_receipt_seq}，判幂等回既有行（不靠「先查后插」，AGENTS 坑 25）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SubcontractReceiptService {

    private static final String DOC_NO_PREFIX = "SRD";
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    private final SubcontractDispatchMapper dispatchMapper;
    private final SubcontractReceiptMapper receiptMapper;
    private final WorkOrderMapper workOrderMapper;
    private final OperationTaskMapper operationTaskMapper;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;

    /** 收货：先查 ERP 待收量做前置提示，再同步调 ERP，成功才落台账 */
    public SubcontractReceiptView receipt(SubcontractReceiptCreateRequest req) {
        if (req == null || req.getDispatchId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "缺少委外下发台账 id");
        }
        if (req.getQuantity() == null || req.getQuantity().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收货数量必须大于 0");
        }
        SubcontractDispatch dispatch = dispatchMapper.selectById(req.getDispatchId());
        if (dispatch == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "委外下发台账不存在：" + req.getDispatchId());
        }
        if (!SubcontractDispatch.STATUS_SENT.equals(dispatch.getStatus()) || !StringUtils.hasText(dispatch.getErpBizNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该委外工序尚未下发成功，不能收货");
        }
        WorkOrder order = workOrderMapper.selectById(dispatch.getWorkOrderId());
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在：" + dispatch.getWorkOrderId());
        }
        // D1：本期只支持末工序委外收货。中间工序回收进在制（ERP 库存 vs MES 现场账对不平）留 M121，
        // 这里显式拒掉而不是「先按末工序逻辑收进来」——错的账比不收更贵。
        Integer lastSeq = lastOperationSeq(order.getId());
        if (lastSeq != null && dispatch.getOperationSeq() != null && !lastSeq.equals(dispatch.getOperationSeq())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "中间工序委外的收货请在 ERP 处理（M121 支持）：第 " + dispatch.getOperationSeq()
                            + " 道不是末工序（末工序为第 " + lastSeq + " 道）");
        }

        LocalDate receiptDate = req.getReceiptDate() == null ? LocalDate.now() : req.getReceiptDate();
        int seqNo = nextSeqNo(dispatch.getId());
        String idemKey = idempotencyKey(dispatch.getId(), seqNo);

        // 成品行只能从 ERP 委外单回读：ERP 的 materialId 与 MES 的物料 id 不是一套编号
        // （M118/M119 手工建单用的是 ERP 自家 id），拿 order.productMaterialId 去匹配必然落空。
        ErpSubcontractStatusDto.Item finished = resolveFinishedItem(dispatch);
        BigDecimal pending = finished.getPendingQty() != null ? nz(finished.getPendingQty())
                : nz(finished.getQuantity()).subtract(nz(finished.getReceivedQty()));
        if (req.getQuantity().compareTo(pending) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "收货数量超过待收量（成品物料 " + finished.getMaterialId() + " 还可收 "
                            + pending.stripTrailingZeros().toPlainString() + "）");
        }

        ErpSubcontractReceiptRequest request = new ErpSubcontractReceiptRequest();
        request.setIdempotencyKey(idemKey);
        request.setReceiptDate(receiptDate);
        ErpSubcontractReceiptRequest.Line line = new ErpSubcontractReceiptRequest.Line();
        line.setMaterialId(finished.getMaterialId());
        line.setQuantity(req.getQuantity());
        line.setBatchNo(req.getBatchNo());
        line.setSerialNos(req.getSerialNos());
        request.setLines(new ArrayList<>(List.of(line)));

        ErpSubcontractReceiptResponse response;
        try {
            response = client.subcontractReceipt(dispatch.getErpBizNo(), request);
        } catch (ErpCallException e) {
            // 不吞：页面要看到 ERP 的原话（超收 / 单据状态 / 幂等冲突各不一样）
            throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "ERP 委外收货失败：" + e.getMessage());
        }
        if (!StringUtils.hasText(response.getReceiptNo())) {
            throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "ERP 未返回收货单号，台账未落（请到 ERP 核对是否已入库）");
        }

        SubcontractReceipt record = new SubcontractReceipt();
        record.setDocNo(nextDocNo());
        record.setDispatchId(dispatch.getId());
        record.setDispatchDocNo(dispatch.getDocNo());
        record.setWorkOrderId(dispatch.getWorkOrderId());
        record.setWorkOrderDocNo(dispatch.getWorkOrderDocNo());
        record.setOperationTaskId(dispatch.getOperationTaskId());
        record.setOperationSeq(dispatch.getOperationSeq());
        record.setReceiptDate(receiptDate);
        record.setQuantity(req.getQuantity());
        record.setComponentCostAmount(nz(response.getComponentCostAmount()));
        record.setProcessingAmount(nz(response.getProcessingAmount()));
        record.setTotalAmount(nz(response.getTotalAmount()));
        record.setErpReceiptNo(response.getReceiptNo());
        record.setStatus(SubcontractReceipt.STATUS_POSTED);
        record.setSeqNo(seqNo);
        record.setIdempotencyKey(idemKey);
        record.setRemark("委外收货：ERP " + response.getReceiptNo());
        try {
            receiptMapper.insert(record);
        } catch (DuplicateKeyException e) {
            // 并发/重试：ERP 已幂等回同一张单，本次插入撞 seq 或 erp_receipt_no 唯一索引 → 回既有行
            SubcontractReceipt existing = existingOf(dispatch.getId(), seqNo, response.getReceiptNo());
            if (existing == null) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                        "收货单 " + response.getReceiptNo() + " 已存在但台账查不到，请刷新页面核对");
            }
            log.info("委外收货幂等命中：{} → ERP {}（台账 {}）", idemKey, response.getReceiptNo(), existing.getDocNo());
            return toView(existing);
        }
        log.info("委外收货成功：工单 {} 工序 {} 收 {} → ERP {}（料钱 {} 加工费 {}）", dispatch.getWorkOrderDocNo(),
                dispatch.getOperationSeq(), req.getQuantity(), response.getReceiptNo(),
                record.getComponentCostAmount(), record.getProcessingAmount());
        return toView(record);
    }

    /** 某工单的收货台账（倒序：最新一次在最上面） */
    public List<SubcontractReceiptView> list(Long workOrderId) {
        List<SubcontractReceipt> records = receiptMapper.selectList(Wrappers.<SubcontractReceipt>lambdaQuery()
                .eq(SubcontractReceipt::getWorkOrderId, workOrderId)
                .orderByDesc(SubcontractReceipt::getId));
        List<SubcontractReceiptView> result = new ArrayList<>();
        for (SubcontractReceipt record : records) {
            result.add(toView(record));
        }
        return result;
    }

    /**
     * 工单委外已收数量：完工入库要按它扣减（D2）。
     *
     * <p>只算 {@code POSTED} 行；本表没有删除路径，所以「已收」是单调不减的事实。</p>
     */
    public BigDecimal receivedQtyOf(Long workOrderId) {
        if (workOrderId == null) {
            return BigDecimal.ZERO;
        }
        List<SubcontractReceipt> records = receiptMapper.selectList(Wrappers.<SubcontractReceipt>lambdaQuery()
                .eq(SubcontractReceipt::getWorkOrderId, workOrderId)
                .eq(SubcontractReceipt::getStatus, SubcontractReceipt.STATUS_POSTED));
        BigDecimal total = BigDecimal.ZERO;
        for (SubcontractReceipt record : records) {
            total = total.add(nz(record.getQuantity()));
        }
        return total;
    }

    /** 工单最后一道工序的 seq：末工序委外才允许在 MES 侧收货 */
    private Integer lastOperationSeq(Long workOrderId) {
        List<OperationTask> tasks = operationTaskMapper.selectList(Wrappers.<OperationTask>lambdaQuery()
                .eq(OperationTask::getWorkOrderId, workOrderId));
        Integer last = null;
        for (OperationTask task : tasks) {
            if (task.getSeq() != null && (last == null || task.getSeq() > last)) {
                last = task.getSeq();
            }
        }
        return last;
    }

    /**
     * 取 ERP 委外单的成品行（本单只建一行，取第一条）。
     *
     * <p>拿不到就报错而不是用 MES 的 productMaterialId 兜底：两个系统的物料编号不同源，
     * 兜底过去 ERP 会以「该委外单没有这个成品行」拒掉，报错反而掩盖真因。</p>
     */
    private ErpSubcontractStatusDto.Item resolveFinishedItem(SubcontractDispatch dispatch) {
        if (!properties.isEnabled()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "ERP 集成未启用，无法收货");
        }
        if (!StringUtils.hasText(dispatch.getExternalNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外下发台账缺少 externalNo，无法定位 ERP 委外单");
        }
        try {
            for (ErpSubcontractStatusDto dto : client.fetchSubcontracts(List.of(dispatch.getExternalNo()))) {
                if (dto.getItems() == null || dto.getItems().isEmpty()) {
                    continue;
                }
                return dto.getItems().get(0);
            }
        } catch (ErpCallException e) {
            throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "查询 ERP 委外单失败：" + e.getMessage());
        }
        throw new BusinessException(ErrorCode.ERP_DATA_NOT_FOUND,
                "ERP 里查不到委外单 " + dispatch.getErpBizNo() + " 的成品行（externalNo " + dispatch.getExternalNo() + "）");
    }

    private SubcontractReceipt existingOf(Long dispatchId, int seqNo, String erpReceiptNo) {
        List<SubcontractReceipt> bySeq = receiptMapper.selectList(Wrappers.<SubcontractReceipt>lambdaQuery()
                .eq(SubcontractReceipt::getDispatchId, dispatchId)
                .eq(SubcontractReceipt::getSeqNo, seqNo)
                .last("LIMIT 1"));
        if (!bySeq.isEmpty()) {
            return bySeq.get(0);
        }
        List<SubcontractReceipt> byNo = receiptMapper.selectList(Wrappers.<SubcontractReceipt>lambdaQuery()
                .eq(SubcontractReceipt::getErpReceiptNo, erpReceiptNo)
                .last("LIMIT 1"));
        return byNo.isEmpty() ? null : byNo.get(0);
    }

    private int nextSeqNo(Long dispatchId) {
        Long count = receiptMapper.selectCount(Wrappers.<SubcontractReceipt>lambdaQuery()
                .eq(SubcontractReceipt::getDispatchId, dispatchId));
        return (int) ((count == null ? 0 : count) + 1);
    }

    private String idempotencyKey(Long dispatchId, int seqNo) {
        return "SUBCON_RCPT:" + dispatchId + ":" + seqNo;
    }

    private String nextDocNo() {
        String head = DOC_NO_PREFIX + LocalDate.now().format(MONTH);
        Long count = receiptMapper.selectCount(Wrappers.<SubcontractReceipt>lambdaQuery()
                .likeRight(SubcontractReceipt::getDocNo, head));
        return head + String.format("%04d", (count == null ? 0 : count) + 1);
    }

    private SubcontractReceiptView toView(SubcontractReceipt record) {
        SubcontractReceiptView view = new SubcontractReceiptView();
        view.setId(record.getId());
        view.setDocNo(record.getDocNo());
        view.setDispatchId(record.getDispatchId());
        view.setDispatchDocNo(record.getDispatchDocNo());
        view.setWorkOrderId(record.getWorkOrderId());
        view.setWorkOrderDocNo(record.getWorkOrderDocNo());
        view.setOperationTaskId(record.getOperationTaskId());
        view.setOperationSeq(record.getOperationSeq());
        view.setReceiptDate(record.getReceiptDate());
        view.setQuantity(nz(record.getQuantity()));
        view.setComponentCostAmount(nz(record.getComponentCostAmount()));
        view.setProcessingAmount(nz(record.getProcessingAmount()));
        view.setTotalAmount(nz(record.getTotalAmount()));
        view.setErpReceiptNo(record.getErpReceiptNo());
        view.setStatus(record.getStatus());
        view.setSeqNo(record.getSeqNo());
        return view;
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

}
