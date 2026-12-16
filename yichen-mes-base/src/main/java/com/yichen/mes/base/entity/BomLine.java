package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 制造 BOM 行。同组件不许重复行（用量合并写一行），状态跟随头。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_bom_line")
public class BomLine extends BaseEntity {

    private Long bomId;

    /** 行号，10 起按 10 递增 */
    private Integer lineNo;

    /** 组件物料（ERP material id） */
    private Long componentMaterialId;

    /** 单位用量：每个基准产出的组件用量 */
    private BigDecimal qtyPer;

    /** 损耗率 0~1 */
    private BigDecimal lossRate;

    /** 关键件：发料必须扫批次（一期只做标记与页面提示） */
    private Boolean isKey;

    /** 是否倒冲：末工序报工后按产出自动扣料（默认 false，显式开启才动库存） */
    private Boolean backflush;

    /** 组件投入工序序号（base_operation.seq）；空 = 末工序投入 */
    private Integer operationSeq;

    /** 冗余单位，来自物料缓存 */
    private String unit;
}
