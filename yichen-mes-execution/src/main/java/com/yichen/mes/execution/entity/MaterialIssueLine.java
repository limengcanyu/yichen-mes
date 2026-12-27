package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.util.List;

/** 领料发料单行：一行一个物料；batch_id 为空表示该物料不做批次管理 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_material_issue_line")
public class MaterialIssueLine extends BaseEntity {

    private Long issueId;

    /** 行号，单内从 1 递增；同时作为 ERP 幂等键后缀 */
    private Integer lineNo;

    private Long materialId;

    private String materialCode;

    /** 需求量（手工填，BOM 落地后由 BOM 带出） */
    private BigDecimal requiredQty;

    /** 实发量，必须 > 0 */
    private BigDecimal issueQty;

    /** 累计已退数量：与已报废共用可处理池 = issueQty − returnedQty − scrappedQty */
    private BigDecimal returnedQty;

    /** 累计已报废数量（M20）：料废/损坏，不回可用库存 */
    private BigDecimal scrappedQty;

    private Long batchId;

    private String batchNo;

    /**
     * M67：序列号物料本次发出的号（逗号分隔），个数恒等于 {@code issueQty}。
     * <p>批次物料为空；序列号物料不占本地 {@code tr_batch}（号的在库量权威在 ERP），
     * 所以这一列是 MES 侧唯一的「领了哪几件」记录。
     */
    private String serialNos;

    /** 已发成本（M21-B）：ERP 出库回传 costAmount，一行只出库一次，覆盖写 */
    private BigDecimal issuedCostAmount;

    /** 已退成本（M21-B）：ERP 退料入库回传 costAmount，同一原领料行可分次退，累加 */
    private BigDecimal returnedCostAmount;

    /** 可空：领料归属到具体工序任务 */
    private Long operationTaskId;

    /**
     * 行备注（M111 起启用）：M67 建表时就有这一列，但实体一直没映射，等于只写不读。
     * <p>M111 的批次降级把「原批次 → ERP 实际批次」留在这里，运维查单时能直接看到校正痕迹。
     */
    private String remark;

    /**
     * 展示字段（M67）：物料追踪方式 NONE / LOT / SERIAL。
     * <p>前端要靠它决定「这一行是选号还是选批次」——让页面自己猜（比如「有号就是 SERIAL」）
     * 会让未选号的行看起来像普通物料。出口只有 detail 一处，回填在 {@code detail()}。
     */
    @TableField(exist = false)
    private String tracking;

    /**
     * 展示字段（M67）：这一行「还能退/能废」的号 = 已发的号 − 已退的号 − 已废的号。
     * <p>退料/报废弹窗要按号勾选，前端拿不到「已退过哪几个号」——只有流水里才有这个事实，
     * 所以在此处一次算好下发，而不是让页面自己猜。
     */
    @TableField(exist = false)
    private List<String> returnableSerialNos;
}
