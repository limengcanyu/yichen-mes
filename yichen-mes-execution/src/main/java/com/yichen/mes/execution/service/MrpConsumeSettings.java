package com.yichen.mes.execution.service;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * MRP 预测冲销配置（M25）。
 *
 * <p>配置错必须**起不来**（{@code @PostConstruct} 抛异常），不能静默夹取——夹取之后
 * 页面上的「已冲销」数字看着合理，但计划员按它做的判断是错的，且无从发现配置没生效。
 */
@Slf4j
@Component
public class MrpConsumeSettings {

    /** 上限：再长等于「所有预测都能被任意订单冲掉」，冲销就失去意义 */
    public static final int MAX_CONSUME_DAYS = 90;

    /** 冲销窗口（天）：0 = 只冲同日；默认 7（覆盖「提前一周下单」的常见节奏） */
    @Getter
    private final int consumeDays;

    public MrpConsumeSettings(
            @Value("${yichen.mes.mrp.forecast-consume-days:7}") int consumeDays) {
        this.consumeDays = consumeDays;
    }

    @PostConstruct
    public void validate() {
        if (consumeDays < 0 || consumeDays > MAX_CONSUME_DAYS) {
            throw new IllegalStateException("yichen.mes.mrp.forecast-consume-days 必须在 0–"
                    + MAX_CONSUME_DAYS + " 之间，当前 " + consumeDays);
        }
        log.info("MRP 预测冲销窗口 {} 天{}", consumeDays, consumeDays == 0 ? "（仅同日）" : "");
    }
}
