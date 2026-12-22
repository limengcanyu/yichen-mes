package com.yichen.mes.execution.support;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 安灯超时阈值（M32）：按类型配置，单位分钟。
 * <p>
 * 缺料等 5 分钟和等 30 分钟是两种事，所以不能一个全局阈值。
 * 实时「是否超时」由看板现算（不依赖定时任务是否跑过），定时任务只负责把
 * 超时的 OPEN 置成 ESCALATED 留痕。
 */
@Component
public class AndonSla {

    private final Map<String, Integer> minutes = new LinkedHashMap<>();

    public AndonSla(
            @Value("${yichen.mes.andon.sla-minutes.material:10}") int material,
            @Value("${yichen.mes.andon.sla-minutes.equipment:5}") int equipment,
            @Value("${yichen.mes.andon.sla-minutes.quality:15}") int quality,
            @Value("${yichen.mes.andon.sla-minutes.changeover:20}") int changeover,
            @Value("${yichen.mes.andon.sla-minutes.other:30}") int other) {
        minutes.put("MATERIAL_SHORTAGE", material);
        minutes.put("DOWNTIME", equipment);
        minutes.put("QUALITY_ISSUE", quality);
        minutes.put("CHANGEOVER", changeover);
        minutes.put("OTHER", other);
    }

    /** 该类型的响应阈值（分钟）；未登记的类型走「其他」 */
    public int of(String type) {
        return minutes.getOrDefault(type == null ? "" : type, minutes.get("OTHER"));
    }

    /** 配置快照，透给前端显示「设备 5 分钟未响应即升级」这类文案 */
    public Map<String, Integer> snapshot() {
        return new LinkedHashMap<>(minutes);
    }
}
