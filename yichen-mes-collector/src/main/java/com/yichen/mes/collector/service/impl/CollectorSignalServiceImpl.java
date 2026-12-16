package com.yichen.mes.collector.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.collector.dto.SignalBatchRequest;
import com.yichen.mes.collector.dto.SignalItem;
import com.yichen.mes.collector.dto.SignalResult;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.entity.DevCounter;
import com.yichen.mes.collector.entity.DevSignal;
import com.yichen.mes.collector.mapper.CollectorDeviceMapper;
import com.yichen.mes.collector.mapper.DevCounterMapper;
import com.yichen.mes.collector.mapper.DevSignalMapper;
import com.yichen.mes.collector.service.CollectorFlushService;
import com.yichen.mes.collector.service.CollectorSignalService;
import com.yichen.mes.collector.service.StateSpanService;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.service.OperationTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 信号处理主流程：
 * 1) 原始信号先落 dev_signal（幂等键 device+signalId），重推返回 DUPLICATE；
 * 2) COUNT/SCRAP 按设备的 equipment_id / station_id 找 IN_PROGRESS 任务（seq 升序第一条），
 *    累加 dev_counter；达到 batch_size 或首信号超 flush_seconds 立即冲账；
 * 3) STATE 更新 base_equipment.status，DOWN 自动开停机异常、RUNNING/IDLE 自动关。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectorSignalServiceImpl implements CollectorSignalService {

    private static final Set<String> STATES = Set.of("RUNNING", "IDLE", "DOWN");

    private final DevSignalMapper signalMapper;
    private final DevCounterMapper counterMapper;
    private final CollectorDeviceMapper deviceMapper;
    private final OperationTaskService operationTaskService;
    private final ExceptionEventService exceptionEventService;
    private final EquipmentService equipmentService;
    private final CollectorFlushService flushService;
    private final StateSpanService stateSpanService;

    @Override
    public List<SignalResult> ingest(CollectorDevice device, SignalBatchRequest request) {
        List<SignalResult> results = new ArrayList<>();
        if (request == null || request.getSignals() == null || request.getSignals().isEmpty()) {
            return results;
        }
        for (SignalItem item : request.getSignals()) {
            results.add(handleOne(device, item));
        }
        touchDevice(device);
        return results;
    }

    private SignalResult handleOne(CollectorDevice device, SignalItem item) {
        if (item == null || item.getSignalId() == null || item.getSignalId().isBlank()) {
            return new SignalResult(item == null ? null : item.getSignalId(), "REJECTED", "signalId 不能为空");
        }
        String type = item.getSignalType() == null ? "" : item.getSignalType().toUpperCase();
        if (!type.equals("COUNT") && !type.equals("SCRAP") && !type.equals("STATE")) {
            return new SignalResult(item.getSignalId(), "REJECTED", "signalType 只能是 COUNT/SCRAP/STATE");
        }
        if (type.equals("STATE") && (item.getState() == null || !STATES.contains(item.getState().toUpperCase()))) {
            return new SignalResult(item.getSignalId(), "REJECTED", "state 只能是 RUNNING/IDLE/DOWN");
        }

        DevSignal signal = new DevSignal();
        signal.setDeviceId(device.getId());
        signal.setAppKey(device.getAppKey());
        signal.setSignalId(item.getSignalId());
        signal.setSignalType(type);
        signal.setQty(item.getQty());
        signal.setState(item.getState() == null ? null : item.getState().toUpperCase());
        signal.setOccurredAt(item.getOccurredAt() == null ? LocalDateTime.now() : item.getOccurredAt());
        signal.setStatus("RECEIVED");
        signal.setProcessStatus("QUEUED");
        try {
            signalMapper.insert(signal);
        } catch (DuplicateKeyException e) {
            return new SignalResult(item.getSignalId(), "DUPLICATE", "信号已接收过");
        }

        if (type.equals("STATE")) {
            return handleState(device, signal);
        }
        return handleCount(device, signal);
    }

    /** 计数/报废：聚合成桶，够批量或够久就冲账 */
    private SignalResult handleCount(CollectorDevice device, DevSignal signal) {
        OperationTask task = matchTask(device);
        if (task == null) {
            updateSignal(signal, "UNMATCHED", "没有运行中的工序任务");
            return new SignalResult(signal.getSignalId(), "UNMATCHED", "没有运行中的工序任务");
        }
        signal.setTaskId(task.getId());
        BigDecimal qty = signal.getQty() == null ? BigDecimal.ONE : signal.getQty();
        if (qty.signum() <= 0) {
            updateSignal(signal, "REJECTED", "qty 必须大于 0");
            return new SignalResult(signal.getSignalId(), "REJECTED", "qty 必须大于 0");
        }

        DevCounter counter = loadOrCreateCounter(task.getId(), device.getId());
        LocalDateTime now = LocalDateTime.now();
        if (counter.getFirstSignalTime() == null) {
            counter.setFirstSignalTime(now);
        }
        if ("SCRAP".equals(signal.getSignalType())) {
            counter.setPendingScrap(nz(counter.getPendingScrap()).add(qty));
        } else {
            counter.setPendingQualified(nz(counter.getPendingQualified()).add(qty));
        }
        counterMapper.updateById(counter);
        updateSignal(signal, "QUEUED", "已计入待报桶");

        BigDecimal total = nz(counter.getPendingQualified()).add(nz(counter.getPendingScrap()));
        int batchSize = device.getBatchSize() == null ? 10 : device.getBatchSize();
        int flushSeconds = device.getFlushSeconds() == null ? 60 : device.getFlushSeconds();
        boolean reachedBatch = total.compareTo(BigDecimal.valueOf(batchSize)) >= 0;
        boolean timedOut = counter.getFirstSignalTime() != null
                && Duration.between(counter.getFirstSignalTime(), now).getSeconds() >= flushSeconds;
        if (reachedBatch || timedOut) {
            CollectorFlushService.FlushOutcome outcome = flushService.flush(counter.getId(), signal.getId());
            return new SignalResult(signal.getSignalId(), "QUEUED",
                    "已计入待报桶；" + outcome.status() + "：" + outcome.message());
        }
        return new SignalResult(signal.getSignalId(), "QUEUED", "已计入待报桶");
    }

    /** 设备状态：更新设备状态，DOWN 开停机异常、恢复关闭最近未关闭停机 */
    private SignalResult handleState(CollectorDevice device, DevSignal signal) {
        String state = signal.getState();
        Equipment equipment = equipmentService.getById(device.getEquipmentId());
        if (equipment == null) {
            updateSignal(signal, "UNMATCHED", "绑定设备不存在");
            return new SignalResult(signal.getSignalId(), "UNMATCHED", "绑定设备不存在");
        }
        equipment.setStatus(state);
        equipmentService.updateById(equipment);
        signal.setTaskId(null);
        // 状态区间：设备 OEE 的时间底座（同状态不新开区间，状态变化才切分）
        stateSpanService.apply(equipment.getId(), state, signal.getOccurredAt());

        OperationTask task = matchTask(device);
        if ("DOWN".equals(state)) {
            if (task != null && !hasOpenDowntime(equipment.getId())) {
                ExceptionEvent event = new ExceptionEvent();
                event.setWorkOrderId(task.getWorkOrderId());
                event.setOperationTaskId(task.getId());
                event.setEquipmentId(equipment.getId());
                event.setType("DOWNTIME");
                event.setDescription("设备 " + equipment.getCode() + " 采集上报停机");
                exceptionEventService.open(event);
            }
            updateSignal(signal, "APPLIED", "设备停机");
            return new SignalResult(signal.getSignalId(), "APPLIED", "设备停机");
        }
        closeOpenDowntime(equipment.getId());
        updateSignal(signal, "APPLIED", "设备状态 " + state);
        return new SignalResult(signal.getSignalId(), "APPLIED", "设备状态 " + state);
    }

    /** 匹配运行中的任务：设备优先，其次工位，多台/多任务按工序顺序取第一条 */
    private OperationTask matchTask(CollectorDevice device) {
        List<OperationTask> tasks = operationTaskService.list(Wrappers.<OperationTask>lambdaQuery()
                .eq(OperationTask::getEquipmentId, device.getEquipmentId())
                .eq(OperationTask::getStatus, "IN_PROGRESS")
                .orderByAsc(OperationTask::getSeq));
        if (tasks.isEmpty() && device.getStationId() != null) {
            tasks = operationTaskService.list(Wrappers.<OperationTask>lambdaQuery()
                    .eq(OperationTask::getStationId, device.getStationId())
                    .eq(OperationTask::getStatus, "IN_PROGRESS")
                    .orderByAsc(OperationTask::getSeq));
        }
        return tasks.isEmpty() ? null : tasks.get(0);
    }

    private DevCounter loadOrCreateCounter(Long taskId, Long deviceId) {
        DevCounter counter = counterMapper.selectOne(Wrappers.<DevCounter>lambdaQuery()
                .eq(DevCounter::getTaskId, taskId)
                .last("limit 1"));
        if (counter != null) {
            return counter;
        }
        counter = new DevCounter();
        counter.setTaskId(taskId);
        counter.setDeviceId(deviceId);
        counter.setPendingQualified(BigDecimal.ZERO);
        counter.setPendingScrap(BigDecimal.ZERO);
        counter.setFailCount(0);
        counter.setStatus("OPEN");
        counterMapper.insert(counter);
        return counter;
    }

    private boolean hasOpenDowntime(Long equipmentId) {
        return exceptionEventService.count(Wrappers.<ExceptionEvent>lambdaQuery()
                .eq(ExceptionEvent::getEquipmentId, equipmentId)
                .eq(ExceptionEvent::getType, "DOWNTIME")
                .in(ExceptionEvent::getStatus, List.of("OPEN", "PROCESSING"))) > 0;
    }

    private void closeOpenDowntime(Long equipmentId) {
        ExceptionEvent event = exceptionEventService.getOne(Wrappers.<ExceptionEvent>lambdaQuery()
                .eq(ExceptionEvent::getEquipmentId, equipmentId)
                .eq(ExceptionEvent::getType, "DOWNTIME")
                .in(ExceptionEvent::getStatus, List.of("OPEN", "PROCESSING"))
                .orderByDesc(ExceptionEvent::getId)
                .last("limit 1"), false);
        if (event == null) {
            return;
        }
        if ("OPEN".equals(event.getStatus())) {
            exceptionEventService.process(event.getId());
        }
        exceptionEventService.close(event.getId(), "设备恢复（采集上报）");
    }

    private void updateSignal(DevSignal signal, String status, String msg) {
        signal.setProcessStatus(status);
        signal.setProcessMsg(msg);
        signalMapper.updateById(signal);
    }

    private void touchDevice(CollectorDevice device) {
        CollectorDevice patch = new CollectorDevice();
        patch.setId(device.getId());
        patch.setLastSignalTime(LocalDateTime.now());
        deviceMapper.updateById(patch);
    }

    private BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
