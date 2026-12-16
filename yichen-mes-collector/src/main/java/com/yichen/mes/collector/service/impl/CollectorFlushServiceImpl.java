package com.yichen.mes.collector.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.collector.entity.DevCounter;
import com.yichen.mes.collector.entity.DevSignal;
import com.yichen.mes.collector.mapper.DevCounterMapper;
import com.yichen.mes.collector.mapper.DevSignalMapper;
import com.yichen.mes.collector.service.CollectorFlushService;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.service.OperationTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 冲账实现。刻意不加 @Transactional：
 * 报工 report() 自身就带事务，超产会抛 QTY_OVERFLOW。若本方法也开事务，
 * report() 会加入同一个事务并把它标成 rollback-only —— 即使上层 catch 住，
 * 提交时仍然抛 UnexpectedRollbackException（本机实测踩到）。
 * 不叠加事务时：报工成功与否由它自己的事务保证，桶清零与信号标记各自单条提交；
 * 万一桶清零失败，重跑会用同一个 clientRef 命中报工的幂等分支，不会重复产出。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectorFlushServiceImpl implements CollectorFlushService {

    private final DevCounterMapper counterMapper;
    private final DevSignalMapper signalMapper;
    private final OperationTaskService operationTaskService;

    @Override
    public FlushOutcome flush(Long counterId, Long lastSignalId) {
        DevCounter counter = counterMapper.selectById(counterId);
        if (counter == null) {
            return new FlushOutcome(Status.EMPTY, "桶不存在", null);
        }
        BigDecimal qualified = nz(counter.getPendingQualified());
        BigDecimal scrap = nz(counter.getPendingScrap());
        if (qualified.signum() == 0 && scrap.signum() == 0) {
            return new FlushOutcome(Status.EMPTY, "无待报数量", null);
        }

        ReportRequest request = new ReportRequest();
        request.setQualifiedQty(qualified);
        request.setScrapQty(scrap);
        request.setClientRef("COL:" + counter.getTaskId() + ":" + (lastSignalId == null ? 0 : lastSignalId));
        try {
            WorkReport report = operationTaskService.report(counter.getTaskId(), request);
            resetBucket(counter);
            markSignals(counter.getTaskId(), lastSignalId, "APPLIED", "已并入报工单 " + report.getDocNo());
            return new FlushOutcome(Status.FLUSHED, "已生成报工单 " + report.getDocNo(), report.getId());
        } catch (BusinessException e) {
            if (e.getCode() == ErrorCode.QTY_OVERFLOW.getCode()) {
                // 累计已满：清桶并标记 REJECTED，避免每 30 秒死循环重试
                resetBucket(counter);
                markSignals(counter.getTaskId(), lastSignalId, "REJECTED", e.getMessage());
                return new FlushOutcome(Status.REJECTED, e.getMessage(), null);
            }
            int fail = (counter.getFailCount() == null ? 0 : counter.getFailCount()) + 1;
            counter.setFailCount(fail);
            counterMapper.updateById(counter);
            log.warn("采集冲账失败 counter={} task={} 第{}次：{}", counterId, counter.getTaskId(), fail, e.getMessage());
            return new FlushOutcome(Status.FAILED, e.getMessage(), null);
        }
    }

    /**
     * 清桶必须用 lambdaUpdate 显式 set(null)：MyBatis-Plus 的 updateById 默认跳过 null 字段，
     * 用实体更新会把 first_signal_time 保留成旧值，下一条信号又判定「已超时」→ 每件都报一张单。
     */
    private void resetBucket(DevCounter counter) {
        counterMapper.update(null, Wrappers.<DevCounter>lambdaUpdate()
                .set(DevCounter::getPendingQualified, BigDecimal.ZERO)
                .set(DevCounter::getPendingScrap, BigDecimal.ZERO)
                .set(DevCounter::getFirstSignalTime, null)
                .set(DevCounter::getLastFlushTime, LocalDateTime.now())
                .set(DevCounter::getFailCount, 0)
                .setSql("version = version + 1")
                .eq(DevCounter::getId, counter.getId()));
    }

    /** 兜底冲账没有「本次最大信号序号」，按该任务当前所有 QUEUED 信号结算 */
    private void markSignals(Long taskId, Long lastSignalId, String status, String msg) {
        Long maxId = lastSignalId == null ? maxQueuedSignalId(taskId) : lastSignalId;
        if (maxId == null) {
            return;
        }
        Long lastSignalIdResolved = maxId;
        List<DevSignal> signals = signalMapper.selectList(Wrappers.<DevSignal>lambdaQuery()
                .eq(DevSignal::getTaskId, taskId)
                .eq(DevSignal::getProcessStatus, "QUEUED")
                .le(DevSignal::getId, lastSignalIdResolved));
        for (DevSignal signal : signals) {
            signal.setProcessStatus(status);
            signal.setProcessMsg(msg);
            signalMapper.updateById(signal);
        }
    }

    private Long maxQueuedSignalId(Long taskId) {
        DevSignal latest = signalMapper.selectOne(Wrappers.<DevSignal>lambdaQuery()
                .eq(DevSignal::getTaskId, taskId)
                .eq(DevSignal::getProcessStatus, "QUEUED")
                .orderByDesc(DevSignal::getId)
                .last("limit 1"));
        return latest == null ? null : latest.getId();
    }

    private BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
