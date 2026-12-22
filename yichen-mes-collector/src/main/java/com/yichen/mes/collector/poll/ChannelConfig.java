package com.yichen.mes.collector.poll;

/** 通道连接参数（不含密文；OPC-UA 需要的证书/口令走 configEnc，M34 再用） */
public record ChannelConfig(String protocol, String host, Integer port, Integer unitId, Integer timeoutMs) {
}
