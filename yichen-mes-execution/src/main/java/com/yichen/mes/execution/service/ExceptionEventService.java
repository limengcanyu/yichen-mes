package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.entity.ExceptionEvent;

/** 异常事件服务：状态迁移走 States.EXCEPTION_EVENT 白名单 */
public interface ExceptionEventService extends IService<ExceptionEvent> {

    /** 登记异常（工单级或工序任务级） */
    ExceptionEvent open(ExceptionEvent event);

    /** 责任人接单：OPEN → PROCESSING */
    void process(Long id);

    /** 处理完成：PROCESSING → CLOSED（结果必填） */
    void close(Long id, String resolution);
}
