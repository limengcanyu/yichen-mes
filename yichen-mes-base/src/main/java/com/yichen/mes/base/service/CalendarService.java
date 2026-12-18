package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.Calendar;

public interface CalendarService extends IService<Calendar> {

    /** 保存并保证默认日历互斥（isDefault=true 时把其它日历的默认位清掉） */
    Calendar saveCalendar(Calendar calendar);

    /** 默认日历，没有则返回 null（调用方用内置兜底） */
    Calendar defaultCalendar();

    /** 校验 work_days / day_start / day_minutes 的格式 */
    void validate(Calendar calendar);
}
