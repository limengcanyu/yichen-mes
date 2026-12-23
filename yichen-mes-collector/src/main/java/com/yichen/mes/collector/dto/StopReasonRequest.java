package com.yichen.mes.collector.dto;

import lombok.Data;

/** 停机原因新增/修改入参。修改时 code 被忽略（编码是稳定标识） */
@Data
public class StopReasonRequest {

    private String code;

    private String name;

    /** 见 LossCategory：EQUIP_FAILURE / SETUP_ADJUST / ... */
    private String lossCategory;

    /** TRUE=计划停机，不计入停机损失 */
    private Boolean planned;

    private Boolean enabled;

    private Integer sortNo;
}
