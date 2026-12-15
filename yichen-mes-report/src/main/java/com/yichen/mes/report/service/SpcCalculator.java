package com.yichen.mes.report.service;

import com.yichen.mes.report.dto.SpcChart;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SPC 单值控制图（I 图）与过程能力指数计算。
 * CL = 均值；UCL/LCL = 均值 ± 3σ（样本标准差，n-1）；
 * Cp = (USL-LSL)/6σ；Cpk = min(USL-均值, 均值-LSL)/3σ。
 * 纯函数实现，便于单测。
 */
public final class SpcCalculator {

    private SpcCalculator() {
    }

    public static SpcChart chart(String itemName, List<Double> values, List<String> labels,
                                 BigDecimal usl, BigDecimal lsl) {
        List<Double> data = values == null ? List.of() : values;
        int n = data.size();
        List<SpcChart.SpcPoint> points = new ArrayList<>(n);
        List<String> alarms = new ArrayList<>();

        double sum = 0d;
        for (double v : data) {
            sum += v;
        }
        double mean = n > 0 ? sum / n : 0d;

        Double sigma = null;
        if (n >= 2) {
            double sq = 0d;
            for (double v : data) {
                sq += (v - mean) * (v - mean);
            }
            sigma = Math.sqrt(sq / (n - 1));
        }

        Double cl = n > 0 ? round4(mean) : null;
        Double ucl = sigma != null ? round4(mean + 3 * sigma) : null;
        Double lcl = sigma != null ? round4(mean - 3 * sigma) : null;

        List<Integer> outIndexes = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double v = data.get(i);
            boolean out = (ucl != null && v > ucl) || (lcl != null && v < lcl);
            if (out) {
                outIndexes.add(i + 1);
            }
            String label = labels != null && i < labels.size() ? labels.get(i) : String.valueOf(i + 1);
            points.add(new SpcChart.SpcPoint(i + 1, label, round4(v), out));
        }

        if (n > 0 && n < 2) {
            alarms.add("样本量不足（n=" + n + "），无法估计过程波动，控制限未生成");
        }
        if (!outIndexes.isEmpty()) {
            alarms.add("第 " + join(outIndexes) + " 点超出 3σ 控制限，过程失控需排查特殊原因");
        }
        int runLength = longestSameSideRun(data, mean);
        if (runLength >= 7) {
            alarms.add("连续 " + runLength + " 点位于中心线同侧，存在系统性偏移");
        }

        Double uslVal = usl == null ? null : round4(usl.doubleValue());
        Double lslVal = lsl == null ? null : round4(lsl.doubleValue());
        Double cp = null;
        Double cpk = null;
        if (sigma != null && sigma > 0 && usl != null && lsl != null) {
            double specWidth = usl.doubleValue() - lsl.doubleValue();
            if (specWidth > 0) {
                cp = round3(specWidth / (6 * sigma));
                cpk = round3(Math.min(usl.doubleValue() - mean, mean - lsl.doubleValue()) / (3 * sigma));
                if (cpk < 1.33) {
                    alarms.add(String.format(Locale.ROOT, "Cpk=%.2f 低于 1.33，过程能力不足", cpk));
                }
            }
        }

        return new SpcChart(itemName, n, round4(mean), sigma == null ? 0d : round4(sigma),
                cl, ucl, lcl, uslVal, lslVal, cp, cpk, points, alarms);
    }

    /** 最长连续位于中心线同一侧（严格大于/小于，等于则中断）的点数 */
    static int longestSameSideRun(List<Double> data, double mean) {
        int best = 0;
        int upRun = 0;
        int downRun = 0;
        for (double v : data) {
            if (v > mean) {
                upRun++;
                downRun = 0;
            } else if (v < mean) {
                downRun++;
                upRun = 0;
            } else {
                upRun = 0;
                downRun = 0;
            }
            best = Math.max(best, Math.max(upRun, downRun));
        }
        return best;
    }

    private static String join(List<Integer> indexes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < indexes.size(); i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(indexes.get(i));
        }
        return sb.toString();
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static double round3(double v) {
        return BigDecimal.valueOf(v).setScale(3, RoundingMode.HALF_UP).doubleValue();
    }
}
