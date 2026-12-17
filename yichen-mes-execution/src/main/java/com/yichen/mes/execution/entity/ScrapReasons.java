package com.yichen.mes.execution.entity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 报废原因码表（M20）。
 * <p>
 * 刻意不复用 {@link ReturnReasons}：退料的「料废」是「料有问题退回仓库/供应商」，
 * 报废的「来料不良」是「料废了、不能再回库」。码表重叠但场景不同，共用会把两套语义绑死。
 * 中文名只在读取时映射（不落库），前端下拉走字典接口，避免前后端各维护一份。
 */
public final class ScrapReasons {

    /** 来料不良：料本身有问题，无法投料 */
    public static final String MATERIAL_DEFECT = "MATERIAL_DEFECT";
    /** 加工损坏：加工/搬运过程中损坏 */
    public static final String PROCESS_DEFECT = "PROCESS_DEFECT";
    /** 试验消耗：调试、试制、破坏性检验 */
    public static final String TEST_CONSUME = "TEST_CONSUME";
    /** 其他（兜底，不传默认此值） */
    public static final String OTHER = "OTHER";

    private static final Map<String, String> LABELS = new LinkedHashMap<>();

    static {
        LABELS.put(MATERIAL_DEFECT, "来料不良");
        LABELS.put(PROCESS_DEFECT, "加工损坏");
        LABELS.put(TEST_CONSUME, "试验消耗");
        LABELS.put(OTHER, "其他");
    }

    private ScrapReasons() {
    }

    /** 固定顺序的码列表（报表与前端下拉都按这个顺序） */
    public static List<String> codes() {
        return List.copyOf(LABELS.keySet());
    }

    public static boolean isKnown(String code) {
        return code != null && LABELS.containsKey(code);
    }

    public static String label(String code) {
        return code == null ? null : LABELS.getOrDefault(code, code);
    }

    public static String allowedText() {
        return LABELS.keySet().stream().collect(Collectors.joining(" / "));
    }

    public static List<Map<String, String>> options() {
        return LABELS.entrySet().stream()
                .map(e -> Map.of("value", e.getKey(), "label", e.getValue()))
                .toList();
    }
}
