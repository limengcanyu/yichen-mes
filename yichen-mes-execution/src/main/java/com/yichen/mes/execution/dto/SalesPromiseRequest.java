package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * 销售承诺写回请求（M28）：把算出来的交期写到 ERP 销售订单行。
 *
 * <p>不带幂等键：由服务端按「分钟 + 内容指纹」生成，同一次点击的自动重试自然复用同一个键。
 */
@Data
public class SalesPromiseRequest {

    private List<Line> items;

    @Data
    public static class Line {

        /** ERP 销售订单明细 id */
        private Long itemId;

        /** 承诺交付日，不得早于今天（ERP 侧同样校验） */
        private LocalDate promisedDate;
    }
}
