package com.yichen.mes.base.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 多级 BOM 展开结果（SAP CS12/CS13 的树形展开，一期返回扁平带 level 的行） */
@Data
public class BomExplodeResult {

    private Long bomId;

    private String code;

    private String bomVersion;

    private Long rootMaterialId;

    private String rootMaterialCode;

    private String rootMaterialName;

    /** 本次展开的根产出数量 */
    private BigDecimal rootQty;

    /** 展开到的最大层级（0 = 没有组件） */
    private Integer maxLevel;

    /** 按深度优先顺序排列的展开行 */
    private List<BomExplodeLine> lines = new ArrayList<>();

    /** 口径提示：自制/采购判定依据、疑似自制但无 BOM 的组件等 */
    private List<String> notes = new ArrayList<>();
}
