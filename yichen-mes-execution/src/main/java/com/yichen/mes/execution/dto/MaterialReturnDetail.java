package com.yichen.mes.execution.dto;

import com.yichen.mes.execution.entity.MaterialReturn;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** 退料单详情：头 + 行 */
@Data
@AllArgsConstructor
public class MaterialReturnDetail {

    private MaterialReturn header;

    private List<MaterialReturnLine> lines;
}
