package com.yichen.mes.quality.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.quality.entity.InspectionItem;
import com.yichen.mes.quality.entity.InspectionPlan;
import com.yichen.mes.quality.mapper.InspectionItemMapper;
import com.yichen.mes.quality.mapper.InspectionPlanMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** 检验计划服务（含检验项查询辅助） */
@Service
@RequiredArgsConstructor
public class InspectionPlanService extends ServiceImpl<InspectionPlanMapper, InspectionPlan> {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private final InspectionItemMapper itemMapper;

    @Transactional(rollbackFor = Exception.class)
    public InspectionPlan create(InspectionPlan plan) {
        if (plan.getCode() == null || plan.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "计划编码必填");
        }
        if (plan.getInspectionType() == null || plan.getInspectionType().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "检验类型必填");
        }
        plan.setStatus("ENABLED");
        save(plan);
        return plan;
    }

    public List<InspectionItem> items(Long inspectionOrderId) {
        return itemMapper.selectList(Wrappers.<InspectionItem>lambdaQuery()
                .eq(InspectionItem::getInspectionOrderId, inspectionOrderId));
    }
}
