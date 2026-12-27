package com.yichen.mes.execution.trace;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * ERP 批次桶快照（M112）：{@link ErpBatchSource} 的出参。
 *
 * <p>只搬运 ERP 返回的事实，不含任何业务判断——映射到本地批次台账的规则在
 * {@code ErpBatchMirrorService} 里，这样「ERP 长什么样」与「我们怎么用」可以分别测试。
 */
@Data
public class ErpBatchSnapshot {

    private Long materialId;
    private String materialCode;
    private Long warehouseId;
    private String batchNo;

    /** 可用量，与 ERP 库存台账同口径（不扣锁定量） */
    private BigDecimal quantity;

    private BigDecimal lockedQty;
    private BigDecimal costPrice;

    // ---- 批次档案属性，ERP 未建档时为 null ----
    private LocalDate expiryDate;
    private String supplierBatchNo;
    /** ACTIVE / FROZEN / EXPIRED（档案状态，非效期推算） */
    private String batchStatus;
    /** PURCHASE / PRODUCTION / ADJUST / MANUAL */
    private String sourceType;
    private String sourceDocNo;
}
