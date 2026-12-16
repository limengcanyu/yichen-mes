package com.yichen.mes.collector.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 设备采集接入凭据。app_key 全局唯一（认证时还没有租户上下文），
 * 该表因此列入租户忽略清单 —— 管理端所有查询必须显式按 tenant_id 过滤。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("md_collector_device")
public class CollectorDevice extends BaseEntity {

    private String appKey;

    /** AES-GCM 密文（HMAC 需要原文，不能哈希） */
    private String secretEnc;

    private Long equipmentId;

    private Long stationId;

    /** 累计到这个数量立即报工 */
    private Integer batchSize;

    /** 兜底超时秒数 */
    private Integer flushSeconds;

    private LocalDateTime lastSignalTime;
}
