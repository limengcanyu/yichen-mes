package com.yichen.mes.collector.dto;

import lombok.Data;

/** 通道新增/修改入参。config 只在协议需要凭据时使用，留空表示「不改」（OPC-UA 预留） */
@Data
public class ChannelRequest {

    private String name;

    private String protocol;

    private String host;

    private Integer port;

    private Integer unitId;

    private Integer timeoutMs;

    private Integer pollIntervalMs;

    private Integer maxFail;

    private String status;

    private String config;
}
