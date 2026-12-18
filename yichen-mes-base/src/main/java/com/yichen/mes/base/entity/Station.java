package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 工位
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_station")
public class Station extends BaseEntity {
    private Long lineId;
    private String code;
    private String name;
    /** PROCESS / INSPECT / ASSEMBLE / WAREHOUSE */
    private String stationType;
    private Boolean isKeyStation;
    /** IDLE / BUSY / DOWN / MAINTENANCE */
    private String status;

    /** 排程用工作日历（APS），空 = 默认日历 */
    private Long calendarId;

    /**
     * 并行产能：同一工位可同时加工的件数，1 = 串行（对标 Odoo mrp.workcenter.capacity）。
     * 排程占用分钟 = ceil(工作分钟 / capacity)，只缩短单道工序时长，不放开同工位工序重叠。
     */
    private Integer capacity;
}
