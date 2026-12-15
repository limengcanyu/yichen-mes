package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.OperationStep;
import com.yichen.mes.base.mapper.OperationStepMapper;
import com.yichen.mes.base.service.OperationStepService;
import org.springframework.stereotype.Service;

@Service
public class OperationStepServiceImpl extends ServiceImpl<OperationStepMapper, OperationStep> implements OperationStepService {
}
