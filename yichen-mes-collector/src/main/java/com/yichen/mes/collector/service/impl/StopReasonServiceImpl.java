package com.yichen.mes.collector.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.collector.dto.SpanRow;
import com.yichen.mes.collector.dto.StopReasonRequest;
import com.yichen.mes.collector.dto.StopReasonView;
import com.yichen.mes.collector.dto.UnclassifiedSpanView;
import com.yichen.mes.collector.entity.DevStateSpan;
import com.yichen.mes.collector.entity.DevStopReason;
import com.yichen.mes.collector.mapper.DevStateSpanMapper;
import com.yichen.mes.collector.mapper.DevStopReasonMapper;
import com.yichen.mes.collector.service.StopReasonService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.LossCategory;
import com.yichen.mes.framework.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class StopReasonServiceImpl implements StopReasonService {

    /** 编码：大写字母开头，只允许大写字母/数字/下划线 */
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]{1,31}$");

    private final DevStopReasonMapper reasonMapper;
    private final DevStateSpanMapper spanMapper;

    @Override
    public List<StopReasonView> list(boolean includeDisabled) {
        List<DevStopReason> rows = reasonMapper.selectList(Wrappers.<DevStopReason>lambdaQuery()
                .eq(!includeDisabled, DevStopReason::getEnabled, true)
                .orderByAsc(DevStopReason::getSortNo)
                .orderByAsc(DevStopReason::getCode));
        List<StopReasonView> views = new ArrayList<>(rows.size());
        for (DevStopReason row : rows) {
            views.add(StopReasonView.of(row));
        }
        return views;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public StopReasonView create(StopReasonRequest request) {
        String code = normalizeCode(request.getCode());
        if (reasonMapper.selectCount(Wrappers.<DevStopReason>lambdaQuery()
                .eq(DevStopReason::getCode, code)) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "停机原因编码 " + code + " 已存在");
        }
        DevStopReason entity = new DevStopReason();
        entity.setCode(code);
        applyEditable(entity, request, true);
        reasonMapper.insert(entity);
        return StopReasonView.of(entity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public StopReasonView update(Long id, StopReasonRequest request) {
        DevStopReason entity = requireReason(id);
        // code 不允许改：历史区间只存 code，改了历史就解释不了
        applyEditable(entity, request, false);
        int rows = reasonMapper.updateById(entity);
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "停机原因已被他人修改，请刷新重试");
        }
        return StopReasonView.of(entity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void remove(Long id) {
        DevStopReason entity = requireReason(id);
        long used = spanMapper.countByReasonCode(entity.getCode());
        if (used > 0) {
            throw new BusinessException(ErrorCode.STOP_REASON_IN_USE,
                    "该原因已被 " + used + " 条停机记录使用，不能删除；如不再使用请改为停用");
        }
        reasonMapper.deleteById(id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void assignReason(Long spanId, String reasonCode) {
        DevStateSpan span = spanId == null ? null : spanMapper.selectById(spanId);
        if (span == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "停机区间不存在");
        }
        if (!"DOWN".equals(span.getState())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "只有停机区间（DOWN）可以补原因，当前状态为 " + span.getState());
        }
        String code = reasonCode == null ? "" : reasonCode.trim().toUpperCase();
        if (code.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "停机原因不能为空");
        }
        DevStopReason reason = reasonMapper.selectOne(Wrappers.<DevStopReason>lambdaQuery()
                .eq(DevStopReason::getCode, code).last("limit 1"));
        if (reason == null || !Boolean.TRUE.equals(reason.getEnabled())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "停机原因不存在或已停用：" + code);
        }
        if (code.equals(span.getReasonCode())) {
            // 同原因重复补录：幂等，不刷新补录人（谁最后点了一下不该覆盖真正的责任人）
            return;
        }
        int rows = spanMapper.update(null, Wrappers.<DevStateSpan>lambdaUpdate()
                .set(DevStateSpan::getReasonCode, code)
                // updateById 会跳过 null，这里显式 set 保证补录人/时间一定落库
                .set(DevStateSpan::getReasonUpdatedBy, SecurityUtils.currentUserId())
                .set(DevStateSpan::getReasonUpdatedTime, LocalDateTime.now())
                .eq(DevStateSpan::getId, spanId));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "停机区间已被他人修改，请刷新重试");
        }
    }

    @Override
    public List<UnclassifiedSpanView> unclassified(LocalDateTime from, LocalDateTime to, int limit) {
        LocalDateTime end = to == null ? LocalDateTime.now() : to;
        LocalDateTime begin = from == null ? end.minusDays(7) : from;
        if (!begin.isBefore(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始时间必须早于结束时间");
        }
        int size = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        List<SpanRow> rows = spanMapper.selectUnclassified(begin, end, size);
        List<UnclassifiedSpanView> views = new ArrayList<>(rows.size());
        for (SpanRow row : rows) {
            UnclassifiedSpanView v = new UnclassifiedSpanView();
            v.setId(row.getId());
            v.setEquipmentId(row.getEquipmentId());
            v.setEquipmentCode(row.getEquipmentCode());
            v.setEquipmentName(row.getEquipmentName());
            v.setStartTime(row.getStartTime());
            v.setEndTime(row.getEndTime());
            LocalDateTime segStart = row.getStartTime().isAfter(begin) ? row.getStartTime() : begin;
            LocalDateTime segEnd = row.getEndTime() == null ? end : row.getEndTime();
            if (segEnd.isAfter(end)) {
                segEnd = end;
            }
            v.setMinutes(Math.max(0, Duration.between(segStart, segEnd).toMinutes()));
            views.add(v);
        }
        return views;
    }

    private DevStopReason requireReason(Long id) {
        DevStopReason entity = id == null ? null : reasonMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "停机原因不存在");
        }
        return entity;
    }

    private void applyEditable(DevStopReason entity, StopReasonRequest request, boolean creating) {
        String name = request.getName() == null ? "" : request.getName().trim();
        if (name.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "停机原因名称不能为空");
        }
        if (name.length() > 64) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "停机原因名称不能超过 64 个字符");
        }
        entity.setName(name);
        if (request.getLossCategory() != null) {
            String category = request.getLossCategory().trim().toUpperCase();
            if (!LossCategory.isValid(category)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "损失分类不合法：" + category);
            }
            entity.setLossCategory(category);
        } else if (creating) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "损失分类不能为空");
        }
        if (request.getPlanned() != null) {
            entity.setPlanned(request.getPlanned());
        } else if (creating) {
            entity.setPlanned(false);
        }
        if (request.getEnabled() != null) {
            entity.setEnabled(request.getEnabled());
        } else if (creating) {
            entity.setEnabled(true);
        }
        if (request.getSortNo() != null) {
            entity.setSortNo(request.getSortNo());
        } else if (creating) {
            entity.setSortNo(0);
        }
    }

    private String normalizeCode(String code) {
        String value = code == null ? "" : code.trim().toUpperCase();
        if (value.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "停机原因编码不能为空");
        }
        if (!CODE_PATTERN.matcher(value).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "停机原因编码只能是大写字母、数字、下划线，且以字母开头（2~32 位）");
        }
        return value;
    }
}
