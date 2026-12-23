package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.Equipment;

import java.math.BigDecimal;

public interface EquipmentService extends IService<Equipment> {

    /** 创建设备（M37 起带目标校验；编码唯一性由调用方保证）。 */
    Equipment createEquipment(Equipment equipment);

    /**
     * 更新设备（M36-B / M37）。
     *
     * <p>为什么要单独一个方法：{@code updateById} 会跳过 null 字段（坑 16），
     * 页面上「清空工作日历 / 清空目标」传 {@code null} 会被静默忽略——与工位绑日历同一个 bug，
     * 这里显式补 {@code set(col, null)}。
     *
     * <p><b>语义：全量更新，{@code calendarId} / {@code oeeTarget} / {@code availabilityTarget} 传 null 即清空。</b>
     * 调用方（含测试）必须像页面那样「先 {@code getById} 读回整行，再改要改的字段」；
     * 只带 id + 新目标值的裸实体会顺手把日历绑定清掉（M37 踩过，症状是趋势/报表突然退回兜底 480 分钟班次）。
     * 反过来也不要把这三个字段改成「null 表示不改」——那样页面上就再也清不掉目标与日历。
     */
    void updateEquipment(Equipment equipment);

    /**
     * 目标值校验（M37）：百分比语义，空=未设目标，非空必须落在 (0, 100]。
     *
     * <p>放在服务层而不是 Controller：采集侧 {@code updateById} 也会写设备，校验只约束「人改主数据」这条路径。
     */
    void validateTarget(BigDecimal oeeTarget, BigDecimal availabilityTarget);
}
