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

    /**
     * M119 发料场景：NORMAL 普通领料（缺省）/ SUBCONTRACT 委外发料。
     * <p>委外发料要同时给 subcontractNo（ERP 委外单号），且每行必须挂委外工序任务——
     * 这两个条件由服务端校验，前端下拉选委外单后自动带上。</p>
     */
    private String issueScene;

    /** M119 委外发料对应的 ERP 委外单号（SC...），普通领料为空 */
    private String subcontractNo;
}
