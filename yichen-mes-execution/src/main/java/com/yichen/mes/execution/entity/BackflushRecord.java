package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 倒冲流水：一条报工最多倒冲一次（report_id 唯一），是「已倒冲量」的事实来源。
 * status：DONE 全额扣减 / PARTIAL 库存不足部分扣减 / FAILED 失败待补。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_backflush")
public class BackflushRecord extends BaseEntity {

    private Long workOrderId;

    private String workOrderDocNo;

    /** 触发倒冲的工序任务 */
    private Long taskId;

    /** 触发倒冲的报工单 */
    private Long reportId;

    /** 生成的领料单头（失败为空） */
    private Long issueId;

    /** DONE / PARTIAL / FAILED */
    private String status;

    /** 累计补领量（差异补领口径） */
    private BigDecimal supplementedQty;

    /** 最近一次补领时间 */
    private LocalDateTime lastSupplementTime;

    /** 缺料摘要或失败原因 */
    private String message;

    /** 生成的领料单号（查询时回填，非库表列） */
    @TableField(exist = false)
    private String issueDocNo;

    /** 本单已扣料量（查询时汇总领料行，非库表列） */
    @TableField(exist = false)
    private BigDecimal issuedQty;

    /** 本单已退料量（负差异确认后退回的量，非库表列） */
    @TableField(exist = false)
    private BigDecimal returnedQty;

    /** 净耗用 = 已扣 − 已退（成本与差异口径，非库表列） */
    @TableField(exist = false)
    private BigDecimal netQty;
}
