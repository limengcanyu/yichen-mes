package com.yichen.mes.trace.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 序列号在 MES 的足迹（M67）。
 *
 * <p><b>口径写死在这里：只答「同一工单范围内的关联」</b>——这台成品用了哪几个料号、
 * 这批料被哪几张工单领走、各自产出了哪几个成品号。件对件的装配配比（这台的第 3 号电机是 SN-x）
 * 需要报工行绑定件，不在本期（设计 §7 第 1 条）。
 */
@Data
public class SerialTraceView {

    private String serialNo;

    /** 号对应的物料编码：作为产出取报工物料，作为用料取领料行物料（两个都有时以产出为准） */
    private String materialCode;

    /** 这件作为产出的工单（为空表示它是买来的原料，MES 没有它的出生记录） */
    private String producedByWorkOrderNo;

    private String producedMaterialCode;

    private LocalDateTime producedAt;

    /** 这件作为用料被哪张领料单领走（为空表示 MES 没领过它） */
    private String issuedByDocNo;

    /** 这个号属于哪个工单（领料单的头）：料号查出来时用户最想问「这是哪张单的料」 */
    private String issuedByWorkOrderNo;

    private LocalDateTime issuedAt;

    /** 同工单的其它成品号（同批投料出来的兄弟件） */
    private java.util.List<String> siblingSerials;

    /** 同工单领用的其它料号（这台用到的全部原料号） */
    private java.util.List<String> peerComponentSerials;

    /**
     * 件级链路提示：谁供的货、卖给谁、现在在哪，只有 ERP 知道（序列号是 ERP 的 qty=1 批次桶）。
     * 页面直接把这句话显示出来，别让用户以为「MES 查不到就是没有」。
     */
    private String erpTraceHint;

    /** 该工单的计划数 / 已报工数与已采号数的缺口（仅当 serialNo 是成品件时有值） */
    private BigDecimal planQty;

    private BigDecimal serialGap;
}
