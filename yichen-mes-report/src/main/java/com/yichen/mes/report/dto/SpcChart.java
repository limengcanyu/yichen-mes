package com.yichen.mes.report.dto;

import java.util.List;

/**
 * SPC 单值控制图（I 图）：CL = 均值，UCL/LCL = 均值 ± 3σ（样本标准差）。
 * usl/lsl 来自检验项规格上下限；cp/cpk 仅在规格齐全且 n ≥ 2 时给出。
 * alarms 为 Nelson 规则中可离线判定的两类：超控制限、连续 7 点位于中心线同侧。
 */
public record SpcChart(
        String itemName,
        int count,
        double mean,
        double sigma,
        Double cl,
        Double ucl,
        Double lcl,
        Double usl,
        Double lsl,
        Double cp,
        Double cpk,
        List<SpcPoint> points,
        List<String> alarms
) {
    public record SpcPoint(int index, String label, double value, boolean outOfControl) {
    }
}
