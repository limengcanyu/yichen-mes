package com.yichen.mes.trace.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 谱系边：投入批次 → 产出批次的 DAG 边。
 * inputBatchId / outputBatchId 至少一个非空；二者相同视为成环，禁止写入。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("tr_genealogy_edge")
public class GenealogyEdge extends BaseEntity {

    /** 投入批次（可空：仅记录产出来源） */
    private Long inputBatchId;

    /** 产出批次（可空：工序间在制品暂无成品批次时） */
    private Long outputBatchId;

    private Long workOrderId;
    private Long operationTaskId;

    /** 消耗/产出数量 */
    private BigDecimal qty;

    private LocalDateTime occurredAt;

    /** 关系类型：CONSUME(投料消耗) / PRODUCE(产出) / TRANSFER(工序流转) */
    private String edgeType;
}
