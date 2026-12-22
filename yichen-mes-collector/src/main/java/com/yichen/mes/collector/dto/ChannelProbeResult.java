package com.yichen.mes.collector.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 通道测试/立即采集的可读结果：逐点原值、换算值、单点错误 */
@Data
public class ChannelProbeResult {

    private Long channelId;

    private boolean ok;

    private String message;

    private List<PointProbe> points = new ArrayList<>();

    /** 立即采集时才有：本次写入的信号结果条数 */
    private Integer signalCount;

    @Data
    public static class PointProbe {
        private Long pointId;
        private String name;
        private String address;
        private String semantic;
        /** 协议读到的原始值 */
        private String raw;
        /** 换算/映射后（COUNT/SCRAP 是件数，STATE 是状态码） */
        private String value;
        private String error;
    }
}
