package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/** 产量趋势点（按自然日聚合） */
public record TrendPoint(String date, BigDecimal qualifiedQty, BigDecimal scrapQty) {
}
