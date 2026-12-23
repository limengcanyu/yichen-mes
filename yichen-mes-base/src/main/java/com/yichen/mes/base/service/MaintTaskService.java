package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.MaintTask;

/**
 * 设备保养任务（M38）：{@code OPEN → IN_PROGRESS → DONE}，{@code OPEN → CANCELED}。
 *
 * <p>开工把设备置 {@code MAINTENANCE} 并落 {@code reason_code=PM} 的计划停机区间；
 * 完成回写计划的 {@code lastDoneDate}（仅「来自计划」的任务）。
 */
public interface MaintTaskService extends IService<MaintTask> {

    IPage<MaintTask> page(long pageNum, long pageSize, String status, Long equipmentId, String taskType);

    /** 详情：设备编码/名称与备件成本（M40）一并回填，别让详情页比列表少字段 */
    MaintTask detail(Long id);

    /** 手工建任务（临时维修，{@code planId} 恒为空，不影响任何计划） */
    MaintTask createManual(MaintTask task);

    /**
     * 从计划生成任务：到期日快照进 {@code dueDate}，{@code planName} 快照。
     *
     * <p>幂等：同一计划同一到期日已有在途任务时，直接返回那一张并置 {@code reused=true}，
     * 不新建（部分唯一索引 {@code uk_maint_task_open} 是并发兜底）。
     */
    MaintTask generateFromPlan(Long planId);

    /** 开工：设备置 MAINTENANCE + 落 PM 区间；快照开工前状态 */
    void start(Long id);

    /** 完成：{@code result} 必填；设备仍是 MAINTENANCE 时还原成开工前状态；回写计划完成日 */
    void finish(Long id, String result);

    /** 取消：仅 OPEN 可取消（IN_PROGRESS 要中止请用「完成」写原因，见设计 D8） */
    void cancel(Long id);
}
