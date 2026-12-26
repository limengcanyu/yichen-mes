package com.yichen.mes.openapi.reconcile;

import com.yichen.mes.openapi.dto.ErpTransactionDto;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 对账结果的一行（一张 MES 单据）与整张看板（M106）。
 *
 * <p>差异码只报一个（设计 §4.2 优先级），所以行上只有一个 {@code diffCode}：
 * 同一张单既缺凭证又金额为 0 时只报 {@code AMOUNT_MISSING}，因为金额为 0 通常正是没凭证的原因。
 */
@Data
public class ErpReconcileRow {

    // ---- 差异码（与前端标签文案一一对应） ----
    public static final String OK = "OK";
    /** 单据已过账但库里没有对应 Outbox 事件 */
    public static final String EVENT_MISSING = "EVENT_MISSING";
    /** 事件存在但未送达（NEW / FAILED / DEAD） */
    public static final String EVENT_PENDING = "EVENT_PENDING";
    /** 事件已 SENT，但 ERP 查不到流水 */
    public static final String ERP_TX_MISSING = "ERP_TX_MISSING";
    /** 数量不符（MES 单据量 ≠ ERP 流水净量） */
    public static final String QTY_MISMATCH = "QTY_MISMATCH";
    /** 单据有金额但 ERP 流水金额合计为 0 */
    public static final String AMOUNT_MISSING = "AMOUNT_MISSING";
    /** ERP 有流水但没记账（MES_IN / MES_OUT 本应在白名单内） */
    public static final String VOUCHER_MISSING = "VOUCHER_MISSING";
    /** ERP 不可达：流水层与凭证层不下结论 */
    public static final String ERP_UNREACHABLE = "ERP_UNREACHABLE";

    private String docNo;

    /** ISSUE / RETURN / COMPLETE */
    private String docType;

    private LocalDate docDate;

    private String workOrderDocNo;

    /** MES 侧数量 */
    private BigDecimal mesQty;

    /** MES 侧金额（领料为已回写成本；退料与完工恒 0） */
    private BigDecimal mesAmount;

    /** 单据状态：ISSUED / REVERSED / RETURNED / COMPLETED */
    private String docStatus;

    /** 事件状态聚合后的展示值：SENT / FAILED / DEAD / NEW / MISSING */
    private String eventStatus;

    /** ERP 净数量（入库为正、出库为负，原样汇总） */
    private BigDecimal erpQty;

    /** ERP 金额合计 */
    private BigDecimal erpAmount;

    private List<String> voucherNos = new ArrayList<>();

    private String diffCode;

    private String diffNote;

    /** ERP 原始流水行，抽屉里展示；ERP 不可达时为空 */
    private List<ErpTransactionDto> erpLines = new ArrayList<>();
}
