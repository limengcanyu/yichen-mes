package com.yichen.mes.trace.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 领料选批候选清单（M112）：行级标志在 {@link BatchCandidate}，这里放清单级元信息。
 *
 * <p>单独包一层的原因：空清单也要能表达「该物料 ERP 无批次管理」与「ERP 不可达」两种截然不同的状态，
 * 直接把标志挂在元素上就丢了语义（列表为空时无处可挂）。
 */
@Data
public class BatchCandidateView {

    private List<BatchCandidate> candidates = List.of();

    /**
     * 该物料在 ERP 本仓没有任何真实批次桶（只有 {@code DEFAULT} 或已清零）。
     *
     * <p>语义是「可以发料，但不要选批次」——ERP 会按先进先出跨批扣减。
     */
    private boolean noBatchManaged;

    /** 本次是否没连上 ERP（清单里 ERP 行的数值来自上一次同步） */
    private boolean stale;

    /** ERP 不可达的原因摘要；正常为 null */
    private String syncError;

    /** 本次成功同步的时刻；stale 时为上一次成功同步的最晚时刻（可能为 null） */
    private LocalDateTime syncedTime;
}
