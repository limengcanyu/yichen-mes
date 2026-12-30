package com.yichen.mes.execution.trace;

import java.math.BigDecimal;
import java.util.List;

/**
 * 批次消耗端口：执行域只声明契约，实现放在追溯模块（trace 依赖 execution，反向不可依赖）。
 * 实现方负责：批次存在、批次与物料匹配（否则 30027）、数量不变量（30014）、写谱系边。
 */
public interface MaterialConsumePort {

    /**
     * 领料发料扣减批次。
     *
     * @param batchId          批次 ID
     * @param materialId       领料行物料 ID，用于校验批次归属
     * @param qty              扣减数量
     * @param workOrderId      关联工单
     * @param operationTaskId  关联工序任务，可空
     * @return 批次号（用于回写载荷与展示）
     */
    String consumeForIssue(Long batchId, Long materialId, BigDecimal qty,
                           Long workOrderId, Long operationTaskId);

    /**
     * 领料红冲回补批次数量（写 RETURN 谱系边）。实现方负责批次存在、物料匹配校验。
     *
     * @return 批次号（回写行上，便于列表展示）
     */
    String restoreForIssue(Long batchId, Long materialId, BigDecimal qty,
                           Long workOrderId, Long operationTaskId, String reason);

    /**
     * 报废标记（M20）：只写 SCRAP 谱系边，**不动批次余量与状态**。
     * 料在发料那一刻已从批次扣走，再扣一次就是双扣；且批次可能已 CONSUMED，扣不动。
     *
     * @return 批次号（回写行上，便于列表展示）
     */
    String scrapForIssue(Long batchId, Long materialId, BigDecimal qty,
                         Long workOrderId, Long operationTaskId, String reason);

    /** 报废冲销（对标 SAP 552）：只写 SCRAP_REVERSE 谱系边，不动批次余量 */
    String reverseScrapForIssue(Long batchId, Long materialId, BigDecimal qty,
                                Long workOrderId, Long operationTaskId, String reason);

    /**
     * 倒冲选批（FEFO）：在可用批次里按「先到期先出，无到期日按先进先出」分配。
     * 库存不足时按可用量部分分配，不抛异常——缺口由调用方记异常事件。
     *
     * @return 分配结果，可能为空列表（一件都没有）
     */
    List<BatchAllocation> allocate(Long materialId, BigDecimal qty);

    /**
     * M123：按 ERP 批次范围选批——只有 {@code scope} 里确有该批号的本地行才可参与分配。
     *
     * <p>{@code source=MANUAL} 且 ERP 无桶的自造批次从此不再被选中（这正是死信
     * {@code MB202612170002} 的成因）。{@code scope} 未查询（ERP 不可用）时退回
     * {@link #allocate(Long, BigDecimal)} 的老行为：查询不到就放行，但调用方会把
     * {@code batchNo} 置空让 ERP 自己 FIFO，避免拿假批号硬推。
     *
     * <p>默认实现只做转发，实现方可选择覆写；这样既有实现与测试里的假端口都不会被破坏。
     */
    default List<BatchAllocation> allocate(Long materialId, BigDecimal qty, ErpBatchScope scope) {
        return allocate(materialId, qty);
    }
}
