package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.mapper.EquipmentMapper;
import com.yichen.mes.base.service.EquipmentService;
import org.springframework.stereotype.Service;

@Service
public class EquipmentServiceImpl extends ServiceImpl<EquipmentMapper, Equipment> implements EquipmentService {

    @Override
    public void updateEquipment(Equipment entity) {
        updateById(entity);
        // updateById 跳 null（坑 16）：页面清空「工作日历」时必须显式 set 一次，否则永远解绑不掉
        if (entity.getCalendarId() == null && entity.getId() != null) {
            lambdaUpdate().set(Equipment::getCalendarId, null)
                    .eq(Equipment::getId, entity.getId()).update();
        }
    }
}
