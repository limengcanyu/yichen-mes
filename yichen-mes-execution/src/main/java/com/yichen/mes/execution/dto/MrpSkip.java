package com.yichen.mes.execution.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** MRP 里没算进去的物料（BOM 展开失败等），页面提示用 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MrpSkip {

    private String materialCode;

    /** NO_BOM / BOM_ERROR */
    private String reason;

    private String message;
}
