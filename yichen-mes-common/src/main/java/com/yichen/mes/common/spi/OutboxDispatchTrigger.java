package com.yichen.mes.common.spi;

/**
 * Outbox 投递触发 SPI（M110）。
 *
 * <p>为什么放在 common：运维接口在 {@code yichen-mes-execution}（OutboxOpsService），
 * 真正的投递器 {@code OutboxDispatcher} 在 {@code yichen-mes-openapi}，而依赖方向是
 * openapi → execution，execution 看不到 openapi 的类。用一个可选 SPI 让 execution
 * 在「重推后同步投递一轮」时把这件事委托给「谁实现了它」，既不动依赖方向，
 * 又能在切片测试里换成记录型替身。
 *
 * <p>「同步投递并拿回执」不能用 Spring 事件替代：事件发布拿不到「本轮处理了几条」，
 * 而页面必须能立刻告诉用户「推成功了没有」（M108 的教训，见 AGENTS 坑 161）。
 */
public interface OutboxDispatchTrigger {

    /**
     * 同步触发一轮投递。
     *
     * @return 本轮成功投递条数；实现方必须自行保存并恢复调用方的租户上下文
     */
    int triggerOnce();

    /**
     * 该主题是否有消费者。
     *
     * <p>没有消费者的主题即使被重置为 NEW 也永远不会被推走，只会永久停在「待投递」——
     * 重推前必须问一句，否则界面显示「已重置 3 条」，用户等一天也等不到结果。
     */
    boolean supports(String topic);
}
