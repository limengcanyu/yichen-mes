package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.mapper.ExceptionEventMapper;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.statemachine.States;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/** 异常事件服务实现 */
@Service
public class ExceptionEventServiceImpl extends ServiceImpl<ExceptionEventMapper, ExceptionEvent>
        implements ExceptionEventService {

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ExceptionEvent open(ExceptionEvent event) {
        if (event.getWorkOrderId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "异常事件必须关联工单");
        }
        if (event.getType() == null || event.getType().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "异常类型必填");
        }
        event.setStatus("OPEN");
        save(event);
        return event;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void process(Long id) {
        ExceptionEvent event = mustGet(id);
        States.assertTransition(States.EXCEPTION_EVENT, "异常事件", event.getStatus(), "PROCESSING");
        event.setStatus("PROCESSING");
        updateById(event);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void close(Long id, String resolution) {
        ExceptionEvent event = mustGet(id);
        States.assertTransition(States.EXCEPTION_EVENT, "异常事件", event.getStatus(), "CLOSED");
        if (resolution == null || resolution.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处理结果必填");
        }
        event.setStatus("CLOSED");
        event.setResolution(resolution);
        event.setClosedAt(LocalDateTime.now());
        updateById(event);
    }

    private ExceptionEvent mustGet(Long id) {
        ExceptionEvent event = getById(id);
        if (event == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "异常事件不存在");
        }
        return event;
    }
}
