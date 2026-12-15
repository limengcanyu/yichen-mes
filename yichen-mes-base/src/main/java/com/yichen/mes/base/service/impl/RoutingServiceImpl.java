package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.mapper.RoutingMapper;
import com.yichen.mes.base.service.RoutingService;
import org.springframework.stereotype.Service;

@Service
public class RoutingServiceImpl extends ServiceImpl<RoutingMapper, Routing> implements RoutingService {
}
