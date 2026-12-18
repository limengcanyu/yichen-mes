package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.mapper.CalendarMapper;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

@Service
public class CalendarServiceImpl extends ServiceImpl<CalendarMapper, Calendar> implements CalendarService {

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Calendar saveCalendar(Calendar calendar) {
        validate(calendar);
        if (calendar.getId() == null) {
            if (calendar.getStatus() == null) {
                calendar.setStatus("ENABLED");
            }
            save(calendar);
        } else {
            updateById(calendar);
            if (Boolean.TRUE.equals(calendar.getIsDefault())) {
                clearOtherDefaults(calendar.getId());
            }
        }
        return calendar;
    }

    @Override
    public Calendar defaultCalendar() {
        return getOne(Wrappers.<Calendar>lambdaQuery()
                .eq(Calendar::getIsDefault, true)
                .eq(Calendar::getStatus, "ENABLED")
                .orderByAsc(Calendar::getId)
                .last("LIMIT 1"));
    }

    @Override
    public void validate(Calendar calendar) {
        String days = calendar.getWorkDays();
        if (days == null || !days.matches("[01]{7}")) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "work_days 必须是 7 位 0/1（周一→周日），如 1111100");
        }
        if (days.indexOf('1') < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "work_days 至少要有一天上班");
        }
        try {
            LocalTime.parse(calendar.getDayStart(), HH_MM);
        } catch (DateTimeParseException | NullPointerException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "day_start 必须形如 08:00");
        }
        Integer minutes = calendar.getDayMinutes();
        if (minutes == null || minutes <= 0 || minutes > 24 * 60) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "day_minutes 必须在 1~1440 之间");
        }
    }

    private void clearOtherDefaults(Long keepId) {
        update(Wrappers.<Calendar>lambdaUpdate()
                .set(Calendar::getIsDefault, false)
                .eq(Calendar::getIsDefault, true)
                .ne(Calendar::getId, keepId));
    }
}
