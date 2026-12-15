package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 设备台账
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_equipment")
public class Equipment extends BaseEntity {
    private String code;
    private String name;
    private Long stationId;
    private String model;
    private String vendor;
    /** IDLE / RUNNING / DOWN / MAINTENANCE */
    private String status;
}
