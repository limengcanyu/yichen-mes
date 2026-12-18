package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 工单（执行域核心聚合根）。状态见 States.WORK_ORDER。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_order")
public class WorkOrder extends BaseEntity {

    /** 来源生产订单号（ERP 推送或手工录入） */
    private String sourceOrderNo;

    /** 来源类型：ERP / MANUAL */
    private String sourceType;

    /** 产出物料 ID（引用 ERP 物料，一期本地缓存） */
    private Long productMaterialId;

    /** 产成品批次/序列号（可空，按追踪策略） */
    private String productBatchNo;

    /** 引用的工艺路线版本 */
    private Long routingId;

    /** 引用的制造 BOM（发布后不可改，故 id 即确定版本；可为空：产品未配 BOM） */
    private Long bomId;

    /** 计划数量（BigDecimal，禁止 double） */
    private BigDecimal planQty;

    /** 已完工合格数（报工汇总） */
    private BigDecimal producedQty;

    /** 已报废数（报工汇总） */
    private BigDecimal scrapQty;

    /** 优先级（1 最高） */
    private Integer priority;

    /** 交期（要求完工日）：排程 EDD 依据，排程应用不会改它 */
    private LocalDateTime dueTime;

    /** 计划开始/结束：排程应用回写；due_time 为空时 planEndTime 兼任 EDD 依据（历史数据） */
    private LocalDateTime planStartTime;
    private LocalDateTime planEndTime;
    private LocalDateTime actualStartTime;
    private LocalDateTime actualEndTime;

    /** 父工单 id：BOM 展开生成时写入，手工建单为空 */
    private Long parentOrderId;

    /** 根工单 id：顶层工单=自身 id，子工单继承父的根 */
    private Long rootOrderId;

    /** BOM 层级：顶层 0，子工单 1，孙工单 2 */
    private Integer bomLevel;

    /**
     * 完工入库时按工单材料成本落定的金额（M22-B）。
     * NULL 表示按默认价暂估入账 —— 天然表达「这张工单的成品成本还没算准」，可择机重估。
     */
    private BigDecimal finishedCostAmount;

    /** 对应 ERP 完工入库单号（MI…），重估时回查用 */
    private String finishedInboundNo;

    /** 工单人工成本（M22-C-1）：Σ 报工工时 ÷ 60 × 工序费率，完工入库时回写 */
    private BigDecimal laborCostAmount;

    /** 工单有效报工工时（分钟），与 laborCostAmount 同口径 */
    private Integer laborMinutes;

    /** 工单制造费用（M22-C-2）：人工成本 × 附加率，完工入库时回写；0 表示未分摊 */
    private BigDecimal overheadCostAmount;
}
