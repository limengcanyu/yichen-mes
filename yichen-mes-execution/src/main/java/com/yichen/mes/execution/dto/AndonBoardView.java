package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安灯看板视图（M32）。
 * <p>
 * 三类数字口径不同，不能混：
 * <ul>
 *   <li>{@code unresponded / processing / escalated}：<b>当前快照</b>（按 status 数），不按今日过滤——</li>
 *   <li>{@code closedToday / mtta / mttr}：按 `created_time` 落在今日的行，MTTA 只算已响应的、
 *       MTTR 只算已关闭的（未响应的行进分母会把平均响应稀释成假的）；</li>
 *   <li>{@code overdue}：未关闭且已超过该类型的 SLA，实时算（与 {@code escalated} 互补：
 *       一个是真相、一个是留痕）。</li>
 * </ul>
 */
@Data
public class AndonBoardView {

    private int unresponded;
    private int processing;
    private int escalated;
    private int overdue;
    private int closedToday;

    /** 今日平均响应分钟（只算有 responded_at 的行），无样本为 null */
    private BigDecimal mttaMinutes;

    /** 今日平均关闭分钟（只算已 CLOSED 的行），无样本为 null */
    private BigDecimal mttrMinutes;

    /** 当前 SLA 配置（类型 → 分钟），供前端显示口径 */
    private Map<String, Integer> slaMinutes = new LinkedHashMap<>();

    /** 未关闭呼叫，等待最久的在前 */
    private List<Call> open = new ArrayList<>();

    /** 今日按类型统计 */
    private List<Group> byType = new ArrayList<>();

    /** 今日按工位统计 */
    private List<Group> byStation = new ArrayList<>();

    @Data
    public static class Call {
        private Long id;
        private String docNo;
        private String type;
        private String typeLabel;
        private String source;
        private String status;
        private Long workOrderId;
        private String workOrderNo;
        private Long operationTaskId;
        private String operationName;
        private Long stationId;
        private String stationName;
        private String description;
        private LocalDateTime createdAt;
        private LocalDateTime respondedAt;
        private LocalDateTime closedAt;
        private String resolution;
        /** 已等待分钟（未关闭算到此刻） */
        private long waitedMinutes;
        /** 超过该类型 SLA */
        private boolean overdue;
    }

    @Data
    public static class Group {
        /** 类型码或工位 id 的展示键 */
        private String key;
        private String label;
        private int calls;
        private int closed;
        /** 组内已响应行的平均响应分钟，无样本为 null */
        private BigDecimal avgRespondMinutes;
    }
}
