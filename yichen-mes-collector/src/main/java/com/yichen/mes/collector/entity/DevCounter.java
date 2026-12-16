package com.yichen.mes.collector.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 待报工聚合桶：按工序任务一行，避免「一件一条报工单」 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("dev_counter")
public class DevCounter extends BaseEntity {

    private Long taskId;

    private Long deviceId;

    private BigDecimal pendingQualified;

    private BigDecimal pendingScrap;

    private LocalDateTime firstSignalTime;

    private LocalDateTime lastFlushTime;

    /** 连续失败次数，超阈值放弃（避免坏桶一直重试） */
    private Integer failCount;
}
