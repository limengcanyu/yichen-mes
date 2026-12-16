package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.execution.procurement.RequisitionProgress;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 净需求推送 ERP 采购申请的批次记录。
 * 一次「生成请购单」= 一条记录；doc_no（RP...）同时是 ERP 幂等键。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("req_purchase_push")
public class PurchaseRequisitionPush extends BaseEntity {

    public static final String PENDING = "PENDING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";

    /** 传给 ERP 的外部单号，值 = doc_no */
    private String externalNo;

    /** ERP 请购单号 PR... */
    private String erpBizNo;

    /** ERP 侧单据状态 */
    private String erpStatus;

    private Integer lineCount;

    private BigDecimal totalAmount;

    private String errorMsg;

    /** 推送内容快照（物料/数量/单价），事后可复现 */
    private String payloadJson;

    private Long requestedBy;

    /** ERP 侧执行进度（M12-A，现查不落库） */
    @TableField(exist = false)
    private RequisitionProgress progress;

    /** 查进度失败时的原因（页面显示「状态未知」+ tooltip） */
    @TableField(exist = false)
    private String progressError;
}
