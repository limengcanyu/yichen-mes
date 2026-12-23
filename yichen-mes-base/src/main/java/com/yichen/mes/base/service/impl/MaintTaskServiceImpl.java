package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.dto.MaintTaskSpareCost;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintPlan;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.mapper.MaintTaskMapper;
import com.yichen.mes.base.mapper.SpareIssueLineMapper;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.EquipmentStatePort;
import com.yichen.mes.base.service.MaintPlanService;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.base.service.support.MaintDues;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class MaintTaskServiceImpl extends ServiceImpl<MaintTaskMapper, MaintTask> implements MaintTaskService {

    private static final String OPEN = "OPEN";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String DONE = "DONE";
    private static final String CANCELED = "CANCELED";

    private static final String MAINTENANCE = "MAINTENANCE";
    private static final String DEFAULT_RESTORE_STATE = "RUNNING";

    private static final String PREVENTIVE = "PREVENTIVE";
    private static final String CORRECTIVE = "CORRECTIVE";

    /** 区间来源：保养任务（采集是 SIGNAL） */
    private static final String SOURCE_MAINT = "MAINT";
    /** 计划保养原因码：dev_stop_reason.PM.planned=TRUE → OEE 算计划停机 */
    private static final String REASON_PM = "PM";

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final MaintPlanService planService;
    private final EquipmentService equipmentService;

    /**
     * 写设备区间在 collector；base 拿不到实现时（只跑 base 的单测）照样能建单能完成，只是不落区间。
     * 用 ObjectProvider 而不是直接注入，避免 base 反向依赖 collector（与 CalendarSlotPort 同款）。
     */
    private final ObjectProvider<EquipmentStatePort> statePortProvider;

    /** 备件成本聚合（M40）：只读派生，不落列；用 mapper 而非 SpareIssueService，避免与服务层互为依赖 */
    private final SpareIssueLineMapper spareIssueLineMapper;

    @Override
    public IPage<MaintTask> page(long pageNum, long pageSize, String status, Long equipmentId, String taskType) {
        IPage<MaintTask> result = page(new Page<>(pageNum, pageSize), Wrappers.<MaintTask>lambdaQuery()
                .eq(status != null && !status.isBlank(), MaintTask::getStatus, status)
                .eq(equipmentId != null, MaintTask::getEquipmentId, equipmentId)
                .eq(taskType != null && !taskType.isBlank(), MaintTask::getTaskType, taskType)
                .orderByDesc(MaintTask::getCreatedTime)
                .orderByDesc(MaintTask::getId));
        fillEquipments(result.getRecords());
        fillSpareCosts(result.getRecords());
        return result;
    }

    @Override
    public MaintTask detail(Long id) {
        MaintTask task = mustGet(id);
        fillEquipments(List.of(task));
        fillSpareCosts(List.of(task));
        return task;
    }

    @Override
    public MaintTask createManual(MaintTask task) {
        if (task.getEquipmentId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择设备");
        }
        Equipment equipment = equipmentService.getById(task.getEquipmentId());
        if (equipment == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "设备不存在或已删除");
        }
        if (task.getTitle() == null || task.getTitle().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "任务标题不能为空");
        }
        String taskType = task.getTaskType() == null || task.getTaskType().isBlank() ? CORRECTIVE : task.getTaskType();
        if (!PREVENTIVE.equals(taskType) && !CORRECTIVE.equals(taskType)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "任务类型只能为 PREVENTIVE 或 CORRECTIVE");
        }

        task.setId(null);
        task.setDocNo(nextDocNo());
        task.setStatus(OPEN);
        task.setPlanId(null);      // 手工建 = 临时维修，不影响任何计划
        task.setPlanName(null);
        task.setDueDate(null);     // 没有「哪一次到期」的概念
        task.setTaskType(taskType);
        task.setTitle(task.getTitle().trim());
        task.setPlanDate(task.getPlanDate() == null ? LocalDate.now() : task.getPlanDate());
        task.setPrevState(null);
        task.setStartedAt(null);
        task.setFinishedAt(null);
        task.setResult(null);
        save(task);
        fillEquipments(List.of(task));
        return task;
    }

    @Override
    public MaintTask generateFromPlan(Long planId) {
        MaintPlan plan = planService.mustGet(planId);
        if (!"ENABLED".equals(plan.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "保养计划已停用，请先启用再生成任务");
        }
        Equipment equipment = equipmentService.getById(plan.getEquipmentId());
        if (equipment == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "设备不存在或已删除");
        }
        LocalDate due = MaintDues.nextDue(plan);

        MaintTask inFlight = findInFlight(plan.getId(), due);
        if (inFlight != null) {
            return markReused(inFlight);
        }

        MaintTask task = new MaintTask();
        task.setDocNo(nextDocNo());
        task.setStatus(OPEN);
        task.setPlanId(plan.getId());
        task.setPlanName(plan.getName());
        task.setEquipmentId(plan.getEquipmentId());
        task.setTitle(plan.getName());
        task.setTaskType(PREVENTIVE);
        task.setDueDate(due);
        task.setPlanDate(LocalDate.now());
        try {
            save(task);
        } catch (DuplicateKeyException e) {
            // 并发兜底：uk_maint_task_open 只允许一条在途（部分唯一索引），撞了就把既有那张返回
            MaintTask other = findInFlight(plan.getId(), due);
            if (other == null) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, "生成保养任务失败，请重试");
            }
            return markReused(other);
        }
        fillEquipments(List.of(task));
        return task;
    }

    @Override
    public void start(Long id) {
        MaintTask task = mustGet(id);
        if (!OPEN.equals(task.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "只有待执行的任务可以开工（当前：" + label(task.getStatus()) + "）");
        }
        LocalDateTime now = LocalDateTime.now();
        Equipment equipment = equipmentService.getById(task.getEquipmentId());

        // 快照开工前状态，完成时只还原这一种（不覆盖期间的人工改动，见设计 D5）
        task.setPrevState(equipment == null ? null : equipment.getStatus());
        task.setStatus(IN_PROGRESS);
        task.setStartedAt(now);
        requireUpdated(baseMapper.updateById(task), "任务已被他人处理，请刷新后重试");

        if (equipment != null) {
            applyEquipmentState(equipment.getId(), MAINTENANCE, now, SOURCE_MAINT, REASON_PM);
        }
    }

    @Override
    public void finish(Long id, String result) {
        MaintTask task = mustGet(id);
        if (!IN_PROGRESS.equals(task.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "只有进行中的任务可以完成（当前：" + label(task.getStatus()) + "）");
        }
        if (result == null || result.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请填写完成说明（做了什么/中止原因）");
        }
        LocalDateTime now = LocalDateTime.now();
        Equipment equipment = equipmentService.getById(task.getEquipmentId());
        // 只在设备「仍是我开工时置的 MAINTENANCE」时还原，期间被改成 DOWN/其它状态就不动（不掩盖故障）
        boolean restore = equipment != null && MAINTENANCE.equals(equipment.getStatus());
        String back = task.getPrevState() == null ? DEFAULT_RESTORE_STATE : task.getPrevState();

        task.setStatus(DONE);
        task.setFinishedAt(now);
        task.setResult(result.trim());
        requireUpdated(baseMapper.updateById(task), "任务已被他人处理，请刷新后重试");

        if (restore) {
            applyEquipmentState(equipment.getId(), back, now, SOURCE_MAINT, null);
        }
        if (task.getPlanId() != null) {
            // 来自计划才回写；临时维修不动任何计划
            planService.lambdaUpdate().eq(MaintPlan::getId, task.getPlanId())
                    .set(MaintPlan::getLastDoneDate, now.toLocalDate())
                    .set(MaintPlan::getUpdatedTime, now)
                    .update();
        }
    }

    @Override
    public void cancel(Long id) {
        MaintTask task = mustGet(id);
        if (!OPEN.equals(task.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "只有待执行的任务可以取消；已开工的任务请用「完成」并写明中止原因（当前：" + label(task.getStatus()) + "）");
        }
        task.setStatus(CANCELED);
        requireUpdated(baseMapper.updateById(task), "任务已被他人处理，请刷新后重试");
    }

    /** 设备台账状态 + 状态区间两处同批写：前者给人看，后者给 OEE 算时间；只用 lambdaUpdate，不走全量更新（坑 126） */
    private void applyEquipmentState(Long equipmentId, String state, LocalDateTime at, String source, String reasonCode) {
        equipmentService.lambdaUpdate().eq(Equipment::getId, equipmentId)
                .set(Equipment::getStatus, state)
                .set(Equipment::getUpdatedTime, at)
                .update();
        EquipmentStatePort port = statePortProvider.getIfAvailable();
        if (port == null) {
            log.warn("设备状态区间端口不可用（缺 collector 实现），本次状态 {} 只写设备台账，未落 dev_state_span", state);
            return;
        }
        port.applyState(equipmentId, state, at, source, reasonCode);
    }

    private MaintTask mustGet(Long id) {
        MaintTask task = getById(id);
        if (task == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "保养任务不存在");
        }
        return task;
    }

    private MaintTask findInFlight(Long planId, LocalDate dueDate) {
        return getOne(Wrappers.<MaintTask>lambdaQuery()
                .eq(MaintTask::getPlanId, planId)
                .eq(MaintTask::getDueDate, dueDate)
                .in(MaintTask::getStatus, OPEN, IN_PROGRESS)
                .last("limit 1"), false);
    }

    private MaintTask markReused(MaintTask task) {
        task.setReused(true);
        fillEquipments(List.of(task));
        return task;
    }

    /** 并发兜底：updateById 更新 0 行不会抛异常（坑 52），必须自己检查 */
    private void requireUpdated(int rows, String message) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, message);
        }
    }

    /** 列表/详情的展示字段统一在这里回填，避免「列表有设备名、详情没有」（ERP 坑 58） */
    private void fillEquipments(List<MaintTask> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        Map<Long, Equipment> equipments = equipmentService
                .listByIds(tasks.stream().map(MaintTask::getEquipmentId).filter(java.util.Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(Equipment::getId, Function.identity()));
        for (MaintTask task : tasks) {
            Equipment equipment = equipments.get(task.getEquipmentId());
            if (equipment != null) {
                task.setEquipmentCode(equipment.getCode());
                task.setEquipmentName(equipment.getName());
            }
        }
    }

    /**
     * 备件成本：按任务汇总**已出库**备件行金额（M40）。
     *
     * <p>page 与 detail 两处出口都要调（坑 58）；草稿单不算成本，否则「意向」会变成账。
     */
    private void fillSpareCosts(List<MaintTask> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        List<Long> ids = tasks.stream().map(MaintTask::getId).filter(java.util.Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, BigDecimal> costs = spareIssueLineMapper.sumCostByTaskIds(ids).stream()
                .collect(Collectors.toMap(MaintTaskSpareCost::taskId, MaintTaskSpareCost::amount));
        for (MaintTask task : tasks) {
            task.setSpareCost(costs.get(task.getId()));
        }
    }

    /** 单号：MT + yyyyMMdd + 4 位当日序号（并发重号风险一期可接受，与 WO/MR 同一约定） */
    /**
     * 单号 = MT + yyyyMMdd + 4 位；序号取「当天已用最大值 + 1」且<b>含已逻辑删除的行</b>。
     *
     * <p>用 count 会让「删掉当天最后一张」后序号回退、撞唯一索引（AGENTS 坑 17），M39 同批改掉。
     */
    private String nextDocNo() {
        String head = "MT" + LocalDate.now().format(DATE);
        return head + String.format("%04d", baseMapper.maxSeqIncludingDeleted(head) + 1);
    }

    private String label(String status) {
        return switch (status == null ? "" : status) {
            case OPEN -> "待执行";
            case IN_PROGRESS -> "进行中";
            case DONE -> "已完成";
            case CANCELED -> "已取消";
            default -> status;
        };
    }
}
