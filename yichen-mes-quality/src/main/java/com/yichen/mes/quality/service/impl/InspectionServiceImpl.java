package com.yichen.mes.quality.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.statemachine.States;
import com.yichen.mes.framework.security.SecurityUtils;
import com.yichen.mes.quality.dto.ItemRequest;
import com.yichen.mes.quality.dto.JudgeRequest;
import com.yichen.mes.quality.entity.InspectionItem;
import com.yichen.mes.quality.entity.InspectionOrder;
import com.yichen.mes.quality.entity.InspectionPlan;
import com.yichen.mes.quality.entity.Ncr;
import com.yichen.mes.quality.mapper.InspectionItemMapper;
import com.yichen.mes.quality.mapper.InspectionOrderMapper;
import com.yichen.mes.quality.mapper.InspectionPlanMapper;
import com.yichen.mes.quality.mapper.NcrMapper;
import com.yichen.mes.quality.service.InspectionService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** 检验单服务实现 */
@Service
@RequiredArgsConstructor
public class InspectionServiceImpl extends ServiceImpl<InspectionOrderMapper, InspectionOrder>
        implements InspectionService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private final InspectionItemMapper itemMapper;
    private final InspectionPlanMapper planMapper;
    private final NcrMapper ncrMapper;
    private final ApplicationEventPublisher eventPublisher;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public InspectionOrder create(Long planId, Long workOrderId, Long operationTaskId,
                                  String batchNo, BigDecimal sampleQty, String inspectorId) {
        // 检验类型从计划继承：成品质量结论要靠 FINAL 区分终检与过程检验，
        // 不继承的话检验单的 inspection_type 永远是空，终检优先规则形同虚设
        InspectionPlan plan = planMapper.selectById(planId);
        if (plan == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "检验计划不存在");
        }
        InspectionOrder order = new InspectionOrder();
        order.setDocNo(nextDocNo());
        order.setPlanId(planId);
        order.setInspectionType(plan.getInspectionType());
        order.setWorkOrderId(workOrderId);
        order.setOperationTaskId(operationTaskId);
        order.setBatchNo(batchNo);
        order.setSampleQty(sampleQty);
        order.setInspectorId(inspectorId == null ? SecurityUtils.currentUserId() : Long.valueOf(inspectorId));
        order.setStatus("CREATED");
        save(order);
        return order;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void start(Long id) {
        InspectionOrder order = mustGet(id);
        States.assertTransition(States.INSPECTION_ORDER, "检验单", order.getStatus(), "IN_PROGRESS");
        if (order.getSampleQty() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "抽样数量必填");
        }
        order.setStatus("IN_PROGRESS");
        updateById(order);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void recordItems(Long id, List<ItemRequest> items) {
        InspectionOrder order = mustGet(id);
        if (!"IN_PROGRESS".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "只有检验中的检验单可记录检验项");
        }
        for (ItemRequest item : items) {
            InspectionItem entity = new InspectionItem();
            entity.setInspectionOrderId(id);
            entity.setItemName(item.getItemName());
            entity.setSpec(item.getSpec());
            entity.setMeasuredValue(item.getMeasuredValue());
            entity.setUpper(item.getUpper());
            entity.setLower(item.getLower());
            entity.setUnit(item.getUnit());
            entity.setMethod(item.getMethod());
            entity.setJudgement(item.getJudgement());
            itemMapper.insert(entity);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void judge(Long id, JudgeRequest request) {
        InspectionOrder order = mustGet(id);
        States.assertTransition(States.INSPECTION_ORDER, "检验单", order.getStatus(), "COMPLETED");

        List<InspectionItem> items = itemMapper.selectList(
                Wrappers.<InspectionItem>lambdaQuery().eq(InspectionItem::getInspectionOrderId, id));
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.INSPECTION_ITEM_MISSING);
        }
        boolean anyNg = items.stream().anyMatch(i -> "NG".equals(i.getJudgement()));
        String result = request.getResult();
        if (result == null || result.isBlank()) {
            result = anyNg ? "FAIL" : "PASS";
        }
        if (anyNg && !"FAIL".equals(result) && !"CONCESSION".equals(result)) {
            throw new BusinessException(ErrorCode.INSPECTION_JUDGE_ERROR, "存在 NG 检验项，必须判定为 FAIL 或让步接收");
        }
        if ("CONCESSION".equals(result)
                && (request.getConcessionApproverId() == null
                    || request.getConcessionReason() == null || request.getConcessionReason().isBlank())) {
            throw new BusinessException(ErrorCode.INSPECTION_CONCESSION_ERROR);
        }

        order.setResult(result);
        if (request.getConcessionApproverId() != null) {
            order.setConcessionApproverId(request.getConcessionApproverId());
            order.setConcessionReason(request.getConcessionReason());
        }
        order.setInspectedAt(LocalDateTime.now());
        order.setStatus("COMPLETED");
        updateById(order);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void confirm(Long id, Long reviewerId) {
        InspectionOrder order = mustGet(id);
        States.assertTransition(States.INSPECTION_ORDER, "检验单", order.getStatus(), "CONFIRMED");
        Long reviewer = reviewerId == null ? SecurityUtils.currentUserId() : reviewerId;
        if (reviewer != null && reviewer.equals(order.getInspectorId())) {
            throw new BusinessException(ErrorCode.INSPECTION_REVIEW_ERROR);
        }
        order.setReviewerId(reviewer);
        order.setStatus("CONFIRMED");
        updateById(order);

        // 判定规则：FAIL 自动生成 NCR（除非明确豁免）
        if ("FAIL".equals(order.getResult())) {
            Ncr ncr = new Ncr();
            ncr.setDocNo(ncrDocNo());
            ncr.setInspectionOrderId(id);
            ncr.setSourceType("INSPECTION");
            ncr.setDefectCode("INSPECTION_FAIL");
            ncr.setDescription("检验单 " + order.getDocNo() + " 判定 FAIL 自动生成");
            ncr.setQty(order.getSampleQty());
            ncr.setStatus("OPEN");
            ncrMapper.insert(ncr);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public InspectionOrder reinspect(Long id) {
        InspectionOrder original = mustGet(id);
        States.assertTransition(States.INSPECTION_ORDER, "检验单", original.getStatus(), "REINSPECTING");
        if (!"FAIL".equals(original.getResult()) && !"CONCESSION".equals(original.getResult())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "仅 FAIL/CONCESSION 可发起复检");
        }
        original.setStatus("REINSPECTING");
        updateById(original);

        InspectionOrder reinspection = new InspectionOrder();
        reinspection.setDocNo(nextDocNo());
        reinspection.setPlanId(original.getPlanId());
        reinspection.setWorkOrderId(original.getWorkOrderId());
        reinspection.setOperationTaskId(original.getOperationTaskId());
        reinspection.setBatchNo(original.getBatchNo());
        reinspection.setSampleQty(original.getSampleQty());
        reinspection.setInspectorId(original.getInspectorId());
        reinspection.setReinspectOf(id);
        reinspection.setStatus("CREATED");
        save(reinspection);
        return reinspection;
    }

    @Override
    public boolean isPassedForTask(Long operationTaskId) {
        if (operationTaskId == null) {
            return false;
        }
        return count(Wrappers.<InspectionOrder>lambdaQuery()
                .eq(InspectionOrder::getOperationTaskId, operationTaskId)
                .eq(InspectionOrder::getStatus, "CONFIRMED")
                .in(InspectionOrder::getResult, "PASS", "CONCESSION")) > 0;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void confirmReinspection(Long ncrId, Long inspectionOrderId) {
        InspectionOrder reinspection = mustGet(inspectionOrderId);
        if (!"CONFIRMED".equals(reinspection.getStatus()) || !"PASS".equals(reinspection.getResult())) {
            throw new BusinessException(ErrorCode.NCR_REWORK_REINSPECT_REQUIRED);
        }
        Ncr ncr = ncrMapper.selectById(ncrId);
        if (ncr == null) {
            throw new BusinessException(ErrorCode.NCR_NOT_FOUND);
        }
        ncr.setReinspectionOrderId(inspectionOrderId);
        ncrMapper.updateById(ncr);
    }

    private InspectionOrder mustGet(Long id) {
        InspectionOrder order = getById(id);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "检验单不存在");
        }
        return order;
    }

    private String nextDocNo() {
        String head = "QI" + LocalDate.now().format(DATE);
        long count = count(Wrappers.<InspectionOrder>lambdaQuery().likeRight(InspectionOrder::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }

    private String ncrDocNo() {
        String head = "NCR" + LocalDate.now().format(DATE);
        long count = ncrMapper.selectCount(Wrappers.<Ncr>lambdaQuery().likeRight(Ncr::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }
}
