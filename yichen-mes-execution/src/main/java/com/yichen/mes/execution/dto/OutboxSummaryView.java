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

    /**
     * 总数分布。M122 起是五态：{@code ignored} 是「撤销本地单据」后的归档态，
     * 语义上不是「待处理」——页面的待处理计数必须把它排除，否则撤销完数字还在。
     */
    @Data
    public static class Total {
        private int dead;
        private int failed;
        private int pending;
        private int sent;
        private int ignored;
    }

    /** 单个主题的四态分布 */
    @Data
    public static class TopicStat {
        private String topic;
        private int dead;
        private int failed;
        private int pending;
        private int sent;
        /** M122：已撤销本地单据的归档数 */
        private int ignored;
        /** 该主题最早一条死信的创建时间；没有死信时为 null（告诉运维「这个问题挂了多久」） */
        private LocalDateTime earliestDeadTime;
    }
}
