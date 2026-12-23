package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.dto.CalendarPreview;
import com.yichen.mes.base.dto.CalendarSpec;
import com.yichen.mes.base.dto.ExceptionRequest;
import com.yichen.mes.base.dto.ExceptionView;
import com.yichen.mes.base.dto.ShiftRequest;
import com.yichen.mes.base.dto.ShiftView;
import com.yichen.mes.base.entity.Calendar;

import java.time.LocalDate;
import java.util.List;

public interface CalendarService extends IService<Calendar> {

    /** 保存并保证默认日历互斥（isDefault=true 时把其它日历的默认位清掉） */
    Calendar saveCalendar(Calendar calendar);

    /** 默认日历，没有则返回 null（调用方用内置兜底） */
    Calendar defaultCalendar();

    /** 校验 work_days / day_start / day_minutes 的格式 */
    void validate(Calendar calendar);

    /** 删日历并清掉其班次与例外 */
    void deleteCalendar(Long calendarId);

    // ---------------------------------------------------------------- 班次（M36-A）

    List<ShiftView> shifts(Long calendarId);

    /** 全量替换：先逻辑删后插，返回保存后的列表 */
    List<ShiftView> saveShifts(Long calendarId, List<ShiftRequest> requests);

    // ---------------------------------------------------------------- 例外（M36-A）

    List<ExceptionView> exceptions(Long calendarId, LocalDate from, LocalDate to);

    ExceptionView saveException(Long calendarId, ExceptionRequest request);

    void removeException(Long calendarId, LocalDate date);

    // ---------------------------------------------------------------- 预览 / 解析

    /** 从 from 起 N 天的真实班次区间（用户核对多班次配置的唯一手段） */
    CalendarPreview preview(Long calendarId, LocalDate from, int days);

    /** 日历的纯数据快照；calendarId 为空或查不到时返回 null */
    CalendarSpec spec(Long calendarId);

    /**
     * 工位时间源解析链：工位绑定日历 → 默认日历 → 内置兜底。
     *
     * <p>返回值里的 {@code source} 会随排程响应透出（「本次排程使用：CAL-2SHIFT（工位绑定）」），
     * 否则日历配错时用户只能看到一堆奇怪的时间而不知道用的是哪本日历。
     */
    Resolved resolveForStation(Long stationId);

    /**
     * 设备时间源解析链（M36-B）：设备绑定日历 → 默认日历 → 内置兜底。
     *
     * <p>与工位那条链**语义不要混**：工位日历决定「工序排到哪台工位、什么时候能干」，
     * 设备日历决定「这台设备报表上什么时候该转」。两者各管一段，不合并成一个字段。
     */
    Resolved resolveForEquipment(Long equipmentId);

    /**
     * 从解析结果取可用的 spec：{@link Resolved#spec()} 为空（一个日历都没有）时返回内置兜底 spec。
     *
     * <p>兜底单班（周一至周五 08:00 起 480 分钟）必须只有一处定义，否则报表侧再造一份就是两套口径。
     * 不动 {@code resolveForStation} 的既有语义（那里 spec 为 null 表示「无日历」）。
     */
    CalendarSpec specOf(Resolved resolved);

    /**
     * 批量取日历快照（报表一次查多台设备的日历，避免逐台 N 次五连查）。
     *
     * @return calendarId → spec；不存在或已删除的 id 不出现在结果里
     */
    java.util.Map<Long, CalendarSpec> specs(java.util.Collection<Long> calendarIds);

    /** 内置兜底日历的 spec（= ApsCalendar.fallback() 的参数，测试里对齐一次） */
    static CalendarSpec fallbackSpec() {
        return new CalendarSpec("FALLBACK", "内置兜底（周一至周五 08:00 起 480 分钟）",
                "1111100", "08:00", 480, java.util.List.of(), java.util.Map.of());
    }

    record Resolved(String source, Long calendarId, String calendarCode, CalendarSpec spec) {
    }
}
