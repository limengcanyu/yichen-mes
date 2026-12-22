package com.yichen.mes.collector.service;

import com.yichen.mes.collector.dto.ChannelProbeResult;
import com.yichen.mes.collector.dto.ChannelRequest;
import com.yichen.mes.collector.dto.ChannelView;
import com.yichen.mes.collector.dto.PointRequest;
import com.yichen.mes.collector.dto.PointView;

import java.util.List;

/** 采集通道与点位的管理（通道只管怎么读，点位管读什么） */
public interface CollectorChannelService {

    List<ChannelView> listChannels();

    ChannelView createChannel(ChannelRequest request);

    ChannelView updateChannel(Long id, ChannelRequest request);

    /** 逻辑删除；还有点位时拒绝，避免留下读不到数据的孤儿点位 */
    void removeChannel(Long id);

    List<PointView> listPoints(Long channelId);

    PointView createPoint(PointRequest request);

    PointView updatePoint(Long id, PointRequest request);

    void removePoint(Long id);

    void changePointStatus(Long id, String status);

    /** 测试连接：只读，不写信号、不动健康度 */
    ChannelProbeResult test(Long channelId);

    /** 立即采集一次：与定时任务同一条路径，会写信号 */
    ChannelProbeResult pollNow(Long channelId);
}
