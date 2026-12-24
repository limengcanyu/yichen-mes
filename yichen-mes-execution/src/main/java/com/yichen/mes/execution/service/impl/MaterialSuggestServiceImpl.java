package com.yichen.mes.execution.service.impl;

import com.yichen.mes.base.dto.BomDetail;
import com.yichen.mes.base.dto.BomLineView;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.base.support.BomQty;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialSuggest;
import com.yichen.mes.execution.dto.MaterialSuggestLine;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.MaterialSuggestService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 领料建议计算：口径唯一权威在此，前后端不允许各自再乘一遍。
 * suggestQty = qtyPer × planQty ÷ baseQty × (1 + lossRate)，保留 4 位。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialSuggestServiceImpl implements MaterialSuggestService {

    private static final int SCALE = 4;

    private final WorkOrderMapper workOrderMapper;
    private final BomService bomService;
    private final MaterialStockPort stockPort;
    private final MaterialMapper materialMapper;

    @Override
    public MaterialSuggest suggest(Long workOrderId) {
        WorkOrder order = workOrderId == null ? null : workOrderMapper.selectById(workOrderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        MaterialSuggest result = new MaterialSuggest();
        result.setWorkOrderId(order.getId());
        result.setPlanQty(order.getPlanQty());

        Bom bom = resolveBom(order);
        if (bom == null) {
            result.setMessage("该产品未配置生效 BOM，请手工录入领料明细");
            return result;
        }
        if (!"ACTIVE".equals(bom.getStatus())) {
            result.setMessage("工单引用的 BOM 已归档，不能再用于领料建议");
            return result;
        }

        BomDetail detail = bomService.detail(bom.getId());
        result.setBomId(bom.getId());
        result.setBomCode(bom.getCode());
        result.setBomVersion(bom.getBomVersion());
        result.setBaseQty(bom.getBaseQty());

        for (BomLineView line : detail.getLines()) {
            if (!"ACTIVE".equals(line.getStatus())) {
                continue;
            }
            MaterialSuggestLine view = new MaterialSuggestLine();
            view.setLineNo(line.getLineNo());
            view.setMaterialId(line.getComponentMaterialId());
            view.setMaterialCode(line.getMaterialCode());
            view.setMaterialName(line.getMaterialName());
            view.setUnit(line.getUnit());
            view.setQtyPer(line.getQtyPer());
            view.setLossRate(line.getLossRate());
            view.setIsKey(line.getIsKey());
            view.setSuggestQty(suggestQty(line.getQtyPer(), line.getLossRate(), order.getPlanQty(),
                    bom.getBaseQty()));
            view.setLevel(1);
            Material component = materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                    .eq(Material::getErpMaterialId, line.getComponentMaterialId()).last("LIMIT 1"));
            view.setTracking(component == null ? null : component.getTracking());
            // 库存是辅助信息：ERP 不可用时留 null，不阻断建议生成
            BigDecimal onHand = stockPort.onHandQty(line.getComponentMaterialId());
            view.setOnHandQty(onHand);
            if (onHand != null) {
                view.setShortage(view.getSuggestQty().subtract(onHand));
            }
            result.getLines().add(view);
        }
        return result;
    }

    private Bom resolveBom(WorkOrder order) {
        if (order.getBomId() != null) {
            return bomService.getById(order.getBomId());
        }
        return order.getProductMaterialId() == null
                ? null : bomService.findActiveByProduct(order.getProductMaterialId());
    }

    private BigDecimal suggestQty(BigDecimal qtyPer, BigDecimal lossRate, BigDecimal planQty,
                                  BigDecimal baseQty) {
        // 口径唯一实现在 base.support.BomQty，倒冲与齐套校验共用，防止三处各乘一遍
        return BomQty.demand(qtyPer, lossRate, planQty, baseQty);
    }
}
