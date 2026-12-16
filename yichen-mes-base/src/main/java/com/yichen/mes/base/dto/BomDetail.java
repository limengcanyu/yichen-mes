package com.yichen.mes.base.dto;

import com.yichen.mes.base.entity.Bom;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** BOM 详情：头 + 产品名 + 行 */
@Data
@AllArgsConstructor
public class BomDetail {

    private Bom header;

    private String productCode;

    private String productName;

    private String productUnit;

    private List<BomLineView> lines;
}
