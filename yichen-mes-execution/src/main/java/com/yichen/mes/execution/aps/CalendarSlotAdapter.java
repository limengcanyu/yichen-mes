package com.yichen.mes.execution.aps;

import com.yichen.mes.base.dto.CalendarSpec;
import com.yichen.mes.base.service.CalendarSlotPort;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * {@link CalendarSlotPort} 的实现：直接复用 {@link ApsCalendar#intervalsOf(LocalDate)}，
 * 保证「日历预览」与「排程推进」用的是同一份区间（见接口注释）。
 */
@Component
public class CalendarSlotAdapter implements CalendarSlotPort {

    @Override
    public List<Slot> slots(CalendarSpec spec, LocalDate date) {
        ApsCalendar calendar = CalendarFactory.of(spec);
        return calendar.intervalsOf(date).stream()
                .map(iv -> new Slot(iv.shiftCode(), iv.shiftName(), iv.start(), iv.end()))
                .toList();
    }
}
