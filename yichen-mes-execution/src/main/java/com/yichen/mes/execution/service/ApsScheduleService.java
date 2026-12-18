package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
import com.yichen.mes.execution.entity.SchedulePlan;
import com.yichen.mes.execution.entity.SchedulePlanItem;

/** 规则排程（APS 一期） */
public interface ApsScheduleService {

    /** 预览：算出方案并落 PREVIEW（不改工单计划日期） */
    ApsPlanView preview(ApsPlanRequest request);

    /** 应用：改 APPLIED，回写工单计划日期，并取代同批工单的旧方案 */
    ApsPlanView apply(Long planId);

    IPage<SchedulePlan> page(long pageNum, long pageSize);

    ApsPlanView detail(Long planId);

    /** 下达时回填任务计划时间用：最近一次已应用的排程，找不到返回 null */
    SchedulePlanItem findAppliedItem(Long workOrderId, Integer seq);
}
