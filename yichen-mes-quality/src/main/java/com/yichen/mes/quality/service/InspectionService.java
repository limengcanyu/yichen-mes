package com.yichen.mes.quality.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.quality.dto.ItemRequest;
import com.yichen.mes.quality.dto.JudgeRequest;
import com.yichen.mes.quality.entity.InspectionOrder;

import java.math.BigDecimal;
import java.util.List;

/** 检验单服务 */
public interface InspectionService extends IService<InspectionOrder> {

    /** 创建检验单（QIyyyyMMddNNNN，CREATED） */
    InspectionOrder create(Long planId, Long workOrderId, Long operationTaskId,
                           String batchNo, BigDecimal sampleQty, String inspectorId);

    /** 开始检验：CREATED → IN_PROGRESS */
    void start(Long id);

    /** 记录检验项（IN_PROGRESS 阶段可增删） */
    void recordItems(Long id, List<ItemRequest> items);

    /** 检验判定：IN_PROGRESS → COMPLETED；有 NG 项必须判 FAIL；CONCESSION 需审批人和原因 */
    void judge(Long id, JudgeRequest request);

    /** 审核确认：COMPLETED → CONFIRMED；审核人不可与检验人相同；FAIL 自动生成 NCR */
    void confirm(Long id, Long reviewerId);

    /** 发起复检：CONFIRMED → REINSPECTING，返回新检验单 */
    InspectionOrder reinspect(Long id);

    /** 指定工序任务是否有检验合格记录（PASS 或 CONCESSION 且 CONFIRMED） */
    boolean isPassedForTask(Long operationTaskId);

    /** 完成复检并关联到 NCR：新检验单判定+确认后写回 ncr.reinspection_order_id */
    void confirmReinspection(Long ncrId, Long inspectionOrderId);
}
