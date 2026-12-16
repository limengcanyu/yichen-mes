package com.yichen.mes.quality.listener;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.execution.dto.FinishedGoodsQuality;
import com.yichen.mes.execution.service.FinishedGoodsQualityPort;
import com.yichen.mes.quality.entity.InspectionOrder;
import com.yichen.mes.quality.mapper.InspectionOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 质量模块提供的成品质量结论：取该工单最新一张已确认（CONFIRMED）检验单的判定。
 * 优先终检（inspectionType=FINAL），没有终检再取任一类型的最新一张。
 * 只做标记，不阻塞完工——实物已产出，ERP 账必须先对上。
 */
@Primary
@Component
@RequiredArgsConstructor
public class QualityFinishedGoodsPort implements FinishedGoodsQualityPort {

    private final InspectionOrderMapper inspectionOrderMapper;

    @Override
    public FinishedGoodsQuality resolve(Long workOrderId) {
        if (workOrderId == null) {
            return FinishedGoodsQuality.uninspected();
        }
        InspectionOrder order = latest(workOrderId, "FINAL");
        if (order == null) {
            order = latest(workOrderId, null);
        }
        if (order == null) {
            return FinishedGoodsQuality.uninspected();
        }
        return new FinishedGoodsQuality(toStatus(order.getResult()), order.getDocNo());
    }

    private InspectionOrder latest(Long workOrderId, String inspectionType) {
        return inspectionOrderMapper.selectOne(Wrappers.<InspectionOrder>lambdaQuery()
                .eq(InspectionOrder::getWorkOrderId, workOrderId)
                .eq(InspectionOrder::getStatus, "CONFIRMED")
                .eq(inspectionType != null, InspectionOrder::getInspectionType, inspectionType)
                .orderByDesc(InspectionOrder::getInspectedAt)
                .orderByDesc(InspectionOrder::getId)
                .last("LIMIT 1"));
    }

    private String toStatus(String result) {
        if ("PASS".equals(result)) {
            return FinishedGoodsQuality.QUALIFIED;
        }
        if ("CONCESSION".equals(result)) {
            return FinishedGoodsQuality.CONCESSION;
        }
        if ("FAIL".equals(result)) {
            return FinishedGoodsQuality.UNQUALIFIED;
        }
        return FinishedGoodsQuality.UNINSPECTED;
    }
}
