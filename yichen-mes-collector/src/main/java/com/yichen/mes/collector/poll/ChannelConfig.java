package com.yichen.mes.collector.poll;

/**
 * 通道连接参数（不含密文）。
 * <ul>
 *   <li>{@code channelId}：连接池的 key（OPC-UA 按通道复用会话；Modbus/SIM 忽略）</li>
 *   <li>{@code secret}：解密后的协议私有参数（OPC-UA 的用户名口令 JSON；Modbus/SIM 忽略）</li>
 * </ul>
 */
public record ChannelConfig(String protocol, Long channelId, String host, Integer port,
                            Integer unitId, Integer timeoutMs, String secret) {
}
