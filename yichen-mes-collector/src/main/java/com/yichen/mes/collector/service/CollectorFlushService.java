package com.yichen.mes.collector.service;

/** 把聚合桶冲成正式报工单（独立事务：失败只回滚自己，不污染信号落库） */
public interface CollectorFlushService {

    enum Status { FLUSHED, EMPTY, REJECTED, FAILED }

    /**
     * @param counterId    聚合桶
     * @param lastSignalId 本次冲账包含的最大信号序号，用于生成确定性的 clientRef
     */
    FlushOutcome flush(Long counterId, Long lastSignalId);

    record FlushOutcome(Status status, String message, Long reportId) {
    }
}
