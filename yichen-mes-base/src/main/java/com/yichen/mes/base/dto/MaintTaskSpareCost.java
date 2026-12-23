package com.yichen.mes.base.dto;

import java.math.BigDecimal;

/** 保养任务的备件成本聚合行（M40，派生值不落列） */
public record MaintTaskSpareCost(Long taskId, BigDecimal amount) {
}
