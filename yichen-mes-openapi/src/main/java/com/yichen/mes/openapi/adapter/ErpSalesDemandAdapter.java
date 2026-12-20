package com.yichen.mes.openapi.adapter;

import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSalesItemDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 销售需求适配器：把 ERP「待交销售订单行」接进执行域。
 *
 * <p>契约：任何失败（未启用、超时、签名失败）返回 <b>null</b>，让 MRP 页面显式标「ERP 不可用」；
 * 返回空列表只代表「确实没有待交行」。两者混同会让计划员以为订单都交完了。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpSalesDemandAdapter implements SalesDemandPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public List<SalesDemandLine> openSalesItems(LocalDate from, LocalDate to) {
        if (!properties.isEnabled()) {
            return null;
        }
        try {
            List<ErpSalesItemDto> rows = client.fetchOpenSalesItems(from, to);
            List<SalesDemandLine> lines = new ArrayList<>();
            for (ErpSalesItemDto row : rows) {
                if (row.getMaterialId() == null || row.getOpenQty() == null
                        || row.getOpenQty().signum() <= 0) {
                    continue;
                }
                SalesDemandLine line = new SalesDemandLine();
                line.setOrderNo(row.getOrderNo());
                line.setItemId(row.getItemId());
                line.setMaterialId(row.getMaterialId());
                line.setMaterialCode(row.getMaterialCode());
                line.setMaterialName(row.getMaterialName());
                line.setUnit(row.getUnit());
                line.setOpenQty(row.getOpenQty());
                line.setDeliveryDate(row.getDeliveryDate());
                line.setDateFallback(Boolean.TRUE.equals(row.getDateFallback()));
                line.setPromisedDate(row.getPromisedDate());
                lines.add(line);
            }
            return lines;
        } catch (ErpCallException e) {
            log.warn("拉取 ERP 待交销售行失败，MRP 按「销售需求未知」处理：{}", e.getMessage());
            return null;
        } catch (Exception e) {
            log.warn("拉取 ERP 待交销售行异常，MRP 按「销售需求未知」处理", e);
            return null;
        }
    }
}
