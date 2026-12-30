package com.yichen.mes.trace.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 批次台账：来料/生产/成品批次。状态见 States.BATCH */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("tr_batch")
public class Batch extends BaseEntity {

    /** 批次来源（M112）：本地手工建档 */
    public static final String SOURCE_MANUAL = "MANUAL";

    /** 批次来源（M112）：从 ERP 库存桶镜像（由 {@code ErpBatchMirrorService} 建立） */
    public static final String SOURCE_ERP = "ERP";

    /** 状态：可发料 */
    public static final String STATUS_AVAILABLE = "AVAILABLE";

    /**
     * 状态：已停用（M123）。{@code source=MANUAL} 且 ERP 无桶的批次，撤销回补后由人停用，
     * 停用即「余量清零 + 退出流转」——它本来在 ERP 就不存在，留着只会被再次选中去撞 30001。
     */
    public static final String STATUS_VOID = "VOID";

    /** ERP 桶标记（M123）：ERP 返回里有该批号 */
    public static final String ERP_BUCKET_YES = "YES";

    /** ERP 桶标记（M123）：本地有、ERP 本次没返回——不可参与分配 */
    public static final String ERP_BUCKET_NO = "NO";

    /** ERP 桶标记（M123）：尚未校验 / ERP 不可达 */
    public static final String ERP_BUCKET_UNKNOWN = "UNKNOWN";

    /** 批次号：<物料编码>-<yyyyMMdd>-<序号> */
    private String batchNo;

    /** 物料 ID（ERP base_material.id） */
    private Long materialId;

    /** 物料编码（冗余，用于批次号与追溯展示） */
    private String materialCode;

    /** INCOMING(来料) / PRODUCTION(在制品) / PRODUCT(成品) */
    private String batchType;

    private BigDecimal qty;

    /** 剩余数量，不变量：0 ≤ remainingQty ≤ qty */
    private BigDecimal remainingQty;

    /** 供应商 ID（来料批次） */
    private Long supplierId;

    /** 来源单号（采购单/生产订单） */
    private String sourceOrderNo;

    /** 来源工单（成品批次） */
    private Long workOrderId;

    private LocalDate expireDate;

    /** AVAILABLE / LOCKED / CONSUMED / EXPIRED */
    private String status;

    /**
     * 批次来源（M112）：MANUAL 手工建档 / ERP 从 ERP 库存桶镜像。
     *
     * <p>{@code ERP} 行由 {@code ErpBatchMirrorService} 按需建立，{@code remainingQty} 是
     * 「上次同步那一刻」的快照，<b>不参与领料充足性拦截</b>——真实可用量在 ERP，
     * 拦截由 ERP 出库校验完成（不够则 30001，再由 M111 降级兜底）。
     */
    private String source;

    /** ERP 仓库 ID，仅 ERP 镜像批次有值（留痕用，不进唯一键） */
    private Long warehouseId;

    /** 上次从 ERP 同步可用量的时刻；手工批次为空 */
    private LocalDateTime erpSyncedTime;

    /**
     * ERP 是否有该批号桶（M123）：YES / NO / UNKNOWN。
     *
     * <p>每次向 ERP 拉该物料批次时刷新：返回里出现的批号 → YES；本物料的 MANUAL 行没出现 → NO。
     * 分配只认 YES（或未校验）。VOID 批次不会被刷回 YES——它本来就不在 ERP 里。
     */
    private String erpBucket;
}
