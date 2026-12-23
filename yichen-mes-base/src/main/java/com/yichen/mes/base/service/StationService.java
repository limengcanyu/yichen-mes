package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.Station;

public interface StationService extends IService<Station> {

    /**
     * 整行更新：{@code calendarId} 传 null 表示解绑回默认日历。
     *
     * <p>{@code updateById} 会跳过 null，所以「清空日历」必须在这里显式 set 一次——
     * 否则页面上取消绑定永远不生效（M36-A 起工位绑错日历要靠这一步退回去）。
     * 注意 {@code capacity} 是另一套语义（null = 不修改），不要顺手统一。
     */
    boolean updateStation(Station entity);
}
