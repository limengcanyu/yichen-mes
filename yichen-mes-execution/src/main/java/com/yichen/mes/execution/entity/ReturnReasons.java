package com.yichen.mes.execution.entity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 退料原因字典（M19，对标 SAP 262 的 reason for movement / Oracle reason code）。
 * <p>
 * 顺序即报表展示顺序：损失（料废）在前、余量（工艺变更 / 超领退回）在后、兜底（其他）最后。
 * 不设「质量不合格」——它与「料废」在库存语义上完全一样（都退回库房、都由质量流程另行处理），
 * 多一个相近码只会让人在选项间纠结。设计见 docs/material-return-reason-design.md。
 */
public final class ReturnReasons {

    private ReturnReasons() {
    }

    /** 料废（损失）：来料/加工报废，退库不可再用 */
    public static final String MATERIAL_DEFECT = "MATERIAL_DEFECT";

    /** 工艺变更（余量）：BOM 或工艺改了，该组件不再需要 */
    public static final String PROCESS_CHANGE = "PROCESS_CHANGE";

    /** 超领退回（余量）：发料发多了，整批退回库房 */
    public static final String OVER_ISSUE = "OVER_ISSUE";

    /** 其他（兜底）：不传原因时的默认值 */
    public static final String OTHER = "OTHER";

    private static final Map<String, String> LABELS;

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(MATERIAL_DEFECT, "料废");
        labels.put(PROCESS_CHANGE, "工艺变更");
        labels.put(OVER_ISSUE, "超领退回");
        labels.put(OTHER, "其他");
        LABELS = Collections.unmodifiableMap(labels);
    }

    /** 合法取值（按展示顺序） */
    public static List<String> codes() {
        return new ArrayList<>(LABELS.keySet());
    }

    public static boolean isKnown(String code) {
        return code != null && LABELS.containsKey(code);
    }

    /** 中文名；未知码原样返回，避免展示层出现空白 */
    public static String label(String code) {
        return code == null ? null : LABELS.getOrDefault(code, code);
    }

    /** 给前端下拉用：[{value, label}]，顺序与 {@link #codes()} 一致 */
    public static List<Map<String, String>> options() {
        List<Map<String, String>> options = new ArrayList<>();
        LABELS.forEach((value, label) -> {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("value", value);
            item.put("label", label);
            options.add(item);
        });
        return options;
    }

    /** 用于报错文案：MATERIAL_DEFECT / PROCESS_CHANGE / OVER_ISSUE / OTHER */
    public static String allowedText() {
        return String.join(" / ", LABELS.keySet());
    }
}
