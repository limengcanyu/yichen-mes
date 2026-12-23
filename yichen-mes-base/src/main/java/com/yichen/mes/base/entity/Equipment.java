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
    /** 排程/报表用的工作日历；空=默认日历（M36-B） */
    private Long calendarId;
    private String model;
    private String vendor;
    /** IDLE / RUNNING / DOWN / MAINTENANCE */
    private String status;
    /** OEE 目标（百分比，空=未设目标，M37） */
    private java.math.BigDecimal oeeTarget;
    /** 可用性目标（百分比，空=未设目标，M37） */
    private java.math.BigDecimal availabilityTarget;
}
