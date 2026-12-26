package com.yichen.mes.openapi.reconcile;

import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpTransactionDto;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** {@link ErpTransactionQueryPort} 的默认实现：直接委托开放平台客户端 */
@Component
@RequiredArgsConstructor
public class ErpTransactionQueryAdapter implements ErpTransactionQueryPort {

    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;

    @Override
    public boolean enabled() {
        return properties.isEnabled();
    }

    @Override
    public List<ErpTransactionDto> fetchTransactions(List<String> bizNos) {
        return client.fetchTransactions(bizNos);
    }
}
