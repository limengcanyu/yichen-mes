package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Outbox 死信汇总（M110）：一次请求拿到「四态总数 + 按主题透视」，兼作主题下拉的字典。
 *
 * <p>为什么不让前端拉全量列表自己数：死信往往分散在多个主题、多个单号上，
 * 前端数出来的数还要受分页影响；而且「主题下拉里该有哪些主题」必须是后端说了算
 * （写死常量会漏掉新增主题，M110 之前的下拉就漏了 INSPECTION_DECIDED）。
 */
@Data
public class OutboxSummaryView {

    private Total total = new Total();

    private List<TopicStat> topics = new ArrayList<>();

    /** 四态总数 */
    @Data
    public static class Total {
        private int dead;
        private int failed;
        private int pending;
        private int sent;
    }

    /** 单个主题的四态分布 */
    @Data
    public static class TopicStat {
        private String topic;
        private int dead;
        private int failed;
        private int pending;
        private int sent;
        /** 该主题最早一条死信的创建时间；没有死信时为 null（告诉运维「这个问题挂了多久」） */
        private LocalDateTime earliestDeadTime;
    }
}
