package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkReport;

import java.util.List;

/** 工序任务执行服务：状态迁移走 States.OPERATION_TASK 白名单 */
public interface OperationTaskService extends IService<OperationTask> {

    /** 派工：PENDING → DISPATCHED。守卫：前序工序已完成 */
    OperationTask dispatch(Long id, Long assigneeId, Long stationId, Long equipmentId);

    /** 开工：DISPATCHED → IN_PROGRESS。首个开工联动工单 RELEASED → IN_PROGRESS */
    OperationTask start(Long id);

    /** 暂停：IN_PROGRESS → PAUSED（原因必填） */
    void pause(Long id, String reason);

    /** 恢复：PAUSED → IN_PROGRESS */
    void resume(Long id);

    /** 报工并确认（一期提交即确认）。守卫：累计合格+报废 ≤ 计划；clientRef 幂等 */
    WorkReport report(Long taskId, ReportRequest request);

    /** 工序完工：IN_PROGRESS → COMPLETED。守卫：该工序数量已报满 */
    void completeTask(Long id);

    /** 该工序的报工流水（按时间倒序） */
    List<WorkReport> reports(Long taskId);
}
