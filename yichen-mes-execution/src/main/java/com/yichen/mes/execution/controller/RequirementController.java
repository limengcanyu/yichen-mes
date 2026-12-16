package com.yichen.mes.execution.controller;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.RequisitionPushRequest;
import com.yichen.mes.execution.dto.RequisitionPushResponse;
import com.yichen.mes.execution.dto.RequirementResult;
import com.yichen.mes.execution.entity.PurchaseRequisitionPush;
import com.yichen.mes.execution.service.PurchaseRequisitionPushService;
import com.yichen.mes.execution.service.RequirementPlanService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/** 计划接口：跨工单净需求汇总
 *  对标 SAP MD04 的库存/需求清单，路径 /api/v1/execution/requirements */
@RestController
@RequestMapping("/api/v1/execution/requirements")
@RequiredArgsConstructor
public class RequirementController {

    private static final DateTimeFormatter DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RequirementPlanService service;
    private final PurchaseRequisitionPushService pushService;

    @GetMapping
    public Result<RequirementResult> plan(
            @RequestParam(required = false) List<String> statuses,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "false") boolean onlyShortage) {
        return Result.ok(service.plan(statuses, parse(from, false), parse(to, true), onlyShortage));
    }

    /** 生成请购单：把当前筛选下的净需求推成 ERP 采购申请（对标 SAP MD04 → PR） */
    @PostMapping("/push")
    @PreAuthorize("hasAuthority('exe:requirement:push')")
    public Result<RequisitionPushResponse> push(@RequestBody RequisitionPushRequest req) {
        PurchaseRequisitionPushService.PushOutcome outcome = pushService.push(
                req.getStatuses(), parse(req.getFrom(), false), parse(req.getTo(), true),
                req.getOnlyShortage() == null || req.getOnlyShortage(),
                req.getPushNo(), req.getRemark());
        RequisitionPushResponse response = new RequisitionPushResponse();
        response.setDocNo(outcome.result().getExternalNo());
        response.setErpBizNo(outcome.result().getBizNo());
        response.setStatus(outcome.result().getStatus());
        response.setLineCount(outcome.result().getLineCount());
        response.setTotalAmount(outcome.result().getTotalAmount());
        response.setIdempotent(outcome.result().getIdempotent());
        response.setPayloadJson(outcome.payloadJson());
        return Result.ok(response);
    }

    /** 最近的推送记录（页面「最近的推送」） */
    @GetMapping("/pushes")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<List<PurchaseRequisitionPush>> pushes(@RequestParam(defaultValue = "10") int limit,
                                                        @RequestParam(defaultValue = "false") boolean withErp) {
        return Result.ok(pushService.recent(limit, withErp));
    }

    /** 日期两种写法都收：`2026-12-16`（按天）与 `2026-12-16 08:00:00`；空串当没传 */
    private LocalDateTime parse(String text, boolean endOfDay) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String value = text.trim();
        try {
            if (value.length() == 10) {
                LocalDate date = LocalDate.parse(value);
                return endOfDay ? date.atTime(LocalTime.of(23, 59, 59)) : date.atStartOfDay();
            }
            return LocalDateTime.parse(value.length() > 19 ? value.substring(0, 19) : value, DATE_TIME);
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "时间格式应为 yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss");
        }
    }
}
