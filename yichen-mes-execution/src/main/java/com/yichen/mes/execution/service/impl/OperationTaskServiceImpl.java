package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.WorkReportMapper;
import com.yichen.mes.execution.service.BackflushService;
import com.yichen.mes.execution.service.OperationInspectionGuard;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.statemachine.States;
import com.yichen.mes.framework.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 工序任务执行服务实现。
 * 数量不变量（docs/domain-model.md）：累计合格数 + 报废数 ≤ 计划数量；
 * 顺序不变量：前序工序未完成不可派工；已确认报工只可冲销。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OperationTaskServiceImpl extends ServiceImpl<OperationTaskMapper, OperationTask>
        implements OperationTaskService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private final WorkReportMapper reportMapper;
    private final BackflushService backflushService;
    private final OperationMapper operationMapper;
    private final WorkOrderService workOrderService;
    private final OperationInspectionGuard inspectionGuard;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OperationTask dispatch(Long id, Long assigneeId, Long stationId, Long equipmentId) {
        OperationTask task = mustGet(id);
        States.assertTransition(States.OPERATION_TASK, "工序任务", task.getStatus(), "DISPATCHED");
        assertPredecessorsCompleted(task);
        task.setAssigneeId(assigneeId);
        task.setStationId(stationId);
        task.setEquipmentId(equipmentId);
        task.setStatus("DISPATCHED");
        updateById(task);
        return task;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OperationTask start(Long id) {
        OperationTask task = mustGet(id);
        States.assertTransition(States.OPERATION_TASK, "工序任务", task.getStatus(), "IN_PROGRESS");
        task.setStatus("IN_PROGRESS");
        task.setStartedAt(LocalDateTime.now());
        updateById(task);
        // 首工序开工联动工单：RELEASED → IN_PROGRESS
        WorkOrder order = workOrderService.getById(task.getWorkOrderId());
        if ("RELEASED".equals(order.getStatus())) {
            order.setStatus("IN_PROGRESS");
            order.setActualStartTime(LocalDateTime.now());
            workOrderService.updateById(order);
        }
        return task;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void pause(Long id, String reason) {
        OperationTask task = mustGet(id);
        States.assertTransition(States.OPERATION_TASK, "工序任务", task.getStatus(), "PAUSED");
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "暂停原因必填");
        }
        task.setStatus("PAUSED");
        task.setRemark(reason);
        updateById(task);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void resume(Long id) {
        OperationTask task = mustGet(id);
        States.assertTransition(States.OPERATION_TASK, "工序任务", task.getStatus(), "IN_PROGRESS");
        task.setStatus("IN_PROGRESS");
        updateById(task);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public WorkReport report(Long taskId, ReportRequest request) {
        OperationTask task = mustGet(taskId);
        if (!"IN_PROGRESS".equals(task.getStatus())) {
            throw new BusinessException(ErrorCode.TASK_STATUS_ERROR, "工序任务不在执行中，不可报工");
        }
        BigDecimal qualified = request.getQualifiedQty();
        BigDecimal scrap = request.getScrapQty() == null ? BigDecimal.ZERO : request.getScrapQty();
        if (qualified.compareTo(BigDecimal.ZERO) == 0 && scrap.compareTo(BigDecimal.ZERO) == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "报工数量不能全为 0");
        }

        // 幂等：同工序 + 同 clientRef 的重复提交返回原报工单
        if (request.getClientRef() != null && !request.getClientRef().isBlank()) {
            WorkReport existing = reportMapper.selectOne(Wrappers.<WorkReport>lambdaQuery()
                    .eq(WorkReport::getOperationTaskId, taskId)
                    .eq(WorkReport::getClientRef, request.getClientRef()));
            if (existing != null) {
                return existing;
            }
        }

        // 数量不变量：累计合格 + 报废 ≤ 计划（超产走变更流程）
        BigDecimal reported = task.getQualifiedQty().add(task.getScrapQty());
        if (reported.add(qualified).add(scrap).compareTo(task.getPlanQty()) > 0) {
            throw new BusinessException(ErrorCode.QTY_OVERFLOW);
        }

        // 检验联动守卫：必检工序的检验单判定（M4 质量闭环实现，一期放行并留 TODO）

        WorkReport report = new WorkReport();
        report.setOperationTaskId(taskId);
        report.setDocNo(nextReportNo());
        report.setQualifiedQty(qualified);
        report.setScrapQty(scrap);
        report.setWorkMinutes(request.getWorkMinutes());
        report.setClientRef(request.getClientRef());
        report.setStatus("CONFIRMED");
        report.setReportedBy(SecurityUtils.currentUserId());
        report.setReportedAt(LocalDateTime.now());
        reportMapper.insert(report);

        // 累计更新工序任务
        task.setQualifiedQty(task.getQualifiedQty().add(qualified));
        task.setScrapQty(task.getScrapQty().add(scrap));
        updateById(task);

        // 工单汇总口径：producedQty 只累计末工序合格数（成品口径），scrapQty 累计所有工序报废
        WorkOrder order = workOrderService.getById(task.getWorkOrderId());
        order.setScrapQty(order.getScrapQty().add(scrap));
        int maxSeq = workOrderService.tasks(order.getId()).stream()
                .mapToInt(OperationTask::getSeq).max().orElse(task.getSeq());
        if (task.getSeq() == maxSeq) {
            order.setProducedQty(order.getProducedQty().add(qualified));
        }
        if ("RELEASED".equals(order.getStatus())) {
            order.setStatus("IN_PROGRESS");
            order.setActualStartTime(LocalDateTime.now());
        }
        workOrderService.updateById(order);

        // 有产出 → 提交后倒冲（独立事务，失败只落流水与异常，不影响本次报工）。
        // 具体扣哪些组件由 BackflushService 按「组件挂的工序」决定，这里不再限定末工序。
        if (qualified.compareTo(BigDecimal.ZERO) > 0) {
            triggerBackflush(report.getId());
        }
        return report;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void completeTask(Long id) {
        OperationTask task = mustGet(id);
        States.assertTransition(States.OPERATION_TASK, "工序任务", task.getStatus(), "COMPLETED");
        if (task.getQualifiedQty().add(task.getScrapQty()).compareTo(task.getPlanQty()) < 0) {
            throw new BusinessException(ErrorCode.TASK_INCOMPLETE);
        }
        // 检验守卫：inspectionRequired=true 的工序，检验未通过不可完工
        Operation operation = operationMapper.selectById(task.getOperationId());
        boolean required = operation != null && Boolean.TRUE.equals(operation.getInspectionRequired());
        inspectionGuard.assertInspectionPassed(id, required);
        task.setStatus("COMPLETED");
        task.setFinishedAt(LocalDateTime.now());
        updateById(task);

        // 数量级联：下一道工序的计划数 = 本工序合格数（报废导致的数量递减）
        OperationTask next = getOne(Wrappers.<OperationTask>lambdaQuery()
                .eq(OperationTask::getWorkOrderId, task.getWorkOrderId())
                .gt(OperationTask::getSeq, task.getSeq())
                .orderByAsc(OperationTask::getSeq)
                .last("LIMIT 1"), false);
        if (next != null) {
            next.setPlanQty(task.getQualifiedQty());
            updateById(next);
        }
    }

    @Override
    public List<WorkReport> reports(Long taskId) {
        return reportMapper.selectList(Wrappers.<WorkReport>lambdaQuery()
                .eq(WorkReport::getOperationTaskId, taskId)
                .orderByDesc(WorkReport::getReportedAt));
    }

    /**
     * 报工提交后触发倒冲：afterCommit 保证事务已落地（倒冲的独立事务能看到本次报工与工单累计），
     * 且倒冲异常不会反向污染报工事务。
     */
    private void triggerBackflush(Long reportId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            safeBackflush(reportId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                safeBackflush(reportId);
            }
        });
    }

    private void safeBackflush(Long reportId) {
        try {
            backflushService.run(reportId);
        } catch (Exception e) {
            log.error("倒冲执行失败，报工 {}，已不影响报工结果", reportId, e);
        }
    }

    private OperationTask mustGet(Long id) {
        OperationTask task = getById(id);
        if (task == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工序任务不存在");
        }
        return task;
    }

    /** 顺序不变量：同工单中 seq 更小的任务必须全部 COMPLETED */
    private void assertPredecessorsCompleted(OperationTask task) {
        long unfinished = count(Wrappers.<OperationTask>lambdaQuery()
                .eq(OperationTask::getWorkOrderId, task.getWorkOrderId())
                .lt(OperationTask::getSeq, task.getSeq())
                .ne(OperationTask::getStatus, "COMPLETED"));
        if (unfinished > 0) {
            throw new BusinessException(ErrorCode.OPERATION_SEQ_ERROR);
        }
    }

    private String nextReportNo() {
        String head = "WR" + LocalDate.now().format(DATE);
        long count = reportMapper.selectCount(Wrappers.<WorkReport>lambdaQuery()
                .likeRight(WorkReport::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }
}
