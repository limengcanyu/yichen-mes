package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.dto.CalendarPreview;
import com.yichen.mes.base.dto.CalendarSpec;
import com.yichen.mes.base.dto.ExceptionRequest;
import com.yichen.mes.base.dto.ExceptionView;
import com.yichen.mes.base.dto.ShiftRequest;
import com.yichen.mes.base.dto.ShiftView;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.entity.CalendarException;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.CalendarShift;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.mapper.CalendarExceptionMapper;
import com.yichen.mes.base.mapper.CalendarMapper;
import com.yichen.mes.base.mapper.CalendarShiftMapper;
import com.yichen.mes.base.mapper.EquipmentMapper;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.base.service.CalendarSlotPort;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class CalendarServiceImpl extends ServiceImpl<CalendarMapper, Calendar> implements CalendarService {

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    /** 单日历班次上限（与 ApsCalendar 的防御值一致） */
    private static final int MAX_SHIFTS = 8;

    /** 例外查询跨度上限（天） */
    private static final int MAX_EXCEPTION_SPAN = 366;

    /** 预览天数上限 */
    private static final int MAX_PREVIEW_DAYS = 62;

    private final CalendarShiftMapper shiftMapper;
    private final CalendarExceptionMapper exceptionMapper;
    private final StationMapper stationMapper;
    private final EquipmentMapper equipmentMapper;
    /** 区间展开在 execution；这里只依赖接口，避免 base 反向依赖（见 CalendarSlotPort 注释） */
    private final ObjectProvider<CalendarSlotPort> slotPortProvider;

    // ---------------------------------------------------------------- 日历本身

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

    /** 删日历同时清掉班次与例外：孤儿行会让「同编码重建」查出一堆历史配置 */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteCalendar(Long calendarId) {
        requireCalendar(calendarId);
        shiftMapper.delete(Wrappers.<CalendarShift>lambdaQuery().eq(CalendarShift::getCalendarId, calendarId));
        exceptionMapper.delete(Wrappers.<CalendarException>lambdaQuery()
                .eq(CalendarException::getCalendarId, calendarId));
        removeById(calendarId);
    }

    private void clearOtherDefaults(Long keepId) {
        update(Wrappers.<Calendar>lambdaUpdate()
                .set(Calendar::getIsDefault, false)
                .eq(Calendar::getIsDefault, true)
                .ne(Calendar::getId, keepId));
    }

    // ---------------------------------------------------------------- 班次

    @Override
    public List<ShiftView> shifts(Long calendarId) {
        requireCalendar(calendarId);
        List<CalendarShift> rows = shiftMapper.selectList(Wrappers.<CalendarShift>lambdaQuery()
                .eq(CalendarShift::getCalendarId, calendarId));
        rows.sort(Comparator.comparing(CalendarShift::getStartTime));
        List<ShiftView> views = new ArrayList<>();
        for (CalendarShift row : rows) {
            views.add(toView(row));
        }
        return views;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<ShiftView> saveShifts(Long calendarId, List<ShiftRequest> requests) {
        Calendar calendar = requireCalendar(calendarId);
        List<ShiftRequest> list = requests == null ? List.of() : requests;
        if (list.size() > MAX_SHIFTS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "班次过多（上限 " + MAX_SHIFTS + " 个）");
        }
        List<int[]> spans = new ArrayList<>();
        Set<String> codes = new LinkedHashSet<>();
        for (ShiftRequest req : list) {
            if (req.startTime() == null || req.startTime().isBlank()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "班次开始时刻不能为空");
            }
            if (req.code() == null || req.code().isBlank()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "班次编码不能为空");
            }
            if (!codes.add(req.code())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "班次编码重复：" + req.code());
            }
            int from = minutesOfDay(req.startTime());
            int minutes = req.minutes() == null ? 0 : req.minutes();
            if (minutes <= 0 || minutes > 24 * 60) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "班次「" + req.code() + "」时长必须在 1~1440 分钟");
            }
            spans.add(new int[]{from, from + minutes});
        }
        // 同日重叠 + 跨夜班与次日早班重叠（与 ApsCalendar 构造校验同一套规则，这里产出用户能看懂的报错）
        for (int i = 0; i < spans.size(); i++) {
            for (int j = i + 1; j < spans.size(); j++) {
                if (Math.max(spans.get(i)[0], spans.get(j)[0]) < Math.min(spans.get(i)[1], spans.get(j)[1])) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "班次时间重叠：" + list.get(i).code() + " 与 " + list.get(j).code());
                }
            }
        }
        for (int i = 0; i < spans.size(); i++) {
            int overflow = spans.get(i)[1] - 24 * 60;
            if (overflow <= 0) {
                continue;
            }
            for (int j = 0; j < spans.size(); j++) {
                if (i != j && spans.get(j)[0] < overflow) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "跨夜班 " + list.get(i).code() + " 与次日班次 " + list.get(j).code() + " 重叠");
                }
            }
        }

        // 全量替换：用 version 做闸门，两个并发保存不会「两份都插进去」（坑 52）
        Calendar guard = new Calendar();
        guard.setId(calendar.getId());
        guard.setVersion(calendar.getVersion());
        if (baseMapper.updateById(guard) == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "日历已被他人修改，请刷新后重试");
        }
        shiftMapper.delete(Wrappers.<CalendarShift>lambdaQuery().eq(CalendarShift::getCalendarId, calendarId));
        int seq = 1;
        for (ShiftRequest req : list) {
            CalendarShift row = new CalendarShift();
            row.setCalendarId(calendarId);
            row.setSeq(req.seq() == null ? seq : req.seq());
            row.setCode(req.code());
            row.setName(req.name() == null || req.name().isBlank() ? req.code() : req.name());
            row.setStartTime(req.startTime());
            row.setMinutes(req.minutes());
            row.setEnabled(req.enabled() == null || req.enabled());
            row.setRemark(req.remark());
            shiftMapper.insert(row);
            seq++;
        }
        return shifts(calendarId);
    }

    private ShiftView toView(CalendarShift row) {
        int start = minutesOfDay(row.getStartTime());
        int total = start + (row.getMinutes() == null ? 0 : row.getMinutes());
        String endText;
        if (total > 24 * 60) {
            int rest = total - 24 * 60;
            endText = "次日 " + String.format("%02d:%02d", rest / 60, rest % 60);
        } else {
            endText = String.format("%02d:%02d", total / 60, total % 60);
        }
        return new ShiftView(row.getId(), row.getCode(), row.getName(), row.getStartTime(),
                row.getMinutes(), endText, row.getEnabled(), row.getSeq(), row.getRemark());
    }

    // ---------------------------------------------------------------- 例外

    @Override
    public List<ExceptionView> exceptions(Long calendarId, LocalDate from, LocalDate to) {
        requireCalendar(calendarId);
        LocalDate start = from == null ? LocalDate.now().withDayOfYear(1) : from;
        LocalDate end = to == null ? start.withMonth(12).withDayOfMonth(31) : to;
        if (end.isBefore(start)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        if (Duration.between(start.atStartOfDay(), end.plusDays(1).atStartOfDay()).toDays() > MAX_EXCEPTION_SPAN) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "例外查询跨度不能超过 " + MAX_EXCEPTION_SPAN + " 天");
        }
        List<CalendarException> rows = exceptionMapper.selectList(Wrappers.<CalendarException>lambdaQuery()
                .eq(CalendarException::getCalendarId, calendarId)
                .between(CalendarException::getExceptionDate, start, end)
                .orderByAsc(CalendarException::getExceptionDate));
        List<ExceptionView> views = new ArrayList<>();
        for (CalendarException row : rows) {
            views.add(new ExceptionView(row.getId(), row.getExceptionDate(), row.getType(),
                    row.getOverrideStartTime(), row.getWorkMinutes(), row.getRemark()));
        }
        return views;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ExceptionView saveException(Long calendarId, ExceptionRequest request) {
        requireCalendar(calendarId);
        if (request.date() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "例外日期不能为空");
        }
        String type = request.type();
        if (!CalendarException.TYPE_OFF.equals(type) && !CalendarException.TYPE_ON.equals(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "例外类型只能是 OFF（停班）或 ON（上班）");
        }
        String overrideStart = null;
        Integer workMinutes = null;
        if (CalendarException.TYPE_ON.equals(type)) {
            workMinutes = request.workMinutes();
            if (workMinutes != null) {
                if (workMinutes <= 0 || workMinutes > 24 * 60) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "覆盖工时必须在 1~1440 分钟");
                }
                overrideStart = request.overrideStartTime();
                if (overrideStart != null && !overrideStart.isBlank()) {
                    minutesOfDay(overrideStart);
                } else {
                    overrideStart = null;
                }
            } else if (request.overrideStartTime() != null && !request.overrideStartTime().isBlank()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "指定开始时刻时必须同时给出覆盖工时（否则整天按周班次上班）");
            }
        }

        CalendarException existing = exceptionMapper.selectOne(Wrappers.<CalendarException>lambdaQuery()
                .eq(CalendarException::getCalendarId, calendarId)
                .eq(CalendarException::getExceptionDate, request.date())
                .last("LIMIT 1"));
        if (existing == null) {
            CalendarException row = new CalendarException();
            row.setCalendarId(calendarId);
            row.setExceptionDate(request.date());
            row.setType(type);
            row.setOverrideStartTime(overrideStart);
            row.setWorkMinutes(workMinutes);
            row.setRemark(request.remark());
            exceptionMapper.insert(row);
            return new ExceptionView(row.getId(), row.getExceptionDate(), row.getType(),
                    row.getOverrideStartTime(), row.getWorkMinutes(), row.getRemark());
        }
        // updateById 跳 null（坑 16）：从 ON 改回 OFF 时 override/workMinutes 必须显式清空
        int rows = exceptionMapper.update(null, Wrappers.<CalendarException>lambdaUpdate()
                .eq(CalendarException::getId, existing.getId())
                .set(CalendarException::getType, type)
                .set(CalendarException::getOverrideStartTime, overrideStart)
                .set(CalendarException::getWorkMinutes, workMinutes)
                .set(CalendarException::getRemark, request.remark()));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "例外已被他人修改，请刷新后重试");
        }
        return new ExceptionView(existing.getId(), request.date(), type, overrideStart, workMinutes, request.remark());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void removeException(Long calendarId, LocalDate date) {
        requireCalendar(calendarId);
        // 幂等：删不存在的例外不报错（用户连点两次不该看到红条）
        exceptionMapper.delete(Wrappers.<CalendarException>lambdaQuery()
                .eq(CalendarException::getCalendarId, calendarId)
                .eq(CalendarException::getExceptionDate, date));
    }

    // ---------------------------------------------------------------- 预览 / 解析

    @Override
    public CalendarPreview preview(Long calendarId, LocalDate from, int days) {
        Calendar calendar = requireCalendar(calendarId);
        int span = Math.max(1, Math.min(days, MAX_PREVIEW_DAYS));
        LocalDate start = from == null ? LocalDate.now() : from;
        CalendarSpec spec = buildSpec(calendar);
        CalendarSlotPort port = slotPortProvider.getIfAvailable();
        if (port == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "日历区间计算组件未装配");
        }
        List<CalendarPreview.Day> list = new ArrayList<>();
        for (int i = 0; i < span; i++) {
            LocalDate date = start.plusDays(i);
            List<CalendarSlotPort.Slot> slots = port.slots(spec, date);
            List<CalendarPreview.Slot> intervals = new ArrayList<>();
            long minutes = 0;
            for (CalendarSlotPort.Slot slot : slots) {
                intervals.add(new CalendarPreview.Slot(slot.shiftCode(), slot.shiftName(), slot.start(), slot.end()));
                minutes += Duration.between(slot.start(), slot.end()).toMinutes();
            }
            String exceptionType = spec.exceptions() == null || spec.exceptions().get(date) == null
                    ? null : spec.exceptions().get(date).type();
            list.add(new CalendarPreview.Day(date.toString(), !intervals.isEmpty(), minutes, exceptionType, intervals));
        }
        return new CalendarPreview(calendar.getCode(), calendar.getName(), calendar.getWorkDays(), list);
    }

    @Override
    public CalendarSpec spec(Long calendarId) {
        if (calendarId == null) {
            return null;
        }
        Calendar calendar = getById(calendarId);
        return calendar == null ? null : buildSpec(calendar);
    }

    @Override
    public Resolved resolveForStation(Long stationId) {
        Calendar calendar = null;
        String source = "FALLBACK";
        if (stationId != null) {
            Station station = stationMapper.selectById(stationId);
            if (station != null && station.getCalendarId() != null) {
                calendar = getById(station.getCalendarId());
                if (calendar != null) {
                    source = "STATION";
                }
            }
        }
        return resolveWithDefault(calendar, source);
    }

    @Override
    public Resolved resolveForEquipment(Long equipmentId) {
        Calendar calendar = null;
        String source = "FALLBACK";
        if (equipmentId != null) {
            Equipment equipment = equipmentMapper.selectById(equipmentId);
            if (equipment != null && equipment.getCalendarId() != null) {
                calendar = getById(equipment.getCalendarId());
                if (calendar != null) {
                    source = "EQUIPMENT";
                }
            }
        }
        return resolveWithDefault(calendar, source);
    }

    /** 工位/设备共用：绑定日历没配或查不到时退到默认日历，再没有就是内置兜底 */
    private Resolved resolveWithDefault(Calendar bound, String source) {
        Calendar calendar = bound;
        String actual = source;
        if (calendar == null) {
            calendar = defaultCalendar();
            if (calendar != null) {
                actual = "DEFAULT";
            }
        }
        if (calendar == null) {
            return new Resolved(actual, null, null, null);
        }
        return new Resolved(actual, calendar.getId(), calendar.getCode(), buildSpec(calendar));
    }

    @Override
    public CalendarSpec specOf(Resolved resolved) {
        if (resolved == null) {
            return CalendarService.fallbackSpec();
        }
        return resolved.spec() == null ? CalendarService.fallbackSpec() : resolved.spec();
    }

    @Override
    public Map<Long, CalendarSpec> specs(java.util.Collection<Long> calendarIds) {
        if (calendarIds == null || calendarIds.isEmpty()) {
            return Map.of();
        }
        Set<Long> wanted = new LinkedHashSet<>();
        for (Long id : calendarIds) {
            if (id != null) {
                wanted.add(id);
            }
        }
        if (wanted.isEmpty()) {
            return Map.of();
        }
        List<Calendar> calendars = listByIds(wanted);
        if (calendars.isEmpty()) {
            return Map.of();
        }
        // 一次查全部班次 + 一次查全部例外，在内存里按 calendarId 分组（D13：报表侧不能 N+1）
        Map<Long, List<CalendarShift>> shiftsByCalendar = new HashMap<>();
        for (CalendarShift row : shiftMapper.selectList(Wrappers.<CalendarShift>lambdaQuery()
                .in(CalendarShift::getCalendarId, calendars.stream().map(Calendar::getId).toList())
                .eq(CalendarShift::getEnabled, true)
                .orderByAsc(CalendarShift::getStartTime))) {
            shiftsByCalendar.computeIfAbsent(row.getCalendarId(), k -> new ArrayList<>()).add(row);
        }
        Map<Long, List<CalendarException>> exceptionsByCalendar = new HashMap<>();
        for (CalendarException row : exceptionMapper.selectList(Wrappers.<CalendarException>lambdaQuery()
                .in(CalendarException::getCalendarId, calendars.stream().map(Calendar::getId).toList()))) {
            exceptionsByCalendar.computeIfAbsent(row.getCalendarId(), k -> new ArrayList<>()).add(row);
        }
        Map<Long, CalendarSpec> out = new HashMap<>();
        for (Calendar calendar : calendars) {
            out.put(calendar.getId(), assembleSpec(calendar,
                    shiftsByCalendar.getOrDefault(calendar.getId(), List.of()),
                    exceptionsByCalendar.getOrDefault(calendar.getId(), List.of())));
        }
        return out;
    }

    private CalendarSpec buildSpec(Calendar calendar) {
        List<CalendarShift> shiftRows = shiftMapper.selectList(Wrappers.<CalendarShift>lambdaQuery()
                .eq(CalendarShift::getCalendarId, calendar.getId())
                .eq(CalendarShift::getEnabled, true)
                .orderByAsc(CalendarShift::getStartTime));
        List<CalendarException> exceptionRows = exceptionMapper.selectList(Wrappers.<CalendarException>lambdaQuery()
                .eq(CalendarException::getCalendarId, calendar.getId()));
        return assembleSpec(calendar, shiftRows, exceptionRows);
    }

    private CalendarSpec assembleSpec(Calendar calendar, List<CalendarShift> shiftRows,
                                      List<CalendarException> exceptionRows) {
        List<CalendarSpec.ShiftSpec> shifts = new ArrayList<>();
        for (CalendarShift row : shiftRows) {
            shifts.add(new CalendarSpec.ShiftSpec(row.getCode(), row.getStartTime(),
                    row.getMinutes() == null ? 0 : row.getMinutes()));
        }
        Map<LocalDate, CalendarSpec.ExceptionSpec> exceptions = new HashMap<>();
        for (CalendarException row : exceptionRows) {
            exceptions.put(row.getExceptionDate(), new CalendarSpec.ExceptionSpec(
                    row.getType(), row.getOverrideStartTime(), row.getWorkMinutes()));
        }
        return new CalendarSpec(calendar.getCode(), calendar.getName(), calendar.getWorkDays(),
                calendar.getDayStart(), calendar.getDayMinutes(), shifts, exceptions);
    }

    private Calendar requireCalendar(Long calendarId) {
        Calendar calendar = calendarId == null ? null : getById(calendarId);
        if (calendar == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工作日历不存在：" + calendarId);
        }
        return calendar;
    }

    private static int minutesOfDay(String hhmm) {
        try {
            LocalTime t = LocalTime.parse(hhmm, HH_MM);
            return t.getHour() * 60 + t.getMinute();
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "时间必须形如 HH:mm：" + hhmm);
        }
    }
}
