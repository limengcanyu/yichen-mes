package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.AndonBoardView;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.ExceptionEventMapper;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.statemachine.States;
import com.yichen.mes.execution.support.AndonSla;
import com.yichen.mes.execution.support.AndonTypes;
import com.yichen.mes.framework.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 异常事件 / 安灯呼叫服务实现。
 * <p>
 * M32 的两条硬口径：
 * ① 人工呼叫（source=MANUAL）只允许现场做得到的五类，系统链路（AUTO）不受限——给 AUTO 也加
 * 白名单会拒掉历史值与内部结论类事件（`EQUIPMENT_DOWN`、`BACKFLUSH_GAP_ON_COMPLETE`）。
 * ② 呼叫<b>不</b>自动挂起工单、<b>不</b>写设备状态区间：缺料呼叫不等于停线；人工报设备故障若
 * 同时驱动 `dev_state_span`，会和采集网关的停机区间双计，OEE 立刻错。
 */
@Service
@RequiredArgsConstructor
public class ExceptionEventServiceImpl extends ServiceImpl<ExceptionEventMapper, ExceptionEvent>
        implements ExceptionEventService {

    public static final String SOURCE_AUTO = "AUTO";
    public static final String SOURCE_MANUAL = "MANUAL";
    private static final Set<String> SOURCES = Set.of(SOURCE_AUTO, SOURCE_MANUAL);

    private final WorkOrderMapper workOrderMapper;
    private final OperationTaskMapper operationTaskMapper;
    private final StationMapper stationMapper;
    private final OperationMapper operationMapper;
    private final AndonSla sla;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ExceptionEvent open(ExceptionEvent event) {
        if (event.getWorkOrderId() == null && event.getStationId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "安灯呼叫必须关联工单或工位（至少一个）");
        }
        String type = event.getType();
        if (type == null || type.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "异常类型必填");
        }
        String source = event.getSource() == null || event.getSource().isBlank() ? SOURCE_AUTO : event.getSource();
        if (!SOURCES.contains(source)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "来源只能是 AUTO 或 MANUAL，收到 " + source);
        }
        if (SOURCE_MANUAL.equals(source) && !AndonTypes.manualAllowed(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "人工呼叫只支持：" + AndonTypes.manualRange() + "，收到 " + type);
        }
        requireWorkOrder(event.getWorkOrderId());
        requireStation(event.getStationId());
        event.setSource(source);
        event.setStatus("OPEN");
        // 服务端字段以这里为准，避免前端传进来一条「已关闭」的呼叫
        event.setRespondedAt(null);
        event.setRespondedBy(null);
        event.setClosedAt(null);
        event.setEscalatedAt(null);
        save(event);
        return event;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void process(Long id) {
        ExceptionEvent event = mustGet(id);
        States.assertTransition(States.EXCEPTION_EVENT, "异常事件", event.getStatus(), "PROCESSING");
        if (event.getRespondedAt() == null) {
            event.setRespondedAt(LocalDateTime.now());
            event.setRespondedBy(SecurityUtils.currentUserId());
        }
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
        event.setResolution(truncate(resolution));
        event.setClosedAt(LocalDateTime.now());
        updateById(event);
    }

    @Override
    public AndonBoardView board(Long stationId) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime todayStart = LocalDate.now().atStartOfDay();

        // 只统计人工呼叫：AUTO 是系统留痕（强行下达缺料、倒冲失败、采集停机），
        // 它的关闭责任在系统链路而不在班组——混进来会让看板长期挂满红色历史行，
        // 「安灯」就失去了「有人在等」的含义（真机首次验收 30 条历史 AUTO 全被扫成超时）
        List<ExceptionEvent> openRows = list(Wrappers.<ExceptionEvent>lambdaQuery()
                .ne(ExceptionEvent::getStatus, "CLOSED")
                .eq(ExceptionEvent::getSource, SOURCE_MANUAL)
                .eq(stationId != null, ExceptionEvent::getStationId, stationId)
                .orderByAsc(ExceptionEvent::getCreatedTime));

        // 统计只认 created_time 落在今日的行：昨天开、今天关的呼叫属于昨天的事
        List<ExceptionEvent> todayRows = list(Wrappers.<ExceptionEvent>lambdaQuery()
                .ge(ExceptionEvent::getCreatedTime, todayStart)
                .eq(ExceptionEvent::getSource, SOURCE_MANUAL)
                .eq(stationId != null, ExceptionEvent::getStationId, stationId));

        AndonBoardView view = new AndonBoardView();
        view.setSlaMinutes(sla.snapshot());

        Names names = loadNames(openRows, todayRows);

        view.setUnresponded((int) openRows.stream().filter(e -> "OPEN".equals(e.getStatus())).count());
        view.setProcessing((int) openRows.stream().filter(e -> "PROCESSING".equals(e.getStatus())).count());
        view.setEscalated((int) openRows.stream().filter(e -> "ESCALATED".equals(e.getStatus())).count());
        view.setOverdue((int) openRows.stream().filter(e -> isOverdue(e, now)).count());
        view.setClosedToday((int) todayRows.stream().filter(e -> "CLOSED".equals(e.getStatus())).count());
        view.setMttaMinutes(averageMinutes(todayRows.stream()
                .filter(e -> e.getRespondedAt() != null)
                .map(e -> Duration.between(e.getCreatedTime(), e.getRespondedAt()))));
        view.setMttrMinutes(averageMinutes(todayRows.stream()
                .filter(e -> e.getClosedAt() != null)
                .map(e -> Duration.between(e.getCreatedTime(), e.getClosedAt()))));

        view.setOpen(openRows.stream()
                .sorted(Comparator.comparing(ExceptionEvent::getCreatedTime))
                .map(e -> toCall(e, names, now))
                .collect(Collectors.toList()));
        view.setByType(groupByType(todayRows));
        view.setByStation(groupByStation(todayRows, names));
        return view;
    }

    // ------------------------------------------------------------------ 内部

    private ExceptionEvent mustGet(Long id) {
        ExceptionEvent event = getById(id);
        if (event == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "异常事件不存在");
        }
        return event;
    }

    private void requireWorkOrder(Long workOrderId) {
        if (workOrderId == null) {
            return;
        }
        WorkOrder order = workOrderMapper.selectById(workOrderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在：" + workOrderId);
        }
    }

    private void requireStation(Long stationId) {
        if (stationId == null) {
            return;
        }
        Station station = stationMapper.selectById(stationId);
        if (station == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工位不存在：" + stationId);
        }
    }

    private boolean isOverdue(ExceptionEvent e, LocalDateTime now) {
        if ("CLOSED".equals(e.getStatus()) || e.getCreatedTime() == null) {
            return false;
        }
        return minutes(e.getCreatedTime(), now) > sla.of(e.getType());
    }

    private AndonBoardView.Call toCall(ExceptionEvent e, Names names, LocalDateTime now) {
        AndonBoardView.Call call = new AndonBoardView.Call();
        call.setId(e.getId());
        call.setDocNo(e.getDocNo());
        call.setType(e.getType());
        call.setTypeLabel(AndonTypes.label(e.getType()));
        call.setSource(e.getSource());
        call.setStatus(e.getStatus());
        call.setWorkOrderId(e.getWorkOrderId());
        call.setWorkOrderNo(names.orderNos.get(e.getWorkOrderId()));
        call.setOperationTaskId(e.getOperationTaskId());
        call.setOperationName(names.operationNames.get(e.getOperationTaskId()));
        call.setStationId(e.getStationId());
        call.setStationName(names.stationNames.get(e.getStationId()));
        call.setDescription(e.getDescription());
        call.setCreatedAt(e.getCreatedTime());
        call.setRespondedAt(e.getRespondedAt());
        call.setClosedAt(e.getClosedAt());
        call.setResolution(e.getResolution());
        call.setWaitedMinutes(minutes(e.getCreatedTime(), e.getClosedAt() != null ? e.getClosedAt() : now));
        call.setOverdue(isOverdue(e, now));
        return call;
    }

    private List<AndonBoardView.Group> groupByType(List<ExceptionEvent> rows) {
        Map<String, List<ExceptionEvent>> grouped = rows.stream()
                .collect(Collectors.groupingBy(e -> e.getType() == null ? "OTHER" : e.getType(),
                        LinkedHashMap::new, Collectors.toList()));
        List<AndonBoardView.Group> groups = new ArrayList<>();
        grouped.forEach((type, list) -> {
            AndonBoardView.Group g = new AndonBoardView.Group();
            g.setKey(type);
            g.setLabel(AndonTypes.label(type));
            g.setCalls(list.size());
            g.setClosed((int) list.stream().filter(e -> "CLOSED".equals(e.getStatus())).count());
            g.setAvgRespondMinutes(averageMinutes(list.stream()
                    .filter(e -> e.getRespondedAt() != null)
                    .map(e -> Duration.between(e.getCreatedTime(), e.getRespondedAt()))));
            groups.add(g);
        });
        groups.sort(Comparator.comparing(AndonBoardView.Group::getCalls).reversed());
        return groups;
    }

    private List<AndonBoardView.Group> groupByStation(List<ExceptionEvent> rows, Names names) {
        Map<Long, List<ExceptionEvent>> grouped = rows.stream()
                .filter(e -> e.getStationId() != null)
                .collect(Collectors.groupingBy(ExceptionEvent::getStationId, LinkedHashMap::new, Collectors.toList()));
        List<AndonBoardView.Group> groups = new ArrayList<>();
        grouped.forEach((stationId, list) -> {
            AndonBoardView.Group g = new AndonBoardView.Group();
            g.setKey(String.valueOf(stationId));
            g.setLabel(Objects.requireNonNullElse(names.stationNames.get(stationId), String.valueOf(stationId)));
            g.setCalls(list.size());
            g.setClosed((int) list.stream().filter(e -> "CLOSED".equals(e.getStatus())).count());
            g.setAvgRespondMinutes(averageMinutes(list.stream()
                    .filter(e -> e.getRespondedAt() != null)
                    .map(e -> Duration.between(e.getCreatedTime(), e.getRespondedAt()))));
            groups.add(g);
        });
        // 没有工位的历史事件不塞「未指定工位」一行：数字会与总数对不上，又说不清是谁
        groups.sort(Comparator.comparing(AndonBoardView.Group::getCalls).reversed());
        return groups;
    }

    /** 批量回填名称：行数少也不要逐行查（看板 30s 刷新一次） */
    private Names loadNames(List<ExceptionEvent> openRows, List<ExceptionEvent> todayRows) {
        Names names = new Names();
        List<ExceptionEvent> all = new ArrayList<>(openRows);
        all.addAll(todayRows);

        List<Long> orderIds = all.stream().map(ExceptionEvent::getWorkOrderId)
                .filter(Objects::nonNull).distinct().toList();
        if (!orderIds.isEmpty()) {
            workOrderMapper.selectBatchIds(orderIds)
                    .forEach(o -> names.orderNos.put(o.getId(), o.getDocNo()));
        }

        List<Long> stationIds = all.stream().map(ExceptionEvent::getStationId)
                .filter(Objects::nonNull).distinct().toList();
        if (!stationIds.isEmpty()) {
            stationMapper.selectBatchIds(stationIds)
                    .forEach(s -> names.stationNames.put(s.getId(), s.getName()));
        }

        List<Long> taskIds = all.stream().map(ExceptionEvent::getOperationTaskId)
                .filter(Objects::nonNull).distinct().toList();
        if (!taskIds.isEmpty()) {
            List<OperationTask> tasks = operationTaskMapper.selectBatchIds(taskIds);
            List<Long> operationIds = tasks.stream().map(OperationTask::getOperationId)
                    .filter(Objects::nonNull).distinct().toList();
            Map<Long, String> opNames = new LinkedHashMap<>();
            if (!operationIds.isEmpty()) {
                operationMapper.selectBatchIds(operationIds)
                        .forEach(o -> opNames.put(o.getId(), o.getName()));
            }
            tasks.forEach(t -> names.operationNames.put(t.getId(), opNames.get(t.getOperationId())));
        }
        return names;
    }

    private static long minutes(LocalDateTime from, LocalDateTime to) {
        if (from == null || to == null) {
            return 0;
        }
        return Math.max(0, Duration.between(from, to).toSeconds() / 60);
    }

    private static BigDecimal averageMinutes(Stream<Duration> durations) {
        List<Duration> list = durations.toList();
        if (list.isEmpty()) {
            return null;
        }
        long totalSeconds = list.stream().mapToLong(Duration::getSeconds).sum();
        return BigDecimal.valueOf(totalSeconds)
                .divide(BigDecimal.valueOf(list.size() * 60L), 1, RoundingMode.HALF_UP);
    }

    private static String truncate(String text) {
        return text.length() <= 1000 ? text : text.substring(0, 997) + "...";
    }

    private static final class Names {
        private final Map<Long, String> orderNos = new LinkedHashMap<>();
        private final Map<Long, String> stationNames = new LinkedHashMap<>();
        private final Map<Long, String> operationNames = new LinkedHashMap<>();
    }
}
