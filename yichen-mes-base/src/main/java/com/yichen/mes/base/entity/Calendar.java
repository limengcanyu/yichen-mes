package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 工作日历（APS 排程的产能时间基准）。
 *
 * <p>只表达「一周哪几天上班、每天几点开工、每天可用多少分钟」——中小厂的真实约束就这三样。
 * SAP 的工厂日历 + 班次序列配置成本远超收益，不做。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_calendar")
public class Calendar extends BaseEntity {

    private String code;
    private String name;

    /** 7 位字符串，周一→周日，1 = 上班，如 '1111100' */
    private String workDays;

    /** 每日开工时刻，'HH:mm' */
    private String dayStart;

    /** 每日可用分钟数（如 480 = 8 小时） */
    private Integer dayMinutes;

    /** 是否默认日历（全库只允许一个） */
    private Boolean isDefault;
}
