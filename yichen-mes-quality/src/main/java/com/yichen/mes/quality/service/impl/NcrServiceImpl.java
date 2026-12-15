package com.yichen.mes.quality.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.statemachine.States;
import com.yichen.mes.quality.dto.NcrCreateRequest;
import com.yichen.mes.quality.entity.InspectionOrder;
import com.yichen.mes.quality.entity.Ncr;
import com.yichen.mes.quality.mapper.InspectionOrderMapper;
import com.yichen.mes.quality.mapper.NcrMapper;
import com.yichen.mes.quality.service.InspectionService;
import com.yichen.mes.quality.service.NcrService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** NCR 服务实现 */
@Service
@RequiredArgsConstructor
public class NcrServiceImpl extends ServiceImpl<NcrMapper, Ncr> implements NcrService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private final InspectionOrderMapper inspectionMapper;
    private final InspectionService inspectionService;
    private final OperationTaskReworkCreator reworkCreator;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Ncr create(NcrCreateRequest request) {
        if (request.getDefectCode() == null || request.getDefectCode().isBlank()
                || request.getQty() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "缺陷代码和不合格数量必填");
        }
        Ncr ncr = new Ncr();
        ncr.setDocNo(nextDocNo());
        ncr.setInspectionOrderId(request.getInspectionOrderId());
        ncr.setSourceType(request.getSourceType() == null ? "PRODUCTION" : request.getSourceType());
        ncr.setDefectCode(request.getDefectCode());
        ncr.setDescription(request.getDescription());
        ncr.setQty(request.getQty());
        ncr.setStatus("OPEN");
        save(ncr);
        return ncr;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void review(Long id) {
        Ncr ncr = mustGet(id);
        States.assertTransition(States.NCR, "NCR", ncr.getStatus(), "REVIEWING");
        ncr.setStatus("REVIEWING");
        updateById(ncr);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void reject(Long id, String opinion) {
        Ncr ncr = mustGet(id);
        States.assertTransition(States.NCR, "NCR", ncr.getStatus(), "OPEN");
        if (opinion == null || opinion.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退回意见必填");
        }
        ncr.setStatus("OPEN");
        ncr.setRemark(opinion);
        updateById(ncr);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void process(Long id, String disposition, String reviewerId) {
        Ncr ncr = mustGet(id);
        States.assertTransition(States.NCR, "NCR", ncr.getStatus(), "PROCESSING");
        if (disposition == null || disposition.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置方式必填");
        }
        ncr.setDisposition(disposition);
        ncr.setReviewerId(reviewerId == null ? 0L : Long.valueOf(reviewerId));
        ncr.setReviewedAt(LocalDateTime.now());
        ncr.setStatus("PROCESSING");
        updateById(ncr);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void close(Long id, String result) {
        Ncr ncr = mustGet(id);
        States.assertTransition(States.NCR, "NCR", ncr.getStatus(), "CLOSED");

        if ("REWORK".equals(ncr.getDisposition())) {
            // 返工必须有复检 PASS 单
            if (ncr.getReinspectionOrderId() == null) {
                throw new BusinessException(ErrorCode.NCR_REWORK_REINSPECT_REQUIRED,
                        "返工品必须先关联复检合格单");
            }
            InspectionOrder reinspection = inspectionMapper.selectById(ncr.getReinspectionOrderId());
            if (reinspection == null || !"CONFIRMED".equals(reinspection.getStatus())
                    || !"PASS".equals(reinspection.getResult())) {
                throw new BusinessException(ErrorCode.NCR_REWORK_REINSPECT_REQUIRED);
            }
        }

        ncr.setStatus("CLOSED");
        ncr.setRemark(result);
        updateById(ncr);

        // 返工闭环：生成返工工序任务（复用原工序定义）
        if ("REWORK".equals(ncr.getDisposition())) {
            Long taskId = reworkCreator.createReworkTask(ncr);
            ncr.setReworkTaskId(taskId);
            updateById(ncr);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void linkReinspection(Long id, Long inspectionOrderId) {
        Ncr ncr = mustGet(id);
        InspectionOrder reinspection = inspectionMapper.selectById(inspectionOrderId);
        if (reinspection == null || !"CONFIRMED".equals(reinspection.getStatus())
                || !"PASS".equals(reinspection.getResult())) {
            throw new BusinessException(ErrorCode.NCR_REWORK_REINSPECT_REQUIRED,
                    "复检单必须已确认且判定 PASS");
        }
        ncr.setReinspectionOrderId(inspectionOrderId);
        updateById(ncr);
    }

    @Override
    public Ncr get(Long id) {
        return mustGet(id);
    }

    private Ncr mustGet(Long id) {
        Ncr ncr = getById(id);
        if (ncr == null) {
            throw new BusinessException(ErrorCode.NCR_NOT_FOUND);
        }
        return ncr;
    }

    private String nextDocNo() {
        String head = "NCR" + LocalDate.now().format(DATE);
        long count = count(Wrappers.<Ncr>lambdaQuery().likeRight(Ncr::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }
}
