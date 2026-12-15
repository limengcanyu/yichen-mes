package com.yichen.mes.execution.dto;

import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** 领料单详情：头 + 行 */
@Data
@AllArgsConstructor
public class MaterialIssueDetail {

    private MaterialIssue header;

    private List<MaterialIssueLine> lines;
}
