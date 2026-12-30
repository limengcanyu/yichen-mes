package com.yichen.mes.trace.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 领料选批候选（M112）：把「本地手工批次」与「ERP 镜像批次」放进同一个清单。
 *
 * <p>前端据 {@code source} 区分标签，据 {@code stale} 判断数字是否过期，
 * 据 {@code conflict} 提示「手工批次与 ERP 批号同名」。
 */
@Data
public class BatchCandidate {

    /** 本地批次 ID（选中后回填领料行 batchId） */
    private Long batchId;

    private String batchNo;

    private Long materialId;

    private String materialCode;

    /** ERP / MANUAL */
    private String source;

    /**
     * 可用量。
     *
     * <p>ERP 批次 = 上次同步那一刻的 ERP 可用量（仅展示，不参与领料拦截）；
     * 手工批次 = 本地 remainingQty（参与拦截）。
     */
    private BigDecimal remainingQty;

    /** 累计入库量，仅展示 */
    private BigDecimal qty;

    private LocalDate expireDate;

    private Long warehouseId;

    /** 本次没连上 ERP，数值是上次同步的（不是错误，页面提示即可） */
    private boolean stale;

    /** 手工批次与 ERP 批号同名：需要人工确认是不是同一批，自动认领会篡改既有谱系 */
    private boolean conflict;

    /** 上次从 ERP 同步的时刻 */
    private LocalDateTime erpSyncedTime;

    /**
     * ERP 是否有该批号桶（M123）：YES / NO / UNKNOWN。
     *
     * <p>页面据此把 {@code NO} 的候选<b>置灰不可选</b>：它只存在于 MES 台账，ERP 按批号扣桶必报 30001。
     * 这类批次的正解是「停用」（{@code POST /trace/batches/{id}/void}），不是换个批号再试。
     */
    private String erpBucket;
}
