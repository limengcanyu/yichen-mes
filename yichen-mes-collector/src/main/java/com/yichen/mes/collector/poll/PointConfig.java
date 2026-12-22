package com.yichen.mes.collector.poll;

import java.math.BigDecimal;

/**
 * 协议层看到的一个点位：只带读它需要的字段。
 * lastValue / stateMap / pulseQty / simMode 是给 SIM 协议造值用的 —— 真实协议不关心它们。
 */
public record PointConfig(Long id, String address, String dataType, boolean littleWord,
                          String semantic, String stateMap, BigDecimal lastValue,
                          String simMode, BigDecimal simValue, BigDecimal pulseQty) {
}
