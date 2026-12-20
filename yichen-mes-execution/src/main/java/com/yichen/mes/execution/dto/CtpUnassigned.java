package com.yichen.mes.execution.dto;

import lombok.Data;

/** CTP 里定位不到资源的工序（不能静默丢，否则以为排得下） */
@Data
public class CtpUnassigned {

    private Integer seq;

    private String operationName;

    private String stationType;

    /** NO_STATION_TYPE / NO_AVAILABLE_STATION / NO_CAPACITY */
    private String reason;

    private long minutes;
}
