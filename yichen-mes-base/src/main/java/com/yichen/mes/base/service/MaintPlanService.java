package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.dto.MaintDueRow;
import com.yichen.mes.base.entity.MaintPlan;

import java.util.List;

/**
 * 设备保养计划（M38）。
 *
 * <p>下次到期日是**派生值**：不落库、改周期立刻生效（见设计 D2）。
 */
public interface MaintPlanService extends IService<MaintPlan> {

    IPage<MaintPlan> page(long pageNum, long pageSize, Long equipmentId, String status, String keyword);

    MaintPlan createPlan(MaintPlan plan);

    /**
     * 更新计划。
     *
     * <p><b>语义：全量更新</b>——{@code name} / {@code cycleDays} / {@code advanceDays} / {@code status} / {@code remark}
     * 传什么写什么（{@code remark} 传 null 即清空）；{@code startDate} 传 null 表示不修改（列 NOT NULL）。
     * 不用 {@code updateById}：它跳过 null，备注永远清不掉（坑 16/61）。
     */
    void updatePlan(MaintPlan plan);

    MaintPlan mustGet(Long id);

    /**
     * 到期看板：所有启用计划 + 设备，按剩余天数升序。
     *
     * @param only OVERDUE 只看超期 / DUE_SOON 只看即将到期 / 空=全部
     */
    List<MaintDueRow> dueView(String only);
}
