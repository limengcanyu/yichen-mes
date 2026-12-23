package com.yichen.mes.common;

/**
 * 停机原因分类：ISO 22400-2 六大损失 + 一个 MES 现实需要的外部因素。
 *
 * <p>放在 common 是因为 collector（维护原因主数据）与 report（损失瀑布/帕累托）都要用，
 * 各写一份标签字典必然出现「同一个 code 两个中文名」（AGENTS 坑 61 的字典重复问题）。
 */
public enum LossCategory {

    /** 设备故障：主轴、伺服、液压、刀具破损等 */
    EQUIP_FAILURE("设备故障"),
    /** 换型调整：换模、换刀、首件调试 */
    SETUP_ADJUST("换型调整"),
    /** 小停空转：卡料、短暂堵塞、传感器误触发 */
    IDLE_MINOR("小停空转"),
    /** 降速损失：实际节拍慢于标准节拍（不是停机） */
    SPEED_LOSS("降速损失"),
    /** 质量缺陷：返工、报废造成的有效产出损失（不是停机） */
    QUALITY_LOSS("质量缺陷"),
    /** 试车首件：开机预热、首件确认 */
    STARTUP_LOSS("试车首件"),
    /** 外部因素：缺料、无订单、待检、休息交接班（不算设备侧损失） */
    EXTERNAL("外部因素");

    private final String label;

    LossCategory(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 是否是合法的分类编码（保存主数据时校验） */
    public static boolean isValid(String code) {
        if (code == null) {
            return false;
        }
        for (LossCategory c : values()) {
            if (c.name().equals(code)) {
                return true;
            }
        }
        return false;
    }

    /** 中文名；未知编码原样返回，null 归「未分类」（绝不猜成设备故障） */
    public static String labelOf(String code) {
        if (code == null || code.isBlank()) {
            return "未分类";
        }
        for (LossCategory c : values()) {
            if (c.name().equals(code)) {
                return c.label;
            }
        }
        return code;
    }

    /** 设备侧损失（帕累托里与「外部因素」分开汇总） */
    public static boolean isEquipmentSide(String code) {
        return code != null && !EXTERNAL.name().equals(code);
    }
}
