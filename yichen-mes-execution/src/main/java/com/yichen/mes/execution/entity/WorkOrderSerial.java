package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 工单完工序列号申报留痕（M66）。
 *
 * <p><b>不是库存台账</b>：件现在在哪、卖没卖、退没退，只有 ERP 知道（ERP 侧序列号是「qty=1 的批次桶」，
 * 状态从 {@code inv_transaction} 派生）。本表只回答两件事：
 * ① 「这张工单报过哪些号」（工单详情展示）；② 「这个号是不是已经被别的工单报走了」（防重复申报）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_order_serial")
public class WorkOrderSerial extends BaseEntity {

    private Long workOrderId;

    private String workOrderNo;

    /** ERP 物料 id（base_material.id），不是 md_material 本地 id */
    private Long materialId;

    private String materialCode;

    /** 序列号：同时是 ERP 侧的 inv_stock.batch_no */
    private String serialNo;

    private LocalDateTime reportedAt;
}
