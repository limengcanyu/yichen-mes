package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * M119 委外下发台账视图：一行 = 工单的一道委外工序，带 ERP 的组件待发量。
 *
 * <p>待发量来自 ERP 委外单（{@code requiredQty / issuedQty / pendingQty}），MES 不自己算：
 * 需求量 = 下发时的工序需求量，ERP 发货后立刻变化，MES 再算一遍只会跟 ERP 漂移。</p>
 */
@Data
public class SubcontractDispatchView {

    private Long id;

    private String docNo;

    private Long operationTaskId;

    private Integer operationSeq;

    private String operationCode;

    private String operationName;

    private Long supplierId;

    private String supplierName;

    /** 委外数量（工序任务计划量） */
    private Long qty;

    /** 加工费单价 */
    private BigDecimal unitPrice;

    /** 加工费金额 = 数量 × 单价 */
    private BigDecimal processingAmount;

    /** ERP 委外单号（SC...） */
    private String erpBizNo;

    /** 台账状态：NEW / SENT / FAILED */
    private String status;

    private String errorMsg;

    /** ERP 侧单据状态（DRAFT/APPROVED/...），未取到为空 */
    private String erpStatus;

    /** 成品已收数量（ERP 口径，M120） */
    private BigDecimal receivedQty;

    /** 成品待收量（ERP 口径，M120）：页面「收货」弹窗的默认值与上限 */
    private BigDecimal pendingQty;

    /**
     * M121：台账镜像的累计退料量（MES 侧退给供应商的组件数量合计）。
     * <p>真值在 ERP（委外退货单 + 组件 returned_qty）；ERP 不可用、读不到组件行时页面回落到这个数。
     */
    private BigDecimal returnedQty;

    /** ERP 组件待发量；未下发成功时为空 */
    private List<Component> components = new ArrayList<>();

    @Data
    public static class Component {
        private Long materialId;
        private String materialCode;
        private String materialName;
        private BigDecimal requiredQty;
        private BigDecimal issuedQty;
        /** M121：已退数量（ERP 委外退货累计） */
        private BigDecimal returnedQty;
        /** M121：可退数量（ERP 口径；退料前页面按它拦，避免退到 ERP 才报错） */
        private BigDecimal returnableQty;
        private BigDecimal pendingQty;
    }
}
