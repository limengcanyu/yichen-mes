package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.List;

/** 领料单创建/编辑入参（整单覆盖行） */
@Data
public class MaterialIssueCreateRequest {

    private Long workOrderId;

    private String remark;

    private List<MaterialIssueLineRequest> lines;

    /** 服务端内部使用：MANUAL / BACKFLUSH，控制器一律强制 MANUAL，倒冲由 BackflushService 指定 */
    private String issueType;

    /** 服务端内部使用：倒冲来源工序任务 */
    private Long sourceTaskId;
}
