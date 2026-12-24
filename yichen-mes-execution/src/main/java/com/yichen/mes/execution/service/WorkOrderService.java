package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.dto.SubOrderResult;
import com.yichen.mes.execution.dto.WorkOrderSerialSummary;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;

import java.util.List;

/** 工单执行服务：全部状态迁移走 States.WORK_ORDER 白名单，见 docs/state-machine.md */
public interface WorkOrderService extends IService<WorkOrder> {

    /** 创建工单（docNo 规则 WOyyyyMMddNNNN，引用路线不得为 ARCHIVED） */
    WorkOrder create(WorkOrder order);

    /** 排程：CREATED → SCHEDULED */
    void schedule(Long id);

    /** 下达：SCHEDULED → RELEASED，按工艺路线展开生成工序任务（返回任务列表）。不齐套直接拒绝 */
    List<OperationTask> release(Long id);

    /** 下达（可强制）：force=true 时缺料也放行，同时开一条 MATERIAL_SHORTAGE 异常事件留痕 */
    List<OperationTask> release(Long id, boolean force);

    /** 取消：CREATED/SCHEDULED/ON_HOLD → CANCELED（挂起中取消会同步取消未完工任务） */
    void cancel(Long id);

    /** 挂起：RELEASED/IN_PROGRESS → ON_HOLD，必须先登记异常事件 */
    void hold(Long id, Long exceptionId);

    /** 恢复：ON_HOLD → IN_PROGRESS，关联异常事件必须已 CLOSED */
    void resume(Long id, Long exceptionId);

    /** 完工：IN_PROGRESS → COMPLETED。守卫：所有工序任务 COMPLETED 且合格+报废 ≥ 计划数；写 Outbox 事件 */
    void complete(Long id);

    /**
     * 完工（可强制）。force=false 时若存在未清倒冲缺口直接 30039 拒绝并点名物料；
     * force=true 放行，同时写 BACKFLUSH_GAP_ON_COMPLETE 异常事件 + 工单备注留痕（M18）。
     */
    void complete(Long id, boolean force);

    /**
     * 完工（M66，带序列号）。按序列号管理的产出物料必须给号，且个数等于本次完工合格数；
     * 其它物料 serialNos 被忽略。校验全部发生在状态变更之前。
     */
    void complete(Long id, boolean force, String serialNos);

    /** 本单序列号汇总（M66）：要不要填、填几个、已填了什么 */
    WorkOrderSerialSummary serialSummary(Long id);

    /** 关闭：COMPLETED → CLOSED（入库回写 ERP 为二期 Outbox 消费者职责） */
    void close(Long id);

    /** 工单下的工序任务（按 seq 升序） */
    List<OperationTask> tasks(Long orderId);

    /**
     * 按 BOM 递归展开生成半成品子工单（SAP 的 planned order 派生）。
     * 同父同件已存在则复用；replan=true 时对未开工子单重算计划数量。
     */
    SubOrderResult explodeSubOrders(Long id, boolean replan);

    /** 直接下级子工单（按层级、单号升序） */
    List<WorkOrder> subOrders(Long id);
}
