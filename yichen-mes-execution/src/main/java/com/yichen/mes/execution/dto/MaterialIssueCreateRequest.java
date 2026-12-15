package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.List;

/** 领料单创建/编辑入参（整单覆盖行） */
@Data
public class MaterialIssueCreateRequest {

    private Long workOrderId;

    private String remark;

    private List<MaterialIssueLineRequest> lines;
}
