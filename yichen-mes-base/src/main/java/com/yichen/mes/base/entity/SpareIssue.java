package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 设备备件领用单（M40）：{@code DRAFT → ISSUED}。
 *
 * <p>库存权威只在 ERP：本单只记「谁在哪台设备上用了什么件、多少钱」，出库由 {@code SpareStockPort} 逐行打 ERP。
 * 只要有任意一行出库成功，单头就不允许改/删（否则 ERP 出库成孤儿，见设计 D4/D12）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_spare_issue")
public class SpareIssue extends BaseEntity {

    private Long equipmentId;

    /** 可空：不挂任务的日常备件消耗 */
    private Long maintTaskId;

    /** 任务单号快照 */
    private String maintTaskNo;

    /** 全部行出库成功的时刻 */
    private LocalDateTime issuedAt;

    /** Σ 已出库行金额（ERP 返回值累加，不自己算单价 × 数量） */
    private BigDecimal totalAmount;

    // ---- 展示字段（列表与详情都要回填，ERP 坑 58）----

    @TableField(exist = false)
    private String equipmentCode;

    @TableField(exist = false)
    private String equipmentName;

    /** 行数（列表展示） */
    @TableField(exist = false)
    private Integer lineCount;

    /** 已出库行数（列表展示「已出库 2/3」；不算派生列就得让前端自己数，而列表并没有返回明细） */
    @TableField(exist = false)
    private Integer issuedCount;

    @TableField(exist = false)
    private List<SpareIssueLine> lines;
}
