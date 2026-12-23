package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.Equipment;

public interface EquipmentService extends IService<Equipment> {

    /**
     * 更新设备（M36-B）。
     *
     * <p>为什么要单独一个方法：{@code updateById} 会跳过 null 字段（坑 16），
     * 页面上「清空工作日历」传 {@code calendarId=null} 会被静默忽略——与工位绑日历同一个 bug，
     * 这里显式补一次 {@code set(calendar_id, null)}。
     */
    void updateEquipment(Equipment equipment);
}
