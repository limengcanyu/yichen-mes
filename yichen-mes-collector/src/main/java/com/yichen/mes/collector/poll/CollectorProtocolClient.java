package com.yichen.mes.collector.poll;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 协议 SPI：把「一组点位」读成「原始值」。
 * 返回的 Map 里缺席的点 = 本次没读到（不是 0）；上层据此跳过，绝不把缺席当成 0 件产出。
 */
public interface CollectorProtocolClient {

    String protocol();

    /** 连通性 + 逐点读一次；单点错误收进结果而不是抛出去 */
    List<PointReading> probe(ChannelConfig config, List<PointConfig> points) throws Exception;

    /** 批量读，返回 pointId → 原始值 */
    Map<Long, BigDecimal> read(ChannelConfig config, List<PointConfig> points) throws Exception;
}
