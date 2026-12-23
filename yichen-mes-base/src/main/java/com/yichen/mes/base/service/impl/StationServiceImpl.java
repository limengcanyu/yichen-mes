package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.base.service.StationService;
import org.springframework.stereotype.Service;

@Service
public class StationServiceImpl extends ServiceImpl<StationMapper, Station> implements StationService {

    @Override
    public boolean updateStation(Station entity) {
        boolean updated = updateById(entity);
        if (entity.getCalendarId() == null && entity.getId() != null) {
            lambdaUpdate().set(Station::getCalendarId, null)
                    .eq(Station::getId, entity.getId()).update();
        }
        return updated;
    }
}
