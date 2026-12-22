package com.yichen.mes.collector.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 采集通道：一条物理从站连接（host + port + unitId）。
 * 通道只管「怎么读」，点位管「读什么」；读到的值统一转成 COUNT/SCRAP/STATE 后走既有 ingest 链路。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("dev_channel")
public class DevChannel extends BaseEntity {

    private String name;

    /** MODBUS_TCP / SIM（OPC_UA 预留） */
    private String protocol;

    private String host;

    private Integer port;

    private Integer unitId;

    private Integer timeoutMs;

    /** 期望轮询间隔；实际不短于 poll-scan-ms */
    private Integer pollIntervalMs;

    /** 连续失败多少次置 FAULT */
    private Integer maxFail;

    private Integer failCount;

    private String lastError;

    private LocalDateTime lastErrorAt;

    private LocalDateTime lastPollAt;

    private LocalDateTime lastOkAt;

    /** 连接参数密文（AES-GCM，OPC-UA 证书/口令等用） */
    private String configEnc;
}
