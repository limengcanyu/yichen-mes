package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.mapper.EquipmentMapper;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

@Service
public class EquipmentServiceImpl extends ServiceImpl<EquipmentMapper, Equipment> implements EquipmentService {

    private static final BigDecimal HUNDRED = new BigDecimal("100");

    @Override
    public Equipment createEquipment(Equipment entity) {
        validateTarget(entity.getOeeTarget(), entity.getAvailabilityTarget());
        save(entity);
        return entity;
    }

    @Override
    public void updateEquipment(Equipment entity) {
        validateTarget(entity.getOeeTarget(), entity.getAvailabilityTarget());
        updateById(entity);
        if (entity.getId() == null) {
            return;
        }
        // updateById 跳 null（坑 16）：页面「清空日历 / 清空目标」必须显式 set 一次，否则永远清不掉
        var chain = lambdaUpdate().eq(Equipment::getId, entity.getId());
        boolean touched = false;
        if (entity.getCalendarId() == null) {
            chain.set(Equipment::getCalendarId, null);
            touched = true;
        }
        if (entity.getOeeTarget() == null) {
            chain.set(Equipment::getOeeTarget, null);
            touched = true;
        }
        if (entity.getAvailabilityTarget() == null) {
            chain.set(Equipment::getAvailabilityTarget, null);
            touched = true;
        }
        if (touched) {
            chain.update();
        }
    }

    @Override
    public void validateTarget(BigDecimal oeeTarget, BigDecimal availabilityTarget) {
        checkOne("OEE 目标", oeeTarget);
        checkOne("可用性目标", availabilityTarget);
    }

    private void checkOne(String label, BigDecimal value) {
        if (value == null) {
            return;
        }
        if (value.signum() <= 0 || value.compareTo(HUNDRED) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "必须在 0~100 之间（百分比）");
        }
    }
}
