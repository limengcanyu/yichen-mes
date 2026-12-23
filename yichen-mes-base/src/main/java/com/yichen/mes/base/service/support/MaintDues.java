package com.yichen.mes.base.service.support;

import com.yichen.mes.base.entity.MaintPlan;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * 保养到期口径（M38）：**唯一公式出处**。
 *
 * <p>下次到期日与三种状态都在这里算，计划列表、到期看板、任务生成三处共用——
 * 一旦各写一份，「看板说该做了、点生成却是下个月」这种自相矛盾就会冒出来（ERP 坑 62 的同类）。
 */
public final class MaintDues {

    public static final String OVERDUE = "OVERDUE";
    public static final String DUE_SOON = "DUE_SOON";
    public static final String OK = "OK";

    private MaintDues() {
    }

    /** 下次到期 = (最近完成日 ?: 生效日) + 周期天数 */
    public static LocalDate nextDue(MaintPlan plan) {
        LocalDate base = plan.getLastDoneDate() != null ? plan.getLastDoneDate() : plan.getStartDate();
        if (base == null) {
            return null;
        }
        return base.plusDays(Math.max(1, plan.getCycleDays() == null ? 1 : plan.getCycleDays()));
    }

    /** 距到期还有多少天（负数=已超期 N 天） */
    public static long remainDays(LocalDate nextDue, LocalDate today) {
        return nextDue == null ? 0 : ChronoUnit.DAYS.between(today, nextDue);
    }

    /** OVERDUE=已超期 / DUE_SOON=进入提前预警窗 / OK */
    public static String dueState(long remainDays, Integer advanceDays) {
        if (remainDays < 0) {
            return OVERDUE;
        }
        int advance = advanceDays == null ? 0 : advanceDays;
        return remainDays <= advance ? DUE_SOON : OK;
    }
}
