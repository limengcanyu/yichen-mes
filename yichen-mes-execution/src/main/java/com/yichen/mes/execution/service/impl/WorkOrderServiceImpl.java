package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.entity.BomLine;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.mapper.BomLineMapper;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.RoutingMapper;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.base.service.RoutingService;
import com.yichen.mes.base.support.BomQty;
import com.yichen.mes.execution.dto.FinishedGoodsQuality;
import com.yichen.mes.execution.dto.SubOrderItem;
import com.yichen.mes.execution.dto.SubOrderResult;
import com.yichen.mes.execution.dto.ShortageCheck;
import com.yichen.mes.execution.dto.ShortageLine;
import com.yichen.mes.execution.service.ApsScheduleService;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.service.BackflushGapCalculator;
import com.yichen.mes.execution.service.FinishedGoodsQualityPort;
import com.yichen.mes.execution.service.ShortageCheckService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.SchedulePlanItem;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.dto.WorkOrderSerialSummary;
import com.yichen.mes.execution.event.WorkOrderCompletedEvent;
import com.yichen.mes.execution.mapper.ExceptionEventMapper;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.mapper.SubcontractReceiptMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.WorkOrderLaborCostCalculator;
import com.yichen.mes.execution.service.WorkOrderSerialService;
import com.yichen.mes.execution.service.WorkOrderMaterialCostCalculator;
import com.yichen.mes.execution.service.WorkOrderOverheadCalculator;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.statemachine.States;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工单执行服务实现。
 * 事务约定：状态迁移 + 业务数据写入同一事务；跨系统通知只写 Outbox，不在主事务内调外部接口。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkOrderServiceImpl extends ServiceImpl<WorkOrderMapper, WorkOrder>
        implements WorkOrderService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private final ApsScheduleService apsScheduleService;
    private final RoutingMapper routingMapper;
    private final BomService bomService;
    private final RoutingService routingService;
    private final BomLineMapper bomLineMapper;
    private final MaterialMapper materialMapper;
    private final ShortageCheckService shortageCheckService;
    private final ExceptionEventService exceptionEventService;
    private final OperationMapper operationMapper;
    private final OperationTaskMapper taskMapper;
    private final ExceptionEventMapper exceptionEventMapper;
    private final OutboxEventMapper outboxMapper;
    /** M120：完工入库按「委外已收量」扣减，账在本地台账（收货同步落库） */
    private final SubcontractReceiptMapper subcontractReceiptMapper;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final FinishedGoodsQualityPort finishedGoodsQualityPort;
    private final BackflushGapCalculator gapCalculator;
    private final WorkOrderMaterialCostCalculator materialCostCalculator;
    private final WorkOrderLaborCostCalculator laborCostCalculator;
    private final WorkOrderOverheadCalculator overheadCostCalculator;
    private final WorkOrderSerialService serialGuard;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public WorkOrder create(WorkOrder order) {
        if (order.getRoutingId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "必须引用工艺路线");
        }
        Routing routing = routingMapper.selectById(order.getRoutingId());
        if (routing == null || "ARCHIVED".equals(routing.getStatus())) {
            throw new BusinessException(ErrorCode.ROUTING_UNUSABLE);
        }
        if (order.getPlanQty() == null
                || order.getPlanQty().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "计划数量必须大于 0");
        }
        // 工单只存 BOM id：BOM 发布后不可改，id 天然对应确定版本
        if (order.getBomId() == null && order.getProductMaterialId() != null) {
            Bom active = bomService.findActiveByProduct(order.getProductMaterialId());
            if (active != null) {
                order.setBomId(active.getId());
            }
        }
        order.setDocNo(nextDocNo("WO"));
        order.setSourceType(order.getSourceType() == null ? "MANUAL" : order.getSourceType());
        order.setStatus("CREATED");
        order.setProducedQty(BigDecimal.ZERO);
        order.setScrapQty(BigDecimal.ZERO);
        order.setPriority(order.getPriority() == null ? 5 : order.getPriority());
        // 交期与计划完工分离（对标 SAP 的「要求完工日期」与「计划完工日期」）：
        // 排程应用会回写 plan_start_time / plan_end_time，交期必须落在不会被排程改写的 due_time 上。
        // 建单时只填了计划完工的（老 UI / 导入数据），在这里固化成交期。
        if (order.getDueTime() == null) {
            order.setDueTime(order.getPlanEndTime());
        }
        save(order);
        return order;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void schedule(Long id) {
        WorkOrder order = mustGet(id);
        States.assertTransition(States.WORK_ORDER, "工单", order.getStatus(), "SCHEDULED");
        order.setStatus("SCHEDULED");
        updateById(order);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<OperationTask> release(Long id) {
        return release(id, false);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<OperationTask> release(Long id, boolean force) {
        WorkOrder order = mustGet(id);
        States.assertTransition(States.WORK_ORDER, "工单", order.getStatus(), "RELEASED");

        List<Operation> operations = operationMapper.selectList(
                Wrappers.<Operation>lambdaQuery().eq(Operation::getRoutingId, order.getRoutingId()));
        if (operations.isEmpty()) {
            throw new BusinessException(ErrorCode.ROUTING_UNUSABLE, "工艺路线下无工序，无法下达");
        }
        operations.sort(Comparator.comparing(Operation::getSeq));

        // 物料齐套守卫：缺料不许静默下达；库存未知不算缺料（ERP 抖动不能停线）
        ShortageCheck check = shortageCheckService.check(id);
        if (!Boolean.TRUE.equals(check.getReady())) {
            String detail = describeShortage(check);
            if (!force) {
                throw new BusinessException(ErrorCode.MATERIAL_SHORTAGE, "物料不齐套：" + detail);
            }
            ExceptionEvent event = new ExceptionEvent();
            event.setWorkOrderId(id);
            event.setType("MATERIAL_SHORTAGE");
            event.setDescription("强制下达（缺料）：" + detail);
            exceptionEventService.open(event);
        }

        for (Operation op : operations) {
            OperationTask task = new OperationTask();
            task.setWorkOrderId(id);
            task.setOperationId(op.getId());
            task.setSeq(op.getSeq());
            task.setPlanQty(order.getPlanQty());
            task.setQualifiedQty(BigDecimal.ZERO);
            task.setScrapQty(BigDecimal.ZERO);
            task.setStatus("PENDING");
            // M118 委外快照：下达那一刻把工序的委外归属复制到任务，主数据后续改动不影响在制工单
            task.setIsOutsourced(Boolean.TRUE.equals(op.getIsOutsourced()));
            task.setSubcontractSupplierId(op.getSubcontractSupplierId());
            task.setSubcontractSupplierName(op.getSubcontractSupplierName());
            task.setSubcontractPrice(op.getSubcontractPrice() == null ? BigDecimal.ZERO : op.getSubcontractPrice());
            task.setSubcontractLeadDays(op.getSubcontractLeadDays() == null ? 0 : op.getSubcontractLeadDays());
            // APS：把排程方案里的计划时间带进任务（找不到方案就照旧下达，排程不能卡住下达）
            SchedulePlanItem planItem = apsScheduleService.findAppliedItem(id, op.getSeq());
            if (planItem != null) {
                task.setPlanStartTime(planItem.getPlanStartTime());
                task.setPlanEndTime(planItem.getPlanEndTime());
                if (task.getStationId() == null) {
                    task.setStationId(planItem.getStationId());
                }
            }
            taskMapper.insert(task);
        }
        order.setStatus("RELEASED");
        updateById(order);
        return tasks(id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long id) {
        WorkOrder order = mustGet(id);
        States.assertTransition(States.WORK_ORDER, "工单", order.getStatus(), "CANCELED");
        if ("ON_HOLD".equals(order.getStatus())) {
            // 挂起中终止：同步取消未开工的工序任务
            for (OperationTask t : tasks(id)) {
                if ("PENDING".equals(t.getStatus()) || "DISPATCHED".equals(t.getStatus())) {
                    t.setStatus("CANCELED");
                    taskMapper.updateById(t);
                }
            }
        }
        order.setStatus("CANCELED");
        updateById(order);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void hold(Long id, Long exceptionId) {
        WorkOrder order = mustGet(id);
        States.assertTransition(States.WORK_ORDER, "工单", order.getStatus(), "ON_HOLD");
        if (exceptionId == null || exceptionCount(exceptionId, id, null) == 0) {
            throw new BusinessException(ErrorCode.EXCEPTION_REQUIRED,
                    "必须先登记属于该工单的异常事件");
        }
        order.setStatus("ON_HOLD");
        updateById(order);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void resume(Long id, Long exceptionId) {
        WorkOrder order = mustGet(id);
        States.assertTransition(States.WORK_ORDER, "工单", order.getStatus(), "IN_PROGRESS");
        // 守卫：异常事件必须存在、属于该工单且已 CLOSED
        long closed = exceptionEventMapper.selectCount(
                Wrappers.<ExceptionEvent>lambdaQuery()
                        .eq(ExceptionEvent::getId, exceptionId)
                        .eq(ExceptionEvent::getWorkOrderId, id)
                        .eq(ExceptionEvent::getStatus, "CLOSED"));
        if (closed == 0) {
            throw new BusinessException(ErrorCode.EXCEPTION_NOT_CLOSED,
                    "关联异常事件不存在、不属于该工单或尚未关闭");
        }
        order.setStatus("IN_PROGRESS");
        updateById(order);
    }

    @Override
    public void complete(Long id) {
        complete(id, false, null);
    }

    @Override
    public void complete(Long id, boolean force) {
        complete(id, force, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void complete(Long id, boolean force, String serialNosRaw) {
        WorkOrder order = mustGet(id);
        States.assertTransition(States.WORK_ORDER, "工单", order.getStatus(), "COMPLETED");

        List<OperationTask> tasks = tasks(id);
        boolean hasUnfinished = tasks.stream().anyMatch(t -> !"COMPLETED".equals(t.getStatus()));
        if (hasUnfinished) {
            throw new BusinessException(ErrorCode.ORDER_INCOMPLETE);
        }
        // 提前完工（不足额需审批）二期实现
        if (order.getProducedQty().add(order.getScrapQty()).compareTo(order.getPlanQty()) < 0) {
            throw new BusinessException(ErrorCode.QTY_OVERFLOW,
                    "合格数+报废数未达计划数量，不可完工（提前完工需审批，二期实现）");
        }
        assertBackflushSettled(order, force);
        // M66：序列号校验与留痕必须都在状态变更之前。
        // 完工一旦落定，倒冲缺口、谱系、outbox 全跟着走，此时才被 ERP 以「号数不符」拒掉，
        // 就成了「工单已完工、库存没入」的半截状态（只能靠 outbox 重投补救，不该让它发生）
        List<String> serialNos = serialGuard.resolve(order, serialNosRaw);
        serialGuard.record(order, serialNos, serialGuard.materialCodeOf(order.getProductMaterialId()));
        order.setStatus("COMPLETED");
        order.setActualEndTime(LocalDateTime.now());
        updateById(order);
        writeOutbox("WO_COMPLETED", order);
        // 生成成品批次 + 闭合谱系链（trace 模块监听，同一本地事务）
        eventPublisher.publishEvent(new WorkOrderCompletedEvent(this, id, order.getDocNo(),
                "WO-" + order.getDocNo(), order.getProductBatchNo(), order.getProducedQty()));
    }

    /**
     * 倒冲缺口校验（M18）：完工意味着投料结束，缺口不处理就永久锁死。
     * 默认拒绝并点名物料；force=true 放行并双留痕（异常事件 + 备注），与 release 的缺料强制放行同范式。
     */
    private void assertBackflushSettled(WorkOrder order, boolean force) {
        List<BackflushGapCalculator.Gap> gaps = gapCalculator.gaps(order);
        if (gaps.isEmpty()) {
            return;
        }
        String desc = gapCalculator.describe(gaps);
        if (!force) {
            throw new BusinessException(ErrorCode.BACKFLUSH_GAP_ON_COMPLETE,
                    "存在未清倒冲缺口：" + desc + "；请先补领，或强制完工（缺口留痕）");
        }
        ExceptionEvent event = new ExceptionEvent();
        event.setWorkOrderId(order.getId());
        event.setType("BACKFLUSH_GAP_ON_COMPLETE");
        event.setDescription(truncate("强制完工，未清倒冲缺口：" + desc + "，工单 " + order.getDocNo()));
        exceptionEventService.open(event);
        order.setRemark(appendRemark(order.getRemark(), "强制完工，未清倒冲缺口：" + desc));
    }

    /** 备注追加并兜住 500 字列宽：不留痕不行，超长报错也不行 */
    private static String appendRemark(String origin, String extra) {
        String merged = origin == null || origin.isBlank() ? extra : origin + "；" + extra;
        return merged.length() <= 480 ? merged : merged.substring(0, 477) + "...";
    }

    private static String truncate(String value) {
        return value != null && value.length() > 480 ? value.substring(0, 477) + "..." : value;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void close(Long id) {
        WorkOrder order = mustGet(id);
        States.assertTransition(States.WORK_ORDER, "工单", order.getStatus(), "CLOSED");
        // 成品入库与谱系生成：M3/M4 闭环；ERP 回写由 Outbox 消费者完成
        order.setStatus("CLOSED");
        updateById(order);
    }

    @Override
    public WorkOrderSerialSummary serialSummary(Long id) {
        return serialGuard.summary(mustGet(id));
    }

    /** 缺料摘要：只列前 3 条，避免消息过长 */
    private String describeShortage(ShortageCheck check) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (ShortageLine line : check.getLines()) {
            if (line.getShortage() == null || line.getShortage().signum() <= 0) {
                continue;
            }
            if (shown > 0) {
                sb.append("；");
            }
            sb.append(line.getMaterialCode()).append(" 缺 ").append(line.getShortage().stripTrailingZeros().toPlainString());
            if (++shown == 3) {
                break;
            }
        }
        return sb.length() == 0 ? "未知" : sb.toString();
    }

    @Override
    public List<OperationTask> tasks(Long orderId) {
        return taskMapper.selectList(Wrappers.<OperationTask>lambdaQuery()
                .eq(OperationTask::getWorkOrderId, orderId).orderByAsc(OperationTask::getSeq));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public SubOrderResult explodeSubOrders(Long id, boolean replan) {
        WorkOrder root = mustGet(id);
        if (!"CREATED".equals(root.getStatus()) && !"SCHEDULED".equals(root.getStatus())) {
            throw new BusinessException(ErrorCode.WORK_ORDER_STATUS_ERROR,
                    "工单 " + root.getDocNo() + " 当前状态 " + root.getStatus()
                            + "，只有未下达（CREATED/SCHEDULED）的工单可展开子工单");
        }
        if (root.getBomId() == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "工单 " + root.getDocNo() + " 没有关联 BOM，无法展开子工单");
        }
        Bom rootBom = bomService.getById(root.getBomId());
        if (rootBom == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单引用的 BOM 不存在");
        }

        SubOrderResult result = new SubOrderResult();
        result.setRootOrderId(root.getId());
        result.setRootDocNo(root.getDocNo());
        result.setRootPlanQty(root.getPlanQty());
        if (root.getRootOrderId() == null) {
            // 顶层工单把自己记为根，父子树从这一张开始
            root.setRootOrderId(root.getId());
            if (root.getBomLevel() == null) {
                root.setBomLevel(0);
            }
            updateById(root);
        }

        Set<Long> path = new LinkedHashSet<>();
        path.add(root.getProductMaterialId());
        Map<Long, Bom> activeCache = new HashMap<>();
        explodeOrders(rootBom, root.getPlanQty(), 1, root, root, path, replan, result,
                activeCache, new HashMap<>());

        result.setMaxLevel(result.getCreated().stream().mapToInt(SubOrderItem::getBomLevel).max()
                .orElse(result.getReused().stream().mapToInt(SubOrderItem::getBomLevel).max().orElse(0)));
        result.getNotes().add("子工单计划数量按毛需求（不扣现有库存）逐层计算；"
                + "自制/采购按「是否有生效 BOM」判定，采购件不下子工单");
        return result;
    }

    @Override
    public List<WorkOrder> subOrders(Long id) {
        return list(Wrappers.<WorkOrder>lambdaQuery()
                .eq(WorkOrder::getParentOrderId, id)
                .orderByAsc(WorkOrder::getBomLevel)
                .orderByAsc(WorkOrder::getDocNo));
    }

    /** 逐层下探：遇到自制件（有 ACTIVE BOM）就建/复用一张子工单，再以它为父继续 */
    private void explodeOrders(Bom parentBom, BigDecimal parentQty, int level, WorkOrder parent,
                               WorkOrder root, Set<Long> path, boolean replan,
                               SubOrderResult result, Map<Long, Bom> activeCache,
                               Map<Long, Material> materialCache) {
        for (BomLine line : bomLineMapper.selectList(Wrappers.<BomLine>lambdaQuery()
                .eq(BomLine::getBomId, parentBom.getId()).orderByAsc(BomLine::getLineNo))) {
            Long componentId = line.getComponentMaterialId();
            if (path.contains(componentId)) {
                throw new BusinessException(ErrorCode.BOM_CYCLE,
                        "BOM 成环：物料 " + materialCode(componentId, materialCache) + " 在展开路径上重复出现");
            }
            Bom childBom = activeCache.computeIfAbsent(componentId, bomService::findActiveByProduct);
            if (childBom == null) {
                continue; // 采购件不下子工单
            }
            BigDecimal demand = BomQty.demand(line.getQtyPer(), line.getLossRate(),
                    parentQty, parentBom.getBaseQty());
            String code = materialCode(componentId, materialCache);
            if (demand.compareTo(BigDecimal.ZERO) <= 0) {
                result.getSkipped().add(skip(componentId, code, level, "ZERO_QTY", "需求数量为 0"));
                continue;
            }
            Long routingId = resolveRoutingId(childBom);
            if (routingId == null) {
                result.getSkipped().add(skip(componentId, code, level, "NO_ROUTING",
                        "自制件 " + code + " 没有工艺路线，无法建子工单，其下层需求暂不归属"));
                continue;
            }

            WorkOrder child = findActiveSubOrder(parent.getId(), componentId);
            if (child != null) {
                SubOrderItem item = toItem(child, componentId, code);
                if (replan) {
                    if ("CREATED".equals(child.getStatus()) || "SCHEDULED".equals(child.getStatus())) {
                        if (child.getPlanQty().compareTo(demand) != 0) {
                            lambdaUpdate().set(WorkOrder::getPlanQty, demand)
                                    .set(WorkOrder::getBomId, childBom.getId())
                                    .eq(WorkOrder::getId, child.getId()).update();
                            child.setPlanQty(demand);
                            child.setBomId(childBom.getId());
                            item.setPlanQty(demand);
                            item.setAction("updated");
                            result.getUpdated().add(item);
                        } else {
                            item.setAction("reused");
                            result.getReused().add(item);
                        }
                    } else {
                        result.getSkipped().add(skip(componentId, code, level, "ORDER_STARTED",
                                "子工单 " + child.getDocNo() + " 已开工（" + child.getStatus()
                                        + "），不重算数量，请人工调整"));
                    }
                } else {
                    item.setAction("reused");
                    result.getReused().add(item);
                }
            } else {
                child = new WorkOrder();
                child.setProductMaterialId(componentId);
                child.setBomId(childBom.getId());
                child.setRoutingId(routingId);
                child.setPlanQty(demand);
                child.setSourceType("BOM_EXPLODE");
                child.setPriority(parent.getPriority());
                child.setParentOrderId(parent.getId());
                child.setRootOrderId(root.getId());
                child.setBomLevel(level);
                child.setRemark("由 " + parent.getDocNo() + " 按 BOM 展开生成");
                child = create(child);
                SubOrderItem item = toItem(child, componentId, code);
                item.setAction("created");
                result.getCreated().add(item);
            }

            path.add(componentId);
            explodeOrders(childBom, demand, level + 1, child, root, path, replan, result,
                    activeCache, materialCache);
            path.remove(componentId);
        }
    }

    /** 同父同件只允许一张有效子工单；取消的不算 */
    private WorkOrder findActiveSubOrder(Long parentOrderId, Long materialId) {
        return getOne(Wrappers.<WorkOrder>lambdaQuery()
                .eq(WorkOrder::getParentOrderId, parentOrderId)
                .eq(WorkOrder::getProductMaterialId, materialId)
                .ne(WorkOrder::getStatus, "CANCELED")
                .orderByDesc(WorkOrder::getCreatedTime)
                .last("LIMIT 1"), false);
    }

    /** BOM 绑定的路线优先，但必须仍然可用；失效则回退产品当前 ACTIVE 路线 */
    private Long resolveRoutingId(Bom bom) {
        if (bom.getRoutingId() != null) {
            Routing bound = routingMapper.selectById(bom.getRoutingId());
            if (bound != null && !"ARCHIVED".equals(bound.getStatus())) {
                return bound.getId();
            }
        }
        return activeRoutingId(bom.getProductMaterialId());
    }

    private Long activeRoutingId(Long productMaterialId) {
        Routing routing = routingService.findActiveByProduct(productMaterialId);
        return routing == null ? null : routing.getId();
    }

    private String materialCode(Long erpMaterialId, Map<Long, Material> cache) {
        if (!cache.containsKey(erpMaterialId)) {
            cache.put(erpMaterialId, materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                    .eq(Material::getErpMaterialId, erpMaterialId).last("LIMIT 1")));
        }
        Material material = cache.get(erpMaterialId);
        return material == null ? String.valueOf(erpMaterialId) : material.getCode();
    }

    private SubOrderItem toItem(WorkOrder order, Long materialId, String materialCode) {
        SubOrderItem item = new SubOrderItem();
        item.setOrderId(order.getId());
        item.setDocNo(order.getDocNo());
        item.setMaterialId(materialId);
        item.setMaterialCode(materialCode);
        item.setBomLevel(order.getBomLevel());
        item.setPlanQty(order.getPlanQty());
        item.setBomId(order.getBomId());
        item.setRoutingId(order.getRoutingId());
        return item;
    }

    private SubOrderResult.Skip skip(Long materialId, String code, int level, String reason, String message) {
        SubOrderResult.Skip s = new SubOrderResult.Skip();
        s.setMaterialId(materialId);
        s.setMaterialCode(code);
        s.setBomLevel(level);
        s.setReason(reason);
        s.setMessage(message);
        return s;
    }

    private WorkOrder mustGet(Long id) {
        WorkOrder order = getById(id);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return order;
    }

    /** M120：工单已由委外收货入库的数量（wo_subcontract_receipt 汇总，只算 POSTED 行） */
    private java.math.BigDecimal subcontractReceivedQtyOf(Long workOrderId) {
        java.util.List<com.yichen.mes.execution.entity.SubcontractReceipt> records =
                subcontractReceiptMapper.selectList(Wrappers.<com.yichen.mes.execution.entity.SubcontractReceipt>lambdaQuery()
                        .eq(com.yichen.mes.execution.entity.SubcontractReceipt::getWorkOrderId, workOrderId)
                        .eq(com.yichen.mes.execution.entity.SubcontractReceipt::getStatus,
                                com.yichen.mes.execution.entity.SubcontractReceipt.STATUS_POSTED));
        java.math.BigDecimal total = java.math.BigDecimal.ZERO;
        for (com.yichen.mes.execution.entity.SubcontractReceipt record : records) {
            if (record.getQuantity() != null) {
                total = total.add(record.getQuantity());
            }
        }
        return total;
    }

    /** 单号：前缀 + yyyyMMdd + 4 位当日序号。并发重号风险一期可接受，二期换 Redis 自增 */
    private String nextDocNo(String prefix) {
        String head = prefix + LocalDate.now().format(DATE);
        long count = count(Wrappers.<WorkOrder>lambdaQuery().likeRight(WorkOrder::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }

    /** 查询属于该工单的异常事件数量；excludeStatus 非空时排除该状态（如查"非 CLOSED"=0 即全关闭） */
    private long exceptionCount(Long exceptionId, Long workOrderId, String excludeStatus) {
        return exceptionEventMapper.selectCount(
                Wrappers.<ExceptionEvent>lambdaQuery()
                        .eq(ExceptionEvent::getId, exceptionId)
                        .eq(ExceptionEvent::getWorkOrderId, workOrderId)
                        .ne(excludeStatus != null, ExceptionEvent::getStatus, excludeStatus));
    }

    private void writeOutbox(String topic, WorkOrder order) {
        try {
            // 用 LinkedHashMap 而非 Map.of：批次号可为空，Map.of 不接受 null 值
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("orderId", order.getId());
            payload.put("docNo", order.getDocNo());
            payload.put("productMaterialId", order.getProductMaterialId());
            payload.put("productBatchNo", order.getProductBatchNo());
            payload.put("producedQty", order.getProducedQty());
            payload.put("scrapQty", order.getScrapQty());
            if ("WO_COMPLETED".equals(topic)) {
                // 完工入库要带检验结论：ERP 靠它区分合格 / 让步接收 / 不合格 / 未检验
                FinishedGoodsQuality quality = finishedGoodsQualityPort.resolve(order.getId());
                payload.put("qualityStatus", quality.getStatus());
                payload.put("inspectionNo", quality.getInspectionNo());
                // M17：生产日期取「实际完工日期」——批次效期是事实记录，用计划日期会把货架寿命算早；
                // 完工动作在 setStatus(COMPLETED) 之前已写 actualEndTime，历史数据缺失时用当天兜底
                payload.put("completedDate", (order.getActualEndTime() == null
                        ? java.time.LocalDate.now() : order.getActualEndTime().toLocalDate()));
                // M22-A：完工入库按工单实际材料成本定价（ERP 侧除数量算单价）。
                // 成本未归集时不传金额并显式标记，由 ERP 按默认价暂估——不传 0 也不传半截金额
                WorkOrderMaterialCostCalculator.Result cost = materialCostCalculator.evaluate(order);
                payload.put("materialCostAmount", cost.netAmount());
                payload.put("costPending", !cost.complete());
                if (cost.complete()) {
                    log.info("工单 {} 材料成本归集 {}", order.getDocNo(), cost.netAmount().toPlainString());
                } else {
                    log.warn("工单 {} 材料成本未归集：{}", order.getDocNo(), cost.note());
                }
                // M22-C-1：人工与材料分开归集。人工缺失（没填工时 / 没配费率）只记录不阻断——
                // 工时是选填字段，不能因为它把成品卡在库外；补报工时后可以重估补回来
                WorkOrderLaborCostCalculator.Result labor = laborCostCalculator.evaluate(order);
                payload.put("laborCostAmount", labor.hasCost() ? labor.amount() : null);
                payload.put("laborMinutes", labor.minutes());
                if (labor.hasCost()) {
                    log.info("工单 {} {}", order.getDocNo(), labor.note(order.getDocNo()));
                } else {
                    log.warn("工单 {} {}", order.getDocNo(), labor.note(order.getDocNo()));
                }
                // M22-C-2：制造费用按人工基数分摊。附加率默认 0（不分摊），
                // 这样没配费率的环境行为与 C-1 完全一致；费用为 0 时不传字段（传 0 与不传在 ERP 侧等价，但不传更诚实）
                WorkOrderOverheadCalculator.Result overhead =
                        overheadCostCalculator.evaluate(labor.amount());
                payload.put("overheadCostAmount", overhead.hasCost() ? overhead.amount() : null);
                // M66：序列号随完工事件送到 ERP 的开放入库接口（个数已在 complete 里校验过 = 合格数）。
                // 没有号的物料不写这个字段——空串会让下游以为「有号但为空」
                payload.put("serialNos", serialGuard.serialNosOf(order.getId()));
                // M120：末工序委外的成品已由 ERP 委外收货入库，完工入库要按它扣减（=0 时 handler 跳过入库）。
                // 查本地台账而不是问 ERP：收货是同步落台账的，台账就是「已收」的事实，也不该让 ERP 可用性决定完工能不能结。
                payload.put("subcontractReceivedQty", subcontractReceivedQtyOf(order.getId()));
                if (overhead.hasCost()) {
                    log.info("工单 {} {}", order.getDocNo(),
                            overhead.note(labor.amount(), order.getDocNo()));
                }
            }

            OutboxEvent event = new OutboxEvent();
            event.setTopic(topic);
            // M106：事件必须带业务单号，否则对账第一层（单据 ↔ 事件）没有可索引的关联键，
            // Outbox 运维页的 keyword 也只能 payload LIKE，会把 MR...0001 与 MR...0011 一起捞出来
            event.setDocNo(order.getDocNo());
            event.setPayload(objectMapper.writeValueAsString(payload));
            event.setSendStatus("NEW");
            event.setRetryCount(0);
            outboxMapper.insert(event);
        } catch (Exception e) {
            log.error("Outbox 事件序列化失败, orderId={}", order.getId(), e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "Outbox 事件写入失败");
        }
    }
}
