package com.yichen.mes.collector.poll;

import java.math.BigDecimal;

/** 单点读取结果：error 非空表示这个点没读到 */
public record PointReading(Long pointId, BigDecimal raw, String error) {

    public static PointReading ok(Long pointId, BigDecimal raw) {
        return new PointReading(pointId, raw, null);
    }

    public static PointReading fail(Long pointId, String error) {
        return new PointReading(pointId, null, error);
    }
}
