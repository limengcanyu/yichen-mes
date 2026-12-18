package com.yichen.mes.execution.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 成本参数（yichen.mes.cost.*，M22-C）。
 *
 * <p>默认全 0 = 开箱行为与 M22-A 一致（成品只按材料成本定价）。
 * 不配费率不会让存量工单的成本凭空多出一笔，这是刻意选的保守默认。
 */
@Data
@Component
@ConfigurationProperties(prefix = "yichen.mes.cost")
public class CostProperties {

    /** 全局人工费率（元/小时）：工序未填 labor_rate 时兜底；仍为 0 则该工序不计人工 */
    private BigDecimal defaultLaborRate = BigDecimal.ZERO;

    /** 制造费用附加率（C-2）：制造费用 = 人工成本 × 本值，0 表示不分摊 */
    private BigDecimal overheadRate = BigDecimal.ZERO;
}
