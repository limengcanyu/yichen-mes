package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Factory;
import com.yichen.mes.base.mapper.FactoryMapper;
import com.yichen.mes.base.service.FactoryService;
import org.springframework.stereotype.Service;

@Service
public class FactoryServiceImpl extends ServiceImpl<FactoryMapper, Factory> implements FactoryService {
}
