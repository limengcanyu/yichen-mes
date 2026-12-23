package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.dto.MaintDueRow;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintPlan;
import com.yichen.mes.base.mapper.MaintPlanMapper;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintPlanService;
import com.yichen.mes.base.service.support.MaintDues;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class MaintPlanServiceImpl extends ServiceImpl<MaintPlanMapper, MaintPlan> implements MaintPlanService {

    private static final String ENABLED = "ENABLED";
    private static final String DISABLED = "DISABLED";
    private static final int DEFAULT_ADVANCE_DAYS = 7;

    private final EquipmentService equipmentService;

    @Override
    public IPage<MaintPlan> page(long pageNum, long pageSize, Long equipmentId, String status, String keyword) {
        IPage<MaintPlan> result = page(new Page<>(pageNum, pageSize), Wrappers.<MaintPlan>lambdaQuery()
                .eq(equipmentId != null, MaintPlan::getEquipmentId, equipmentId)
                .eq(status != null && !status.isBlank(), MaintPlan::getStatus, status)
                .like(keyword != null && !keyword.isBlank(), MaintPlan::getName, keyword == null ? null : keyword.trim())
                .orderByAsc(MaintPlan::getEquipmentId)
                .orderByAsc(MaintPlan::getId));
        fillDisplay(result.getRecords());
        return result;
    }

    @Override
    public MaintPlan createPlan(MaintPlan plan) {
        validate(plan, null);
        plan.setId(null);
        plan.setName(plan.getName().trim());
        if (plan.getStatus() == null) {
            plan.setStatus(ENABLED);
        }
        if (plan.getStartDate() == null) {
            plan.setStartDate(LocalDate.now());
        }
        if (plan.getAutoGenerate() == null) {
            plan.setAutoGenerate(Boolean.FALSE);
        }
        if (plan.getGenerateAheadDays() == null) {
            plan.setGenerateAheadDays(0);
        }
        save(plan);
        // 新增返回也回填展示字段：设备编码/名称、下次到期、剩余天数（坑 58 口径，出口一致）
        fillDisplay(List.of(plan));
        return plan;
    }

    @Override
    public void updatePlan(MaintPlan plan) {
        if (plan.getId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "计划 id 不能为空");
        }
        MaintPlan exist = mustGet(plan.getId());
        validate(plan, exist.getId());
        // 显式 set：remark 传 null 就是清空（updateById 会跳过 null，坑 16/61）；startDate 传 null 不修改（列 NOT NULL）
        lambdaUpdate().eq(MaintPlan::getId, exist.getId())
                .set(MaintPlan::getName, plan.getName().trim())
                .set(MaintPlan::getCycleDays, plan.getCycleDays())
                .set(MaintPlan::getAdvanceDays, plan.getAdvanceDays() == null ? DEFAULT_ADVANCE_DAYS : plan.getAdvanceDays())
                // M42 两列：null = 不修改（页面开关只带一个字段时不要把另一列清掉，坑 16/61）
                .set(MaintPlan::getAutoGenerate, plan.getAutoGenerate() == null ? Boolean.FALSE.equals(exist.getAutoGenerate()) : plan.getAutoGenerate())
                .set(MaintPlan::getGenerateAheadDays, plan.getGenerateAheadDays() == null
                        ? (exist.getGenerateAheadDays() == null ? 0 : exist.getGenerateAheadDays())
                        : plan.getGenerateAheadDays())
                .set(MaintPlan::getStatus, plan.getStatus() == null ? exist.getStatus() : plan.getStatus())
                .set(plan.getStartDate() != null, MaintPlan::getStartDate, plan.getStartDate())
                .set(MaintPlan::getRemark, plan.getRemark())
                .set(MaintPlan::getUpdatedTime, java.time.LocalDateTime.now())
                .update();
    }

    @Override
    public MaintPlan mustGet(Long id) {
        MaintPlan plan = getById(id);
        if (plan == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "保养计划不存在");
        }
        fillDisplay(List.of(plan));
        return plan;
    }

    /** 设备编码/名称 + 到期口径统一回填：列表、详情共用，避免「列表有下次到期、详情没有」 */
    private void fillDisplay(List<MaintPlan> plans) {
        if (plans == null || plans.isEmpty()) {
            return;
        }
        Map<Long, Equipment> equipments = equipmentService
                .listByIds(plans.stream().map(MaintPlan::getEquipmentId).distinct().toList())
                .stream().collect(Collectors.toMap(Equipment::getId, Function.identity()));
        LocalDate today = LocalDate.now();
        for (MaintPlan plan : plans) {
            Equipment eq = equipments.get(plan.getEquipmentId());
            if (eq != null) {
                plan.setEquipmentCode(eq.getCode());
                plan.setEquipmentName(eq.getName());
            }
            LocalDate next = MaintDues.nextDue(plan);
            long remain = MaintDues.remainDays(next, today);
            plan.setNextDueDate(next);
            plan.setRemainDays(remain);
            plan.setDueState(MaintDues.dueState(remain, plan.getAdvanceDays()));
        }
    }

    @Override
    public List<MaintDueRow> dueView(String only) {
        List<MaintPlan> plans = list(Wrappers.<MaintPlan>lambdaQuery()
                .eq(MaintPlan::getStatus, ENABLED)
                .orderByAsc(MaintPlan::getId));
        if (plans.isEmpty()) {
            return List.of();
        }
        Map<Long, Equipment> equipments = equipmentService
                .listByIds(plans.stream().map(MaintPlan::getEquipmentId).distinct().toList())
                .stream().collect(Collectors.toMap(Equipment::getId, Function.identity()));

        LocalDate today = LocalDate.now();
        List<MaintDueRow> rows = new ArrayList<>();
        for (MaintPlan plan : plans) {
            Equipment eq = equipments.get(plan.getEquipmentId());
            if (eq == null) {
                // 设备已逻辑删除：计划保留可查，但不进到期看板（对一台不存在的设备天天提示超期没有意义）
                continue;
            }
            LocalDate next = MaintDues.nextDue(plan);
            long remain = MaintDues.remainDays(next, today);
            String state = MaintDues.dueState(remain, plan.getAdvanceDays());
            if (only != null && !only.isBlank() && !only.equalsIgnoreCase(state)) {
                continue;
            }
            rows.add(new MaintDueRow(plan.getId(), eq.getId(), eq.getCode(), eq.getName(), plan.getName(),
                    plan.getCycleDays(), plan.getAdvanceDays(), plan.getStartDate(), plan.getLastDoneDate(),
                    next, remain, state));
        }
        rows.sort(Comparator.comparingLong(MaintDueRow::remainDays));
        return rows;
    }

    /** 校验：设备存在、周期/提前天数在合法区间、同设备不允许同名计划 */
    private void validate(MaintPlan plan, Long selfId) {
        if (plan.getEquipmentId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择设备");
        }
        if (equipmentService.getById(plan.getEquipmentId()) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "设备不存在或已删除");
        }
        if (plan.getName() == null || plan.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "计划名称不能为空");
        }
        if (plan.getCycleDays() == null || plan.getCycleDays() < 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "保养周期必须大于 0 天");
        }
        int advance = plan.getAdvanceDays() == null ? DEFAULT_ADVANCE_DAYS : plan.getAdvanceDays();
        if (advance < 0 || advance > plan.getCycleDays()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "提前天数不能小于 0 或大于周期天数");
        }
        int ahead = plan.getGenerateAheadDays() == null ? 0 : plan.getGenerateAheadDays();
        if (ahead < 0 || ahead > plan.getCycleDays()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "提前生成天数不能小于 0 或大于周期天数");
        }
        if (plan.getStatus() != null && !ENABLED.equals(plan.getStatus()) && !DISABLED.equals(plan.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "计划状态只能为 ENABLED 或 DISABLED");
        }
        long sameName = count(Wrappers.<MaintPlan>lambdaQuery()
                .eq(MaintPlan::getEquipmentId, plan.getEquipmentId())
                .eq(MaintPlan::getName, plan.getName().trim())
                .ne(selfId != null, MaintPlan::getId, selfId));
        if (sameName > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该设备已有同名保养计划，请换个名称");
        }
    }
}
