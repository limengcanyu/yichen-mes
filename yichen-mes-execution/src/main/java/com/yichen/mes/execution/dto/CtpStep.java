package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 一道工序排进了哪几天 */
@Data
public class CtpStep {

    private Integer seq;

    private String name;

    private String stationType;

    private List<CtpSlice> slices = new ArrayList<>();
}
