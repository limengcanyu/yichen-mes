package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * ERP 物料（base_material）对外投影：只取 MES 需要的字段。
 */
@Data
public class ErpMaterialDto {

    /** ERP 物料主键，字符串或数字均可被 Jackson 转成 Long */
    private Long id;

    private String code;

    private String name;

    private String category;

    private String unit;

    private String spec;

    private BigDecimal purchasePrice;

    private BigDecimal salePrice;

    /** 安全库存（ERP base_material.safety_stock，恒非空；未设置时 0） */
    private BigDecimal safetyStock;

    /** 采购提前期天数（ERP base_material.lead_time_days）：0 = 未维护，原样透传 */
    private Integer leadTimeDays;

    private LocalDateTime updatedTime;

    /** ERP 侧逻辑删除标记：为 true 时 MES 同步删除本地缓存 */
    private Boolean deleted;
}
