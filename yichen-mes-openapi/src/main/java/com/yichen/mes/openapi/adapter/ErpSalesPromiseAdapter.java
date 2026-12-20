package com.yichen.mes.openapi.adapter;

import com.yichen.mes.execution.stock.SalesPromiseLine;
import com.yichen.mes.execution.stock.SalesPromiseResult;
import com.yichen.mes.execution.stock.SalesPromiseWritePort;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSalesPromiseRequest;
import com.yichen.mes.openapi.dto.ErpSalesPromiseResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 销售承诺写回适配器（M28）：execution 的端口 → ERP 开放平台写接口。
 *
 * <p>与 {@link ErpSalesDemandAdapter} 的差别：读接口失败返回 null 让上层标「未知」，
 * 而<b>写接口失败必须抛</b>——写没写进去是二值事实，吞掉异常会让页面显示「已承诺」而 ERP 里什么都没有。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpSalesPromiseAdapter implements SalesPromiseWritePort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public SalesPromiseResult write(String idempotencyKey, List<SalesPromiseLine> lines) {
        if (!properties.isEnabled()) {
            throw new ErpCallException(-1, "未启用 ERP 集成（yichen.mes.erp.enabled=false），无法写回承诺日", false);
        }
        ErpSalesPromiseRequest req = new ErpSalesPromiseRequest();
        req.setIdempotencyKey(idempotencyKey);
        List<ErpSalesPromiseRequest.Line> items = new ArrayList<>();
        for (SalesPromiseLine line : lines) {
            ErpSalesPromiseRequest.Line item = new ErpSalesPromiseRequest.Line();
            item.setItemId(line.getItemId());
            item.setPromisedDate(line.getPromisedDate());
            items.add(item);
        }
        req.setItems(items);

        ErpSalesPromiseResponse resp = client.promiseSales(req);
        SalesPromiseResult result = new SalesPromiseResult();
        result.setAccepted(resp.getAccepted());
        List<SalesPromiseResult.Item> out = new ArrayList<>();
        if (resp.getItems() != null) {
            for (ErpSalesPromiseResponse.Item item : resp.getItems()) {
                SalesPromiseResult.Item row = new SalesPromiseResult.Item();
                row.setItemId(item.getItemId());
                row.setOrderNo(item.getOrderNo());
                row.setPromisedDate(item.getPromisedDate());
                row.setDeliveryDate(item.getDeliveryDate());
                row.setLateVsRequest(item.getLateVsRequest());
                out.add(row);
            }
        }
        result.setItems(out);
        log.info("销售承诺写回成功：{} 行（idemKey={}）", result.getAccepted(), idempotencyKey);
        return result;
    }
}
