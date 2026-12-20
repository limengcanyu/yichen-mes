package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.execution.dto.MrpDemandConsumption;
import com.yichen.mes.execution.dto.MrpDemandRequest;
import com.yichen.mes.execution.dto.MrpDemandView;

import java.time.LocalDate;

/** MRP 需求池（M25）：预测与独立需求的维护与冲销预览 */
public interface MrpDemandService {

    IPage<MrpDemandView> page(long pageNum, long pageSize, String demandType, String status,
                              String keyword, LocalDate from, LocalDate to);

    MrpDemandView create(MrpDemandRequest request);

    MrpDemandView update(Long id, MrpDemandRequest request);

    void activate(Long id);

    void cancel(Long id);

    void delete(Long id);

    /** 预测行当前被哪些销售单冲掉多少、剩多少（实时算，与 MRP 同一套规则） */
    MrpDemandConsumption consumption(Long id);
}
