package com.yichen.mes.execution.dto;

import lombok.Data;

/** 本次查询用的窗口（页面要显示「窗口内给不出日期」才有意义） */
@Data
public class AtpHorizon {

    private int atpDays;

    private int ctpDays;
}
