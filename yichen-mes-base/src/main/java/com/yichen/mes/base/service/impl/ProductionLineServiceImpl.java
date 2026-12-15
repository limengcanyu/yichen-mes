package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.ProductionLine;
import com.yichen.mes.base.mapper.ProductionLineMapper;
import com.yichen.mes.base.service.ProductionLineService;
import org.springframework.stereotype.Service;

@Service
public class ProductionLineServiceImpl extends ServiceImpl<ProductionLineMapper, ProductionLine> implements ProductionLineService {
}
