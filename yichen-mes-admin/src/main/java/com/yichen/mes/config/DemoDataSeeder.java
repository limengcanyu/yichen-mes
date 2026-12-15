package com.yichen.mes.config;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.Factory;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.OperationStep;
import com.yichen.mes.base.entity.ProductionLine;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.entity.Workshop;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.FactoryService;
import com.yichen.mes.base.service.OperationService;
import com.yichen.mes.base.service.OperationStepService;
import com.yichen.mes.base.service.ProductionLineService;
import com.yichen.mes.base.service.RoutingService;
import com.yichen.mes.base.service.StationService;
import com.yichen.mes.base.service.WorkshopService;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.quality.dto.ItemRequest;
import com.yichen.mes.quality.dto.JudgeRequest;
import com.yichen.mes.quality.entity.InspectionPlan;
import com.yichen.mes.quality.service.InspectionService;
import com.yichen.mes.quality.service.impl.InspectionPlanService;
import com.yichen.mes.trace.dto.BatchCreateRequest;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.service.BatchService;
import com.yichen.mes.trace.service.TraceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M5 Demo 数据播种器。
 *
 * <p>通过真实 Service 走完整业务闭环（而非直接塞库），保证工厂模型、工艺路线、
 * 工单执行、质量检验、批次追溯的数据状态与生产环境一致。幂等：按厂区编码
 * {@code DEMO-F01} 判断，已播种则跳过，可安全重复调用。
 *
 * <p>数据场景：机加工车间「华兴精密」生产「精密传动轴」，三道工序
 * （下料 → 精车(必检) → 磨削），计划 100 件，精车报废 2 件，最终产出 98 件。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DemoDataSeeder {

    /** Demo 厂区编码，用作幂等标记 */
    public static final String DEMO_FACTORY_CODE = "DEMO-F01";
    /** Demo 物料编码（成品） */
    public static final String FG_MATERIAL_CODE = "FG-SHAFT-001";
    /** Demo 物料编码（原材料） */
    public static final String RM_MATERIAL_CODE = "RM-STEEL-40CR";
    /** Demo SPC 分析项（精车外圆尺寸） */
    public static final String SPC_ITEM_NAME = "外圆尺寸";

    private final FactoryService factoryService;
    private final WorkshopService workshopService;
    private final ProductionLineService lineService;
    private final StationService stationService;
    private final EquipmentService equipmentService;
    private final RoutingService routingService;
    private final OperationService operationService;
    private final OperationStepService stepService;

    private final WorkOrderService workOrderService;
    private final OperationTaskService taskService;
    private final ExceptionEventService exceptionEventService;

    private final InspectionPlanService planService;
    private final InspectionService inspectionService;

    private final BatchService batchService;
    private final TraceService traceService;

    /** 仅用于给历史工单/检验单回填时间戳，让趋势与 SPC 有可看的时间分布 */
    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 播种 demo 数据。
     *
     * @param tenantId 数据归属租户；生产默认 1，测试可传独立租户以隔离
     * @return 播种结果（含各聚合根 ID，供验证/前端使用）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> seed(long tenantId) {
        TenantContext.setTenantId(tenantId);
        try {
            long exists = factoryService.count(Wrappers.<Factory>lambdaQuery()
                    .eq(Factory::getCode, DEMO_FACTORY_CODE));
            if (exists > 0) {
                log.info("Demo 数据已存在（租户 {}），跳过播种", tenantId);
                return Map.of("seeded", false, "tenantId", tenantId);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("seeded", true);
            result.put("tenantId", tenantId);

            // 1) 工厂建模：厂区 → 车间 → 产线 → 工位 → 设备
            Long factoryId = seedFactoryModel(result);

            // 2) 工艺路线：3 道工序（精车必检）+ 作业步骤，ACTIVATE
            Long routingId = seedRouting(result);

            // 3) 质量检验计划
            Long planId = seedInspectionPlan();

            // 4) 来料批次：40Cr 圆钢 120 支
            Batch rawBatch = seedRawBatch(result);

            // 5) 工单一：完整闭环（创建→排程→下达→投料→三工序→完工→关闭）
            seedCompletedOrder(routingId, planId, rawBatch, result);

            // 6) 工单二：在制状态（供 PDA 待办演示）
            seedWipOrder(routingId, result);

            // 7) 近 7 天历史工单：产量趋势 / OEE / 计划达成率的数据基础
            seedHistory(routingId, planId, result);

            // 8) 追溯谱系快照
            result.put("traceGraphBatchId", rawBatch.getId());
            log.info("Demo 数据播种完成（租户 {}）: {}", tenantId, result);
            return result;
        } finally {
            TenantContext.clear();
        }
    }

    /** 工厂模型：厂区→车间→产线→3 工位→2 设备 */
    private Long seedFactoryModel(Map<String, Object> result) {
        Factory factory = new Factory();
        factory.setCode(DEMO_FACTORY_CODE);
        factory.setName("华兴精密·一号厂区");
        factory.setAddress("深圳市宝安区松岗街道工业路 18 号");
        factoryService.save(factory);
        Long factoryId = factory.getId();

        Workshop workshop = new Workshop();
        workshop.setFactoryId(factoryId);
        workshop.setCode("DEMO-W01");
        workshop.setName("机加工车间");
        workshopService.save(workshop);
        Long workshopId = workshop.getId();

        ProductionLine line = new ProductionLine();
        line.setWorkshopId(workshopId);
        line.setCode("DEMO-L01");
        line.setName("传动轴生产线");
        line.setCapacityPerHour(new BigDecimal("40"));
        lineService.save(line);
        Long lineId = line.getId();

        Station cut = station(lineId, "DEMO-S10", "下料工位", "PROCESS", false);
        Station turn = station(lineId, "DEMO-S20", "精车工位", "PROCESS", true);
        Station inspect = station(lineId, "DEMO-S30", "终检工位", "INSPECT", true);

        equipment("DEMO-E01", "CNC 车床 CK6140", turn.getId(), "CK6140", "沈阳机床");
        equipment("DEMO-E02", "外圆磨床 M1432", inspect.getId(), "M1432", "上海机床");

        result.put("factoryId", factoryId);
        result.put("workshopId", workshopId);
        result.put("lineId", lineId);
        result.put("stationIds", List.of(cut.getId(), turn.getId(), inspect.getId()));
        return factoryId;
    }

    private Station station(Long lineId, String code, String name, String type, boolean key) {
        Station s = new Station();
        s.setLineId(lineId);
        s.setCode(code);
        s.setName(name);
        s.setStationType(type);
        s.setIsKeyStation(key);
        s.setStatus("IDLE");
        stationService.save(s);
        return s;
    }

    private void equipment(String code, String name, Long stationId, String model, String vendor) {
        Equipment e = new Equipment();
        e.setCode(code);
        e.setName(name);
        e.setStationId(stationId);
        e.setModel(model);
        e.setVendor(vendor);
        e.setStatus("IDLE");
        equipmentService.save(e);
    }

    /** 工艺路线：下料(10) → 精车(20,必检) → 磨削(30) */
    private Long seedRouting(Map<String, Object> result) {
        Routing routing = new Routing();
        routing.setCode("DEMO-RT-SHAFT");
        routing.setName("精密传动轴加工工艺");
        routing.setRouteVersion("1.0");
        routing.setProductMaterialId(1001L);
        routing.setStatus("ACTIVE");
        routingService.save(routing);
        Long routingId = routing.getId();

        operation(routingId, 10, "DEMO-OP-10", "下料", "PROCESS",
                new BigDecimal("0.8"), false, false, "按 100 件计划下料，留 2mm 加工余量");
        operation(routingId, 20, "DEMO-OP-20", "精车", "PROCESS",
                new BigDecimal("2.5"), true, true, "精车外圆至 φ40±0.02，关键尺寸必检");
        Long grindOpId = operation(routingId, 30, "DEMO-OP-30", "磨削", "PROCESS",
                new BigDecimal("1.5"), false, false, "外圆磨削至 Ra0.8");

        // 作业步骤（挂在磨削工序，演示扫码与参数规格）
        OperationStep step = new OperationStep();
        step.setOperationId(grindOpId);
        step.setSeq(10);
        step.setInstruction("装夹工件，校表找正，砂轮修整后分三次走刀");
        step.setIsScanRequired(true);
        step.setParamSpec("{\"feed\":\"0.05mm\",\"speed\":\"1500rpm\"}");
        stepService.save(step);

        result.put("routingId", routingId);
        return routingId;
    }

    private Long operation(Long routingId, int seq, String code, String name, String stationType,
                           BigDecimal stdMinutes, boolean key, boolean inspectionRequired,
                           String instruction) {
        Operation op = new Operation();
        op.setRoutingId(routingId);
        op.setSeq(seq);
        op.setCode(code);
        op.setName(name);
        op.setStationType(stationType);
        op.setStdMinutes(stdMinutes);
        op.setIsKeyOperation(key);
        op.setInspectionRequired(inspectionRequired);
        op.setWorkInstruction(instruction);
        operationService.save(op);
        return op.getId();
    }

    /** 检验计划（终检），供必检工序使用 */
    private Long seedInspectionPlan() {
        InspectionPlan plan = new InspectionPlan();
        plan.setCode("DEMO-PLAN-FINAL");
        plan.setName("传动轴终检计划");
        plan.setInspectionType("FINAL");
        plan.setSampleRule("全检");
        planService.create(plan);
        return plan.getId();
    }

    /** 来料批次：40Cr 圆钢 120 支 */
    private Batch seedRawBatch(Map<String, Object> result) {
        BatchCreateRequest req = new BatchCreateRequest();
        req.setMaterialCode(RM_MATERIAL_CODE);
        req.setMaterialId(2001L);
        req.setBatchType("INCOMING");
        req.setQty(new BigDecimal("120"));
        req.setSupplierId(3001L);
        req.setSourceOrderNo("PO-DEMO-2026-001");
        Batch batch = batchService.create(req);
        result.put("rawBatchId", batch.getId());
        result.put("rawBatchNo", batch.getBatchNo());
        return batch;
    }

    /** 工单一：完整闭环，计划 100，精车报废 2，产出 98 */
    private void seedCompletedOrder(Long routingId, Long planId, Batch rawBatch,
                                    Map<String, Object> result) {
        WorkOrder order = new WorkOrder();
        order.setRoutingId(routingId);
        order.setPlanQty(new BigDecimal("100"));
        order.setSourceOrderNo("SO-DEMO-2026-001");
        order.setSourceType("ERP");
        order.setProductMaterialId(1001L);
        order.setPriority(3);
        // 计划时间窗：今日 08:00 计划开工、18:00 计划完工（用于计划达成率口径）
        order.setPlanStartTime(java.time.LocalDate.now().atTime(8, 0));
        order.setPlanEndTime(java.time.LocalDate.now().atTime(18, 0));
        WorkOrder created = workOrderService.create(order);
        Long orderId = created.getId();
        workOrderService.schedule(orderId);
        List<OperationTask> tasks = workOrderService.release(orderId);

        // 齐套锁定 → 投料：从来料批次消耗 100，关联首工序（谱系边 output 暂空，完工时闭合到成品批次）
        batchService.lock(rawBatch.getId());
        ConsumeRequest consume = new ConsumeRequest();
        consume.setBatchId(rawBatch.getId());
        consume.setQty(new BigDecimal("100"));
        consume.setWorkOrderId(orderId);
        consume.setOperationTaskId(tasks.get(0).getId());
        batchService.consume(consume);

        // 工序 10 下料：合格 100
        runTask(tasks.get(0), new BigDecimal("100"), BigDecimal.ZERO, null);

        // 工序 20 精车（必检）：合格 98 + 报废 2，完工前检验 PASS
        OperationTask turn = tasks.get(1);
        runTask(turn, new BigDecimal("98"), new BigDecimal("2"), planId);

        // 工序 30 磨削：计划级联为 98，合格 98
        runTask(tasks.get(2), new BigDecimal("98"), BigDecimal.ZERO, null);

        // 工单完工 → 监听器生成成品批次 + 闭合谱系；随后关闭
        workOrderService.complete(orderId);
        workOrderService.close(orderId);

        List<Batch> products = batchService.list(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getWorkOrderId, orderId).eq(Batch::getBatchType, "PRODUCT"));
        result.put("completedOrderId", orderId);
        result.put("completedOrderDocNo", created.getDocNo());
        result.put("producedQty", workOrderService.getById(orderId).getProducedQty());
        result.put("productBatchId", products.isEmpty() ? null : products.get(0).getId());
    }

    /** 工单二：在制，首工序已开工待报工（PDA 待办演示） */
    private void seedWipOrder(Long routingId, Map<String, Object> result) {
        WorkOrder order = new WorkOrder();
        order.setRoutingId(routingId);
        order.setPlanQty(new BigDecimal("50"));
        order.setSourceOrderNo("SO-DEMO-2026-002");
        order.setSourceType("MANUAL");
        order.setProductMaterialId(1001L);
        order.setPriority(5);
        WorkOrder created = workOrderService.create(order);
        Long orderId = created.getId();
        workOrderService.schedule(orderId);
        List<OperationTask> tasks = workOrderService.release(orderId);
        taskService.dispatch(tasks.get(0).getId(), null, null, null);
        taskService.start(tasks.get(0).getId());

        result.put("wipOrderId", orderId);
        result.put("wipOrderDocNo", created.getDocNo());
        result.put("wipTaskId", tasks.get(0).getId());
    }

    /** 派工→开工→报工→（可选检验）→工序完工 */
    private void runTask(OperationTask task, BigDecimal qualified, BigDecimal scrap, Long planId) {
        runTask(task, qualified, scrap, planId, null);
    }

    private void runTask(OperationTask task, BigDecimal qualified, BigDecimal scrap, Long planId,
                         String measuredValue) {
        Long tid = task.getId();
        taskService.dispatch(tid, null, null, null);
        taskService.start(tid);

        ReportRequest report = new ReportRequest();
        report.setQualifiedQty(qualified);
        report.setScrapQty(scrap);
        report.setWorkMinutes(workMinutesFor(task, qualified.add(scrap)));
        report.setClientRef("demo-" + tid);
        taskService.report(tid, report);

        // 必检工序：完工前执行检验单 PASS + CONFIRMED
        if (planId != null) {
            long ioId = seedPassedInspection(planId, tid, measuredValue);
            log.debug("Demo 检验单 {} 已确认 PASS", ioId);
        }
        taskService.completeTask(tid);
    }

    /**
     * 实际工时（分钟）= 标准工时 × 数量 × 1.15。
     * 取 1.15 系数是为了让 OEE 性能率落在 ~87%，符合真实车间有换刀、测量、待机的常态，
     * 而不是把标准工时直接当成实际工时（那样性能率恒为 100%，指标失去意义）。
     */
    private int workMinutesFor(OperationTask task, BigDecimal qty) {
        Operation op = operationService.getById(task.getOperationId());
        BigDecimal std = op == null || op.getStdMinutes() == null ? BigDecimal.ONE : op.getStdMinutes();
        return qty.multiply(std).multiply(new BigDecimal("1.15"))
                .setScale(0, RoundingMode.CEILING).intValue();
    }

    /** 建检验单并判 PASS + 确认，返回检验单 ID */
    private long seedPassedInspection(Long planId, Long taskId, String measuredValue) {
        var io = inspectionService.create(planId, null, taskId, null, new BigDecimal("5"), "9001");
        inspectionService.start(io.getId());
        ItemRequest item = new ItemRequest();
        item.setItemName(SPC_ITEM_NAME);
        item.setSpec("φ40±0.02");
        item.setMeasuredValue(measuredValue == null ? "40.01" : measuredValue);
        item.setUpper(new BigDecimal("40.02"));
        item.setLower(new BigDecimal("39.98"));
        item.setUnit("mm");
        item.setJudgement("OK");
        inspectionService.recordItems(io.getId(), List.of(item));
        inspectionService.judge(io.getId(), new JudgeRequest()); // 全 OK → PASS
        inspectionService.confirm(io.getId(), 9002L);            // 审核人 ≠ 检验人 9001
        return io.getId();
    }

    /**
     * 近 7 天历史工单：为看板趋势、OEE、计划达成率、SPC 提供时间分布。
     *
     * <p>业务数据仍走真实 Service 生成，只在最后回填时间戳（started_at / finished_at /
     * reported_at / plan_end_time），否则所有记录都落在"现在"，趋势图只会有一个点。
     * 其中 2 单计划交期早于实际完工（用于演示达成率 < 100%），1 单登记了 120 分钟设备故障停机。
     */
    private void seedHistory(Long routingId, Long planId, Map<String, Object> result) {
        int[] plans = {80, 120, 90, 110, 100, 70, 95};
        int[] scraps = {1, 0, 3, 1, 0, 2, 1};
        String[] measured = {"40.004", "39.998", "40.007", "39.996", "40.005", "40.009", "40.002"};
        long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();
        List<Long> orderIds = new java.util.ArrayList<>();

        for (int i = 0; i < plans.length; i++) {
            LocalDate day = LocalDate.now().minusDays(plans.length - i);
            WorkOrder order = new WorkOrder();
            order.setRoutingId(routingId);
            order.setPlanQty(BigDecimal.valueOf(plans[i]));
            order.setSourceOrderNo("SO-HIST-2026-" + (i + 1));
            order.setSourceType("ERP");
            order.setProductMaterialId(1001L);
            order.setPriority(5);
            WorkOrder created = workOrderService.create(order);
            Long orderId = created.getId();
            orderIds.add(orderId);

            workOrderService.schedule(orderId);
            List<OperationTask> tasks = workOrderService.release(orderId);
            BigDecimal planQty = BigDecimal.valueOf(plans[i]);
            BigDecimal scrapQty = BigDecimal.valueOf(scraps[i]);
            BigDecimal goodQty = planQty.subtract(scrapQty);

            runTask(tasks.get(0), planQty, BigDecimal.ZERO, null);
            runTask(tasks.get(1), goodQty, scrapQty, planId, measured[i]);
            runTask(tasks.get(2), goodQty, BigDecimal.ZERO, null);

            workOrderService.complete(orderId);
            workOrderService.close(orderId);

            // 设备故障停机：6 天前那单的精车工序停了 2 小时（进 OEE 可用性损失）
            Long downtimeTaskId = null;
            long downtimeMinutes = 0;
            if (i == 1) {
                Long turnTaskId = tasks.get(1).getId();
                ExceptionEvent ev = new ExceptionEvent();
                ev.setWorkOrderId(orderId);
                ev.setOperationTaskId(turnTaskId);
                ev.setType("EQUIPMENT_DOWN");
                ev.setDescription("CNC 车床液压卡盘压力不足，停机检修");
                ExceptionEvent opened = exceptionEventService.open(ev);
                exceptionEventService.process(opened.getId());
                exceptionEventService.close(opened.getId(), "更换液压密封圈，压力恢复至 6.5MPa");
                downtimeTaskId = turnTaskId;
                downtimeMinutes = 120;
            }

            // 回填时间：08:00 开工，12:00 / 16:30 / 17:30 三序收工
            LocalDateTime d0 = day.atTime(8, 0);
            LocalDateTime d1 = day.atTime(12, 0);
            LocalDateTime d2 = day.atTime(16, 30);
            LocalDateTime d3 = day.atTime(17, 30);
            boolean late = (i == 2 || i == 5);
            LocalDateTime planEnd = late ? d3.minusMinutes(90) : d3.plusMinutes(60);

            jdbc.update("""
                            UPDATE wo_order SET plan_start_time = :ps, plan_end_time = :pe,
                                   actual_start_time = :as, actual_end_time = :af
                            WHERE id = :id AND tenant_id = :tenantId
                            """,
                    new MapSqlParameterSource("id", orderId).addValue("tenantId", tenantId)
                            .addValue("ps", d0).addValue("pe", planEnd).addValue("as", d0).addValue("af", d3));

            LocalDateTime[] starts = {d0, d1, d2};
            LocalDateTime[] ends = {d1, d2, d3};
            for (int k = 0; k < tasks.size(); k++) {
                Long taskId = tasks.get(k).getId();
                jdbc.update("UPDATE wo_operation_task SET started_at = :s, finished_at = :f "
                                + "WHERE id = :id AND tenant_id = :tenantId",
                        new MapSqlParameterSource("id", taskId).addValue("tenantId", tenantId)
                                .addValue("s", starts[k]).addValue("f", ends[k]));
                jdbc.update("UPDATE wo_work_report SET reported_at = :r "
                                + "WHERE operation_task_id = :id AND tenant_id = :tenantId",
                        new MapSqlParameterSource("id", taskId).addValue("tenantId", tenantId)
                                .addValue("r", ends[k].minusMinutes(5)));
                jdbc.update("UPDATE qa_inspection_order SET inspected_at = :r "
                                + "WHERE operation_task_id = :id AND tenant_id = :tenantId",
                        new MapSqlParameterSource("id", taskId).addValue("tenantId", tenantId)
                                .addValue("r", ends[k].minusMinutes(20)));
            }
            if (downtimeTaskId != null) {
                jdbc.update("UPDATE wo_exception_event SET created_time = :s, closed_at = :e "
                                + "WHERE operation_task_id = :id AND tenant_id = :tenantId",
                        new MapSqlParameterSource("id", downtimeTaskId).addValue("tenantId", tenantId)
                                .addValue("s", d1.plusMinutes(30))
                                .addValue("e", d1.plusMinutes(30 + (int) downtimeMinutes)));
            }
        }
        result.put("historyOrderIds", orderIds);
    }
}
