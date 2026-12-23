package com.yichen.mes.admin.job;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.yichen.mes.base.dto.MaintGenerateResult;
import com.yichen.mes.base.mapper.MaintPlanMapper;
import com.yichen.mes.base.service.MaintPlanAutoService;
import com.yichen.mes.framework.config.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * M42 保养计划到期自动生成任务（时间基调度）。
 *
 * <p>为什么放在 {@code yichen-mes-admin}：{@code base} 模块不依赖 framework，拿不到 {@link TenantContext}；
 * 定时任务必须能切租户，只能落在能看见 framework 的启动模块（与 M41 之前定的分层一致）。
 *
 * <p>与页面「立即按计划生成」共用 {@link MaintPlanAutoService#generateDue}，不写第二套判定——
 * 两套判定的漂移是必然的，只是时间问题。
 *
 * <p>开关：{@code yichen.mes.base.maint-generate-enabled=false} 可关；
 * cron：{@code yichen.mes.base.maint-generate-cron}，默认每天 02:10（避开 0 点的备份/结转窗口）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "yichen.mes.base", name = "maint-generate-enabled", matchIfMissing = true)
public class MaintGenerateJob {

    private final MaintPlanAutoService autoService;
    private final MaintPlanMapper planMapper;

    @Scheduled(cron = "${yichen.mes.base.maint-generate-cron:0 10 2 * * ?}")
    public void run() {
        LocalDate today = LocalDate.now();
        List<Long> tenants = tenantsWithAutoGenerate();
        if (tenants.isEmpty()) {
            log.debug("保养自动生成：没有开启自动生成的计划，跳过");
            return;
        }
        int totalGenerated = 0;
        int totalReused = 0;
        int totalFailed = 0;
        for (Long tenantId : tenants) {
            TenantContext.setTenantId(tenantId);
            try {
                MaintGenerateResult r = autoService.generateDue(today);
                totalGenerated += r.generated();
                totalReused += r.reused();
                totalFailed += r.failures().size();
                if (r.generated() > 0 || !r.failures().isEmpty()) {
                    log.info("保养自动生成 tenant={} today={} 扫描{} 新开{} 复用{} 未到期{} 停用{} 未开启{} 失败{}",
                            tenantId, today, r.scanned(), r.generated(), r.reused(),
                            r.notDue(), r.disabled(), r.noAuto(), r.failures().size());
                    r.failures().forEach(f -> log.warn("保养自动生成失败 tenant={} plan={}({})：{}",
                            tenantId, f.planId(), f.planName(), f.reason()));
                }
            } catch (Exception e) {
                // 单个租户炸掉不能拖垮其他租户：一个租户的脏数据不该让全平台的保养计划都不开单
                totalFailed++;
                log.error("保养自动生成 tenant={} 整体异常：{}", tenantId, e.getMessage(), e);
            } finally {
                // 必须清：定时任务线程是复用的，漏清会让下一个租户/下一次调度读到上一个租户
                TenantContext.clear();
            }
        }
        log.info("保养自动生成完成 today={} 租户{} 新开{} 复用{} 失败{}",
                today, tenants.size(), totalGenerated, totalReused, totalFailed);
    }

    /** 跨租户扫「有开启自动生成的计划」的租户；用完立刻清忽略策略，避免影响同线程后续查询 */
    private List<Long> tenantsWithAutoGenerate() {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            return planMapper.selectTenantsWithAutoGenerate();
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }
}
