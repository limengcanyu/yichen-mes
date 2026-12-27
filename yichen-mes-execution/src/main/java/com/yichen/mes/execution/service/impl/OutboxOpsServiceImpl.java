package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.spi.OutboxDispatchTrigger;
import com.yichen.mes.execution.dto.OutboxEventView;
import com.yichen.mes.execution.dto.OutboxRepushRequest;
import com.yichen.mes.execution.dto.OutboxRepushResult;
import com.yichen.mes.execution.dto.OutboxRetryResult;
import com.yichen.mes.execution.dto.OutboxStatusCount;
import com.yichen.mes.execution.dto.OutboxSummaryView;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.OutboxOpsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Outbox 运维实现 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxOpsServiceImpl extends ServiceImpl<OutboxEventMapper, OutboxEvent>
        implements OutboxOpsService {

    private static final String NEW = "NEW";
    private static final String SENT = "SENT";
    private static final String FAILED = "FAILED";
    private static final String DEAD = "DEAD";
    private static final int BATCH_LIMIT = 50;
    private static final int SAMPLE_LIMIT = 3;

    /**
     * 投递器实现（在 openapi 模块）。用 {@link ObjectProvider} 而不是直接注入：
     * execution 模块看不到 openapi 的类（依赖方向 openapi → execution），这是**模块边界**
     * 而不是循环依赖，只能通过 common 的 SPI 拿；切片测试里没装配实现时退化为
     * 「只重置不投递」（回执 dispatched = -1），不会因为找不到 Bean 起不来。
     */
    private final ObjectProvider<OutboxDispatchTrigger> dispatchTrigger;

    @Override
    public IPage<OutboxEventView> page(long pageNum, long pageSize, String status, String topic, String keyword) {
        LambdaQueryWrapper<OutboxEvent> query = new LambdaQueryWrapper<OutboxEvent>()
                .eq(StringUtils.hasText(status), OutboxEvent::getSendStatus, status)
                .eq(StringUtils.hasText(topic), OutboxEvent::getTopic, topic)
                // 单号列 M107 起才有值（V56 回填），历史事件仍可能为空，所以连带 payload 一起搜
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

    // ---------------------------------------------------------------- M110

    @Override
    public OutboxSummaryView summary() {
        OutboxSummaryView view = new OutboxSummaryView();
        Map<String, OutboxSummaryView.TopicStat> byTopic = new LinkedHashMap<>();
        for (OutboxStatusCount row : baseMapper.selectStatusCounts()) {
            if (!StringUtils.hasText(row.getTopic())) {
                continue;
            }
            OutboxSummaryView.TopicStat stat = byTopic.computeIfAbsent(row.getTopic(), t -> {
                OutboxSummaryView.TopicStat created = new OutboxSummaryView.TopicStat();
                created.setTopic(t);
                return created;
            });
            switch (normalize(row.getSendStatus())) {
                case DEAD -> {
                    stat.setDead(stat.getDead() + row.getCnt());
                    LocalDateTime earliest = row.getEarliestDeadTime();
                    if (earliest != null && (stat.getEarliestDeadTime() == null
                            || earliest.isBefore(stat.getEarliestDeadTime()))) {
                        stat.setEarliestDeadTime(earliest);
                    }
                }
                case FAILED -> stat.setFailed(stat.getFailed() + row.getCnt());
                case SENT -> stat.setSent(stat.getSent() + row.getCnt());
                default -> stat.setPending(stat.getPending() + row.getCnt());
            }
        }
        List<OutboxSummaryView.TopicStat> topics = new ArrayList<>(byTopic.values());
        // 死信多的主题排前面：这个页面的第一诉求是「先看哪儿炸了」
        topics.sort((a, b) -> {
            int byDead = Long.compare(b.getDead(), a.getDead());
            return byDead != 0 ? byDead : a.getTopic().compareTo(b.getTopic());
        });
        view.setTopics(topics);

        OutboxSummaryView.Total total = new OutboxSummaryView.Total();
        for (OutboxSummaryView.TopicStat stat : topics) {
            total.setDead(total.getDead() + stat.getDead());
            total.setFailed(total.getFailed() + stat.getFailed());
            total.setPending(total.getPending() + stat.getPending());
            total.setSent(total.getSent() + stat.getSent());
        }
        view.setTotal(total);
        return view;
    }

    @Override
    public OutboxRepushResult repush(OutboxRepushRequest request) {
        OutboxRepushRequest req = request == null ? new OutboxRepushRequest() : request;
        int limit = normalizeLimit(req.getLimit());
        boolean includeFailed = Boolean.TRUE.equals(req.getIncludeFailed());

        // 1) 取候选：多取 1 条探测「是否被截断」
        List<OutboxEvent> candidates = listRepushCandidates(req, includeFailed, limit + 1);
        OutboxRepushResult result = new OutboxRepushResult();
        result.setTruncated(candidates.size() > limit);
        List<OutboxEvent> target = candidates.size() > limit ? candidates.subList(0, limit) : candidates;
        result.setMatched(target.size());
        if (target.isEmpty()) {
            return result;
        }

        // 2) 过滤「没有消费者的主题」：重置了也永远推不走，只会让用户白等
        OutboxDispatchTrigger trigger = dispatchTrigger.getIfAvailable();
        List<Long> ids = new ArrayList<>();
        Set<String> topics = new LinkedHashSet<>();
        int unsupported = 0;
        for (OutboxEvent event : target) {
            String topic = event.getTopic();
            if (trigger != null && !trigger.supports(topic)) {
                unsupported++;
                log.warn("Outbox 重推跳过无消费者的主题：topic={}, id={}", topic, event.getId());
                continue;
            }
            ids.add(event.getId());
            topics.add(topic);
        }
        result.setTopics(new ArrayList<>(topics));

        // 3) 重置（不走 retryBatch：同类内部调用绕过代理、@Transactional 失效；
        //    而且这里要的正是「逐条判定、不整批回滚」，与私有 reset 的语义一致）
        int reset = 0;
        int skipped = unsupported;
        for (Long id : ids) {
            OutboxEvent event = getById(id);
            if (event == null || !retryable(event)) {
                skipped++;
                continue;
            }
            reset(event, true);
            reset++;
        }
        result.setReset(reset);
        result.setSkipped(skipped);

        // 4) 同步投递一轮（事务外：否则投递失败会把「已重置」一起回滚）
        result.setDispatched(trigger == null ? -1 : trigger.triggerOnce());

        // 5) 回查现状：投递器说「处理了 N 条」不等于「成功 N 条」
        if (!ids.isEmpty()) {
            fillAfterState(ids, result);
        }
        if (result.getDispatched() == 0 && reset > 0) {
            log.warn("Outbox 重推已重置 {} 条但本轮一条都没投出去，看 stillDead/samples", reset);
        }
        return result;
    }

    private List<OutboxEvent> listRepushCandidates(OutboxRepushRequest req, boolean includeFailed, int fetch) {
        List<String> statuses = includeFailed ? List.of(DEAD, FAILED) : List.of(DEAD);
        boolean byDocNos = req.getDocNos() != null && !req.getDocNos().isEmpty();
        return list(new LambdaQueryWrapper<OutboxEvent>()
                .in(OutboxEvent::getSendStatus, statuses)
                .eq(StringUtils.hasText(req.getTopic()), OutboxEvent::getTopic, req.getTopic())
                .in(byDocNos, OutboxEvent::getDocNo, byDocNos ? req.getDocNos() : List.of(""))
                .orderByAsc(OutboxEvent::getId)
                .last("LIMIT " + fetch));
    }

    private void fillAfterState(List<Long> ids, OutboxRepushResult result) {
        int dead = 0;
        int failed = 0;
        List<OutboxRepushResult.Sample> samples = new ArrayList<>();
        for (OutboxEvent event : listByIds(ids)) {
            String status = normalize(event.getSendStatus());
            if (!DEAD.equals(status) && !FAILED.equals(status)) {
                continue;
            }
            if (DEAD.equals(status)) {
                dead++;
            } else {
                failed++;
            }
            if (samples.size() < SAMPLE_LIMIT) {
                OutboxRepushResult.Sample sample = new OutboxRepushResult.Sample();
                sample.setId(event.getId());
                sample.setTopic(event.getTopic());
                sample.setDocNo(event.getDocNo());
                sample.setLastError(event.getLastError());
                samples.add(sample);
            }
        }
        result.setStillDead(dead);
        result.setStillFailed(failed);
        result.setSamples(samples);
    }

    private int normalizeLimit(Integer limit) {
        if (limit == null) {
            return BATCH_LIMIT;
        }
        if (limit < 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "limit 必须大于 0");
        }
        return Math.min(limit, BATCH_LIMIT);
    }

    private String normalize(String status) {
        return status == null ? "" : status;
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
        view.setDocNo(event.getDocNo());
        view.setSendStatus(event.getSendStatus());
        view.setRetryCount(event.getRetryCount());
        view.setSentAt(event.getSentAt());
        view.setNextRetryAt(event.getNextRetryAt());
        view.setLastError(event.getLastError());
        view.setCreatedTime(event.getCreatedTime());
        return view;
    }
}
