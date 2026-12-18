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
}
