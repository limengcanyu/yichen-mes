package com.yichen.mes.collector.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 通道列表行：不含连接参数密文，只回 hasConfig */
@Data
public class ChannelView {

    private Long id;
    private String name;
    private String protocol;
    private String host;
    private Integer port;
    private Integer unitId;
    private Integer timeoutMs;
    private Integer pollIntervalMs;
    private Integer maxFail;
    private Integer failCount;
    private String status;
    private String lastError;
    private LocalDateTime lastErrorAt;
    private LocalDateTime lastPollAt;
    private LocalDateTime lastOkAt;
    private boolean hasConfig;
    private int pointCount;
    private String remark;
}
