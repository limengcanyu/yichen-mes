package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.OutboxEventView;
import com.yichen.mes.execution.dto.OutboxRetryResult;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.OutboxOpsService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.List;

/** Outbox 运维实现 */
@Service
public class OutboxOpsServiceImpl extends ServiceImpl<OutboxEventMapper, OutboxEvent>
        implements OutboxOpsService {

    private static final String NEW = "NEW";
    private static final String FAILED = "FAILED";
    private static final String DEAD = "DEAD";
    private static final int BATCH_LIMIT = 50;

    @Override
    public IPage<OutboxEventView> page(long pageNum, long pageSize, String status, String topic, String keyword) {
        LambdaQueryWrapper<OutboxEvent> query = new LambdaQueryWrapper<OutboxEvent>()
                .eq(StringUtils.hasText(status), OutboxEvent::getSendStatus, status)
                .eq(StringUtils.hasText(topic), OutboxEvent::getTopic, topic)
                // 事件表没有业务单号列，工单号/领料单号都在 JSON 里，只能 LIKE payload
                .and(StringUtils.hasText(keyword), w -> w
                        .like(OutboxEvent::getDocNo, keyword)
                        .or().like(OutboxEvent::getPayload, keyword))
                .orderByDesc(OutboxEvent::getId);
        return page(new Page<>(pageNum, pageSize), query).convert(this::toView);
    }

    @Override
    public OutboxEventView detail(Long id) {
        OutboxEvent event = mustGet(id);
        OutboxEventView view = toView(event);
        view.setPayload(event.getPayload());
        return view;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void retry(Long id) {
        reset(mustGet(id), false);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OutboxRetryResult retryBatch(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要重投的事件");
        }
        if (ids.size() > BATCH_LIMIT) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单次最多重投 " + BATCH_LIMIT + " 条");
        }
        int retried = 0;
        int skipped = 0;
        for (Long id : ids) {
            OutboxEvent event = getById(id);
            if (event == null) {
                skipped++;
                continue;
            }
            // 批量里状态不对的跳过，不让一条脏数据把整批回滚
            if (!retryable(event)) {
                skipped++;
                continue;
            }
            reset(event, true);
            retried++;
        }
        return new OutboxRetryResult(retried, skipped);
    }

    // ---------------------------------------------------------------- 内部

    private void reset(OutboxEvent event, boolean inBatch) {
        if (!retryable(event) && !inBatch) {
            throw new BusinessException(ErrorCode.OUTBOX_RETRY_REJECTED,
                    "事件 " + event.getId() + " 当前状态 " + event.getSendStatus() + "，只有 FAILED / DEAD 可以重投");
        }
        event.setSendStatus(NEW);
        event.setRetryCount(0);
        event.setNextRetryAt(null);
        // lastError 保留到下次投递覆盖：便于对照"改了环境之后是否还报同样的错"
        updateById(event);
        // updateById 跳过 null，退避时间必须显式 set(null)，否则重投后还要干等
        lambdaUpdate().eq(OutboxEvent::getId, event.getId())
                .set(OutboxEvent::getNextRetryAt, null)
                .update();
    }

    private boolean retryable(OutboxEvent event) {
        return FAILED.equals(event.getSendStatus()) || DEAD.equals(event.getSendStatus());
    }

    private OutboxEvent mustGet(Long id) {
        OutboxEvent event = getById(id);
        if (event == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Outbox 事件不存在");
        }
        return event;
    }

    private OutboxEventView toView(OutboxEvent event) {
        OutboxEventView view = new OutboxEventView();
        view.setId(event.getId());
        view.setTopic(event.getTopic());
        view.setSendStatus(event.getSendStatus());
        view.setRetryCount(event.getRetryCount());
        view.setSentAt(event.getSentAt());
        view.setNextRetryAt(event.getNextRetryAt());
        view.setLastError(event.getLastError());
        view.setCreatedTime(event.getCreatedTime());
        return view;
    }
}
