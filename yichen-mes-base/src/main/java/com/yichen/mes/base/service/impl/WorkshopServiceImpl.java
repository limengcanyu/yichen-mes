package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Workshop;
import com.yichen.mes.base.mapper.WorkshopMapper;
import com.yichen.mes.base.service.WorkshopService;
import org.springframework.stereotype.Service;

@Service
public class WorkshopServiceImpl extends ServiceImpl<WorkshopMapper, Workshop> implements WorkshopService {
}
