package com.yichen.mes.collector.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 采集点位：通道上的一个寄存器/线圈。
 * last_value 存「原始值」而不是换算后的件数 —— DELTA 增量与 LEVEL 边沿都按原始电平判断。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("dev_point")
public class DevPoint extends BaseEntity {

    private Long channelId;

    /** 挂哪台采集设备（决定信号归属设备与工序任务匹配） */
    private Long collectorDeviceId;

    private String name;

    /** COUNT / SCRAP / STATE */
    private String semantic;

    /** COIL:5 / DISCRETE:2 / HOLDING:100 / INPUT:0 */
    private String address;

    /** BOOL / INT16 / UINT16 / INT32 / UINT32 / FLOAT32 */
    private String dataType;

    /** 32 位按低字在前读 */
    private Boolean littleWord;

    /** DELTA / LEVEL */
    private String counterMode;

    private BigDecimal scaleFactor;

    private BigDecimal valueOffset;

    /** LEVEL 模式每次边沿代表多少件 */
    private BigDecimal pulseQty;

    /** 状态映射 0=RUNNING,1=DOWN */
    private String stateMap;

    private BigDecimal lastValue;

    private String lastStableState;

    /** SIM 用：INCREMENT / TOGGLE / FIXED */
    private String simMode;

    private BigDecimal simValue;

    private String lastError;

    private LocalDateTime lastErrorAt;
}
