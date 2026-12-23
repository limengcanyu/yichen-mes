package com.yichen.mes.collector.service;

import com.yichen.mes.collector.dto.StopReasonRequest;
import com.yichen.mes.collector.dto.StopReasonView;
import com.yichen.mes.collector.dto.UnclassifiedSpanView;

import java.time.LocalDateTime;
import java.util.List;

/** 停机原因主数据 + 给停机区间补原因（M35） */
public interface StopReasonService {

    List<StopReasonView> list(boolean includeDisabled);

    StopReasonView create(StopReasonRequest request);

    /** 修改：code 是稳定标识，请求里的 code 被忽略 */
    StopReasonView update(Long id, StopReasonRequest request);

    /** 删除：被停机记录引用过则拒绝（请改为停用），否则逻辑删除 */
    void remove(Long id);

    /** 给 DOWN 区间补原因；同原因重复补录幂等且不刷新补录人 */
    void assignReason(Long spanId, String reasonCode);

    /** 未分类的停机区间 */
    List<UnclassifiedSpanView> unclassified(LocalDateTime from, LocalDateTime to, int limit);
}
