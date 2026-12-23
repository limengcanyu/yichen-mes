package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.dto.SpareIssueOutcome;
import com.yichen.mes.base.entity.SpareIssue;

/**
 * 设备备件领用（M40）：{@code DRAFT → ISSUED}。
 *
 * <p>出库是**逐行同步打 ERP**：部分成功是正常结局（成功行立即落标记与金额，失败行留待重试），
 * 因此 {@link #issue(Long)} 不包事务——外部副作用回滚不了本地事务（设计 D5）。
 */
public interface SpareIssueService extends IService<SpareIssue> {

    IPage<SpareIssue> page(long pageNum, long pageSize, Long equipmentId, String status, String keyword);

    SpareIssue detail(Long id);

    /** 建草稿：头 + 行整单提交；物料必须已在 `md_material` 缓存中 */
    SpareIssue create(SpareIssue issue);

    /** 改草稿（整单替换行）：已出库单或已有行出库 → 30003 */
    void update(Long id, SpareIssue issue);

    /** 删草稿：已有行出库 → 30003 */
    void delete(Long id);

    /** 出库：逐行调 ERP，返回本次成功/失败明细 */
    SpareIssueOutcome issue(Long id);
}
