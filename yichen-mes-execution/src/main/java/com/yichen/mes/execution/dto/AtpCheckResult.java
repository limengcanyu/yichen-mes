package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 交期承诺整批结果 */
@Data
public class AtpCheckResult {

    private String mode;

    private AtpHorizon horizon;

    private List<AtpLineResult> lines = new ArrayList<>();

    private List<String> notes = new ArrayList<>();
}
