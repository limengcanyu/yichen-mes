package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.dto.MaintGenerateResult;
import com.yichen.mes.base.entity.MaintPlan;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.mapper.MaintPlanMapper;
import com.yichen.mes.base.service.MaintPlanAutoService;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.base.service.support.MaintDues;
import com.yichen.mes.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * M42 到期自动生成任务。
 *
 * <p>三条不可让渡的规矩：
 * <ol>
 *   <li><b>到期口径只有一个出处</b>：{@link MaintDues#nextDue}。这里只做「是否进入窗口」判定，绝不自己算日期；</li>
 *   <li><b>建单只调 {@code MaintTaskService.generateFromPlan}</b>：单条生成已经有「在途去重 + 唯一索引兜底 + reused 标记」，
 *       批量入口再写一套 insert，迟早出现「按钮不重复、定时任务重复」；</li>
 *   <li><b>单条失败不阻断其他条</b>：收进 {@code failures} 一起返回（部分成功是一等结局）。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaintPlanAutoServiceImpl extends ServiceImpl<MaintPlanMapper, MaintPlan> implements MaintPlanAutoService {

    private static final String ENABLED = "ENABLED";

    private final MaintTaskService taskService;

    @Override
    public MaintGenerateResult generateDue(LocalDate today) {
        // 扫全部计划（不只用 auto_generate 过滤）：noAuto 这个计数才有意义——
        // 用户问「为什么这台到期了没开单」，答案往往就是「它没开自动生成」，页面要能直接回答。
        List<MaintPlan> plans = list(Wrappers.<MaintPlan>lambdaQuery().orderByAsc(MaintPlan::getId));
        int scanned = 0;
        int generated = 0;
        int reused = 0;
        int notDue = 0;
        int disabled = 0;
        int noAuto = 0;
        List<MaintGenerateResult.Failure> failures = new ArrayList<>();

        for (MaintPlan plan : plans) {
            scanned++;
            if (!ENABLED.equals(plan.getStatus())) {
                // 停用是正常状态，不是失败：计划暂时不做保养，不该在失败清单里刷屏
                disabled++;
                continue;
            }
            if (!Boolean.TRUE.equals(plan.getAutoGenerate())) {
                noAuto++;
                continue;
            }
            LocalDate due = MaintDues.nextDue(plan);
            if (due == null) {
                // 脏数据（无生效日）必须显式暴露：静默计入 notDue 会让这条计划永远不被发现
                failures.add(new MaintGenerateResult.Failure(plan.getId(), plan.getName(), "计划缺少生效日，无法推算到期日"));
                continue;
            }
            int ahead = plan.getGenerateAheadDays() == null ? 0 : plan.getGenerateAheadDays();
            if (due.minusDays(ahead).isAfter(today)) {
                notDue++;
                continue;
            }
            try {
                MaintTask task = taskService.generateFromPlan(plan.getId());
                if (Boolean.TRUE.equals(task.getReused())) {
                    reused++;
                } else {
                    generated++;
                }
            } catch (BusinessException e) {
                failures.add(new MaintGenerateResult.Failure(plan.getId(), plan.getName(), e.getMessage()));
            } catch (RuntimeException e) {
                log.warn("自动生成保养任务异常 plan={}：{}", plan.getId(), e.getMessage());
                failures.add(new MaintGenerateResult.Failure(plan.getId(), plan.getName(), "生成失败：" + e.getMessage()));
            }
        }
        return new MaintGenerateResult(today, scanned, generated, reused, notDue, disabled, noAuto, failures);
    }
}
