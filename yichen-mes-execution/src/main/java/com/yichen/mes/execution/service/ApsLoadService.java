package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.ApsLoadView;

import java.time.LocalDate;

/** 产能负荷图（APS-3A）：只读，按「工位 × 日期」摊开已排负荷 */
public interface ApsLoadService {

    /**
     * @param from      起（含），为空取今天
     * @param to        止（含），为空取 from + 13 天
     * @param stationId 只看某一台，为空看全部可用工位
     */
    ApsLoadView load(LocalDate from, LocalDate to, Long stationId);
}
