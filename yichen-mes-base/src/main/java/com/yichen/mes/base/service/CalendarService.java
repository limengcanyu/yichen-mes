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

    record Resolved(String source, Long calendarId, String calendarCode, CalendarSpec spec) {
    }
}
