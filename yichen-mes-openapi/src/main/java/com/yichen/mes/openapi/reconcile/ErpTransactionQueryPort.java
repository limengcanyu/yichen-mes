package com.yichen.mes.openapi.reconcile;

import com.yichen.mes.openapi.dto.ErpTransactionDto;

import java.util.List;

/**
 * 对账取 ERP 流水的端口（M106）。
 *
 * <p>抽这一层是为了两件事：① 对账服务不必知道 HTTP 细节（签名、重试、分批都在 {@code ErpOpenApiClient}）；
 * ② 测试可以替换成记录型假实现——**不用 Mockito**（本机 Java 25 上 inline mock 会连 Spring 上下文一起弄挂）。
 */
public interface ErpTransactionQueryPort {

    /** ERP 集成是否可用；false 时调用方直接降级为「只判事件层」，不发请求 */
    boolean enabled();

    /**
     * 按业务单号批量反查流水。
     *
     * <p>返回空列表是正常结果（ERP 确实没收到），与「调用失败」必须区分：
     * 失败抛 {@code ErpCallException}，对账据此降级为「ERP 不可达」而不是「差异」。
     */
    List<ErpTransactionDto> fetchTransactions(List<String> bizNos);
}
