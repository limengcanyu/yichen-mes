package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 备件领用明细：物料编码/名称/单位是**新建时的快照**（物料改名或缓存消失后历史单仍能自解释）。
 *
 * <p>{@code issued=true} 表示 ERP 已真实出库，此后这一行永不重发（幂等键 {@code SP:单号:行号} 是第二层保险）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_spare_issue_line")
public class SpareIssueLine extends BaseEntity {

    private Long issueId;

    /** 单内序号，1 起 */
    private Integer lineNo;

    /** ERP 物料主键（base_material.id） */
    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private BigDecimal quantity;

    /** 行级出库标记：部分成功时只有成功行为 true */
    private Boolean issued;

    /** ERP 返回的本笔单位成本（跨批为加权均价） */
    private BigDecimal unitCost;

    /** ERP 返回的本笔成本总额 */
    private BigDecimal costAmount;

    /** ERP 库存流水号，对账用 */
    private String erpBizNo;
}
