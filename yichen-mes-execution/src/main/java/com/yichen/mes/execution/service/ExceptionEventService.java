package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.dto.AndonBoardView;
import com.yichen.mes.execution.entity.ExceptionEvent;

/** 异常事件 / 安灯呼叫服务：状态迁移走 States.EXCEPTION_EVENT 白名单 */
public interface ExceptionEventService extends IService<ExceptionEvent> {

    /** 登记异常（工单级 / 工位级；两者至少一个） */
    ExceptionEvent open(ExceptionEvent event);

    /** 责任人接单：OPEN|ESCALATED → PROCESSING，首次接单写 responded_at/by */
    void process(Long id);

    /** 处理完成：OPEN|PROCESSING|ESCALATED → CLOSED（结果必填） */
    void close(Long id, String resolution);

    /**
     * 安灯看板：未关闭呼叫 + 今日统计（MTTA/MTTR/按类型/按工位）。
     *
     * @param stationId 只看某工位（可空）
     */
    AndonBoardView board(Long stationId);
}
