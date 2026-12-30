package com.yichen.mes.trace.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.trace.dto.BatchCreateRequest;
import com.yichen.mes.trace.dto.BatchVoidResult;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.dto.RestoreRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 批次台账服务：状态机 + 数量不变量 + 谱系边写入 */
public interface BatchService extends IService<Batch> {

    /** 创建批次（批次号 <物料编码>-yyyyMMdd-序号），AVAILABLE */
    Batch create(BatchCreateRequest request);

    /** 锁定：AVAILABLE → LOCKED（齐套锁定） */
    void lock(Long id);

    /** 解锁：LOCKED → AVAILABLE（工单取消/异常） */
    void unlock(Long id);

    /** 过期：AVAILABLE → EXPIRED */
    void expire(Long id);

    /** 投料消耗：扣减 remainingQty、写谱系边。消耗完则 LOCKED → CONSUMED */
    GenealogyEdge consume(ConsumeRequest request);

    /**
     * 数量回补（领料红冲）：加回 remainingQty 并写 RETURN 谱系边。
     * CONSUMED 批次回补后回到 AVAILABLE；EXPIRED 只回补数量、状态不变（过期料不可复用）。
     */
    GenealogyEdge restore(RestoreRequest request);

    /** 产出成品批次：创建 PRODUCT 批次 + 写谱系边（投入批次 → 产出批次） */
    Batch produce(String materialCode, BigDecimal qty, Long workOrderId, List<Long> inputBatchIds);

    /**
     * 报废标记（M20）：只写 SCRAP 谱系边，不动 remainingQty、不改状态。
     * 料在发料时已经从批次扣走，报废是「车间这批料没了」，对可用量没有影响。
     */
    GenealogyEdge scrap(Long batchId, BigDecimal qty, Long workOrderId, Long operationTaskId, String reason);

    /** 报废冲销（对标 SAP 552）：只写 SCRAP_REVERSE 谱系边，不动 remainingQty */
    GenealogyEdge reverseScrap(Long batchId, BigDecimal qty, Long workOrderId, Long operationTaskId, String reason);

    /** 按批次号查询 */
    Batch getByBatchNo(String batchNo);

    /**
     * 停用批次（M123）：只允许「本地手工建（{@code source=MANUAL}）+ ERP 明确无此批号桶（{@code erp_bucket=NO}）」。
     *
     * <p>停用 = 置 {@code VOID} + 账面余量清零 + 写一条 {@code VOID} 谱系边留痕。
     * 这类批次在 ERP 从未存在过，留着只会被再次选中去撞 30001；清零不是「抹平差额」，
     * 而是把它标成已知差异并退出流转（差额本身仍在对账看板里可见）。
     */
    BatchVoidResult voidBatch(Long id, String reason);
}
