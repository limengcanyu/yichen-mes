package com.yichen.mes.execution.support;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 安灯呼叫的类型口径（M32）。
 * <p>
 * 只维护<b>一份</b>中文名与「人工可报集合」：前端不硬编码码表，后端按这里出 label，
 * 否则两个页面各写一份必然漏值（同一张字典两处维护 = 各缺一半）。
 */
public final class AndonTypes {

    private AndonTypes() {
    }

    /** 人工呼叫允许的 5 类：现场确实会自己报的。倒冲类只能由系统给结论，人工报无意义 */
    public static final Map<String, String> MANUAL = new LinkedHashMap<>();

    /** 全部类型的中文名（含系统自动产生的历史值） */
    public static final Map<String, String> LABELS = new LinkedHashMap<>();

    static {
        MANUAL.put("MATERIAL_SHORTAGE", "缺料");
        MANUAL.put("DOWNTIME", "设备故障");
        MANUAL.put("QUALITY_ISSUE", "质量问题");
        MANUAL.put("CHANGEOVER", "换型");
        MANUAL.put("OTHER", "其他");

        LABELS.putAll(MANUAL);
        LABELS.put("BACKFLUSH_SHORTAGE", "倒冲缺料");
        LABELS.put("BACKFLUSH_FAILED", "倒冲失败");
        LABELS.put("BACKFLUSH_GAP_ON_COMPLETE", "完工未清缺口");
        LABELS.put("EQUIPMENT_DOWN", "设备故障（历史）");
    }

    public static String label(String type) {
        if (type == null) {
            return "—";
        }
        return LABELS.getOrDefault(type, type);
    }

    public static boolean manualAllowed(String type) {
        return type != null && MANUAL.containsKey(type);
    }

    /** 给报错文案用：把可选范围列出来，用户不用去翻文档 */
    public static String manualRange() {
        StringBuilder sb = new StringBuilder();
        MANUAL.forEach((code, label) -> {
            if (!sb.isEmpty()) {
                sb.append(" / ");
            }
            sb.append(label).append('(').append(code).append(')');
        });
        return sb.toString();
    }
}
