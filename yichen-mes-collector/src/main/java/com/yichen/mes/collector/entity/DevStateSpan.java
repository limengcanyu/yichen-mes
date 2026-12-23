package com.yichen.mes.collector.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 设备状态区间：状态变化即关闭旧区间、开新区间；end_time 为空表示仍在进行。
 * 设备实时 OEE 的可用性由它按区间求和得到，而不是扫信号流水现推。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("dev_state_span")
public class DevStateSpan extends BaseEntity {

    private Long equipmentId;

    /** RUNNING / IDLE / DOWN */
    private String state;

    private LocalDateTime startTime;

    /** 空 = 开区间（设备当前状态） */
    private LocalDateTime endTime;

    /** SIGNAL=采集上报 / MANUAL=人工补录（预留） */
    private String source;

    /** 停机原因编码（M35）：空=未分类；只有 DOWN 区间允许补 */
    private String reasonCode;

    /** 补录人；采集写入时为空 */
    private Long reasonUpdatedBy;

    /** 补录时间；同一原因重复补录不刷新 */
    private java.time.LocalDateTime reasonUpdatedTime;
}
