package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * MRP 落单批次（M24-C）：一次「净需求 → 工单草稿 + 请购单」的记录。
 *
 * <p>{@code docNo} 同时是 ERP 请购单的幂等键来源（{@code MES-<docNo>}），
 * 所以失败重试必须复用同一批次号，否则 ERP 侧会重复建单。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("mrp_release")
public class MrpRelease extends BaseEntity {

    private LocalDate fromDate;

    private LocalDate toDate;

    /** 净需求快照指纹（幂等用） */
    private String snapshotHash;

    private Integer makeCount;

    private Integer buyCount;

    private BigDecimal makeQty;

    private BigDecimal buyQty;

    /** 工单号逗号串 */
    private String workOrderNos;

    /** ERP 请购单号 */
    private String requisitionNo;

    /** 落单结果快照（MrpReleaseResult 的 JSON） */
    private String payloadJson;

    private String errorMsg;
}
