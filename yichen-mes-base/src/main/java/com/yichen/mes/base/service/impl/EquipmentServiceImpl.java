package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.mapper.EquipmentMapper;
import com.yichen.mes.base.service.EquipmentService;
import org.springframework.stereotype.Service;

@Service
public class EquipmentServiceImpl extends ServiceImpl<EquipmentMapper, Equipment> implements EquipmentService {
}
