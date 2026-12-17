package com.yichen.mes.execution.dto;

import com.yichen.mes.execution.entity.MaterialScrap;
import com.yichen.mes.execution.entity.MaterialScrapLine;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** 报废单详情：头 + 行 */
@Data
@AllArgsConstructor
public class MaterialScrapDetail {

    private MaterialScrap header;

    private List<MaterialScrapLine> lines;
}
