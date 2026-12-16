package com.yichen.mes.execution.service.impl;

import com.yichen.mes.execution.dto.MaterialSuggest;
import com.yichen.mes.execution.dto.MaterialSuggestLine;
import com.yichen.mes.execution.dto.ShortageCheck;
import com.yichen.mes.execution.dto.ShortageLine;
import com.yichen.mes.execution.service.MaterialSuggestService;
import com.yichen.mes.execution.service.ShortageCheckService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 齐套口径：需求直接取自领料建议（禁止再算一遍），只把"结存未知"和"真缺料"分开。
 * 库存未知不算缺料——ERP 抖动不能让车间停线。
 */
@Service
@RequiredArgsConstructor
public class ShortageCheckServiceImpl implements ShortageCheckService {

    private final MaterialSuggestService suggestService;

    @Override
    public ShortageCheck check(Long workOrderId) {
        MaterialSuggest suggest = suggestService.suggest(workOrderId);

        ShortageCheck check = new ShortageCheck();
        check.setWorkOrderId(suggest.getWorkOrderId());
        check.setBomCode(suggest.getBomCode());
        check.setBomVersion(suggest.getBomVersion());
        check.setMessage(suggest.getMessage());

        boolean ready = true;
        int unknown = 0;
        for (MaterialSuggestLine line : suggest.getLines()) {
            ShortageLine view = new ShortageLine();
            view.setMaterialId(line.getMaterialId());
            view.setMaterialCode(line.getMaterialCode());
            view.setMaterialName(line.getMaterialName());
            view.setUnit(line.getUnit());
            view.setRequiredQty(line.getSuggestQty());
            view.setOnHandQty(line.getOnHandQty());
            view.setShortage(line.getShortage());
            view.setIsKey(line.getIsKey());
            if (line.getOnHandQty() == null) {
                unknown++;
            } else if (line.getShortage() != null && line.getShortage().compareTo(BigDecimal.ZERO) > 0) {
                ready = false;
            }
            check.getLines().add(view);
        }
        check.setUnknownCount(unknown);
        check.setReady(ready);
        return check;
    }
}
