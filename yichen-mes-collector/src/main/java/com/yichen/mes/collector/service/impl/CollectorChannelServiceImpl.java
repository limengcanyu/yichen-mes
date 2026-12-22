package com.yichen.mes.collector.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.collector.crypto.SecretCipher;
import com.yichen.mes.collector.dto.ChannelProbeResult;
import com.yichen.mes.collector.dto.ChannelRequest;
import com.yichen.mes.collector.dto.ChannelView;
import com.yichen.mes.collector.dto.PointRequest;
import com.yichen.mes.collector.dto.PointView;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.entity.DevChannel;
import com.yichen.mes.collector.entity.DevPoint;
import com.yichen.mes.collector.mapper.CollectorDeviceMapper;
import com.yichen.mes.collector.mapper.DevChannelMapper;
import com.yichen.mes.collector.mapper.DevPointMapper;
import com.yichen.mes.collector.poll.ModbusTcpClient;
import com.yichen.mes.collector.poll.ProtocolRegistry;
import com.yichen.mes.collector.service.CollectorChannelService;
import com.yichen.mes.collector.service.CollectorPollService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class CollectorChannelServiceImpl implements CollectorChannelService {

    private static final List<String> SEMANTICS = List.of("COUNT", "SCRAP", "STATE");

    private final DevChannelMapper channelMapper;
    private final DevPointMapper pointMapper;
    private final CollectorDeviceMapper deviceMapper;
    private final EquipmentService equipmentService;
    private final SecretCipher secretCipher;
    private final ProtocolRegistry protocolRegistry;
    private final CollectorPollService pollService;

    // ------------------------------------------------------------------ 通道

    @Override
    public List<ChannelView> listChannels() {
        List<DevChannel> channels = channelMapper.selectList(Wrappers.<DevChannel>lambdaQuery()
                .orderByAsc(DevChannel::getName));
        List<ChannelView> views = new ArrayList<>();
        for (DevChannel channel : channels) {
            views.add(toView(channel));
        }
        return views;
    }

    @Override
    public ChannelView createChannel(ChannelRequest request) {
        DevChannel channel = new DevChannel();
        applyChannel(channel, request, true);
        channel.setStatus(StringUtils.hasText(request.getStatus()) ? request.getStatus() : "ACTIVE");
        channel.setFailCount(0);
        try {
            channelMapper.insert(channel);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "通道名称已存在：" + request.getName());
        }
        return toView(channel);
    }

    @Override
    public ChannelView updateChannel(Long id, ChannelRequest request) {
        DevChannel channel = requireChannel(id);
        applyChannel(channel, request, false);
        if (StringUtils.hasText(request.getStatus())) {
            channel.setStatus(request.getStatus());
        }
        try {
            channelMapper.updateById(channel);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "通道名称已存在：" + request.getName());
        }
        return toView(requireChannel(id));
    }

    @Override
    public void removeChannel(Long id) {
        requireChannel(id);
        Long points = pointMapper.selectCount(Wrappers.<DevPoint>lambdaQuery().eq(DevPoint::getChannelId, id));
        if (points != null && points > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "通道下还有 " + points + " 个点位，请先删除点位");
        }
        channelMapper.deleteById(id);
    }

    // ------------------------------------------------------------------ 点位

    @Override
    public List<PointView> listPoints(Long channelId) {
        requireChannel(channelId);
        List<DevPoint> points = pointMapper.selectList(Wrappers.<DevPoint>lambdaQuery()
                .eq(DevPoint::getChannelId, channelId)
                .orderByAsc(DevPoint::getId));
        return withEquipment(points);
    }

    @Override
    public PointView createPoint(PointRequest request) {
        DevPoint point = new DevPoint();
        applyPoint(point, request, null);
        point.setStatus(StringUtils.hasText(request.getStatus()) ? request.getStatus() : "ENABLED");
        try {
            pointMapper.insert(point);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "同一通道下地址与语义重复：" + point.getAddress() + " / " + point.getSemantic());
        }
        return withEquipment(List.of(requirePoint(point.getId()))).get(0);
    }

    @Override
    public PointView updatePoint(Long id, PointRequest request) {
        DevPoint point = requirePoint(id);
        applyPoint(point, request, point);
        try {
            pointMapper.updateById(point);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "同一通道下地址与语义重复：" + point.getAddress() + " / " + point.getSemantic());
        }
        return withEquipment(List.of(requirePoint(id))).get(0);
    }

    @Override
    public void removePoint(Long id) {
        requirePoint(id);
        pointMapper.deleteById(id);
    }

    @Override
    public void changePointStatus(Long id, String status) {
        DevPoint point = requirePoint(id);
        point.setStatus(status);
        pointMapper.updateById(point);
    }

    @Override
    public ChannelProbeResult test(Long channelId) {
        return pollService.poll(requireChannel(channelId), false);
    }

    @Override
    public ChannelProbeResult pollNow(Long channelId) {
        return pollService.poll(requireChannel(channelId), true);
    }

    // ------------------------------------------------------------------ 校验与转换

    private void applyChannel(DevChannel channel, ChannelRequest request, boolean creating) {
        if (!StringUtils.hasText(request.getName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "通道名称不能为空");
        }
        String protocol = request.getProtocol() == null ? "" : request.getProtocol().toUpperCase();
        if (!StringUtils.hasText(protocol)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "必须选择采集协议");
        }
        // 借注册表校验协议名，避免落一个跑不起来的配置
        protocolRegistry.require(protocol);
        if ("MODBUS_TCP".equals(protocol) && !StringUtils.hasText(request.getHost())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "Modbus TCP 通道必须填 host");
        }
        int interval = request.getPollIntervalMs() == null ? 5000 : request.getPollIntervalMs();
        if (interval < 1000) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "轮询间隔不能小于 1000 毫秒");
        }
        int maxFail = request.getMaxFail() == null ? 3 : request.getMaxFail();
        if (maxFail < 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "最大失败次数不能小于 1");
        }
        channel.setName(request.getName().trim());
        channel.setProtocol(protocol);
        channel.setHost(request.getHost());
        channel.setPort(request.getPort() == null ? ("MODBUS_TCP".equals(protocol) ? 502 : null) : request.getPort());
        channel.setUnitId(request.getUnitId() == null ? 1 : request.getUnitId());
        channel.setTimeoutMs(request.getTimeoutMs() == null ? 2000 : request.getTimeoutMs());
        channel.setPollIntervalMs(interval);
        channel.setMaxFail(maxFail);
        if (StringUtils.hasText(request.getConfig())) {
            channel.setConfigEnc(secretCipher.encrypt(request.getConfig()));
        } else if (creating) {
            channel.setConfigEnc(null);
        }
    }

    private void applyPoint(DevPoint point, PointRequest request, DevPoint existing) {
        Long channelId = request.getChannelId() == null && existing != null
                ? existing.getChannelId() : request.getChannelId();
        if (channelId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "必须指定通道");
        }
        DevChannel channel = requireChannel(channelId);
        if (request.getCollectorDeviceId() == null && existing != null) {
            point.setCollectorDeviceId(existing.getCollectorDeviceId());
        } else {
            if (request.getCollectorDeviceId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "必须指定采集设备");
            }
            CollectorDevice device = deviceMapper.selectById(request.getCollectorDeviceId());
            if (device == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "采集设备不存在");
            }
            point.setCollectorDeviceId(device.getId());
        }
        String semantic = request.getSemantic() == null ? "" : request.getSemantic().toUpperCase();
        if (!SEMANTICS.contains(semantic)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "语义只能是 COUNT/SCRAP/STATE");
        }
        if (!StringUtils.hasText(request.getAddress())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "点位地址不能为空");
        }
        String dataType = StringUtils.hasText(request.getDataType())
                ? request.getDataType().toUpperCase() : "UINT16";
        String counterMode = StringUtils.hasText(request.getCounterMode())
                ? request.getCounterMode().toUpperCase() : "DELTA";
        if (!"DELTA".equals(counterMode) && !"LEVEL".equals(counterMode)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "计数模式只能是 DELTA/LEVEL");
        }
        if ("MODBUS_TCP".equalsIgnoreCase(channel.getProtocol())) {
            // 地址格式与数据类型组合在这里就拦住，别等轮询时才报
            ModbusTcpClient.Address.parse(request.getAddress(), dataType);
        }
        if ("STATE".equals(semantic)) {
            if (!StringUtils.hasText(request.getStateMap())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "状态点位必须配置状态映射，如 0=RUNNING,1=DOWN");
            }
            long entries = java.util.Arrays.stream(request.getStateMap().split(","))
                    .filter(s -> s.contains("=")).count();
            if (entries == 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "状态映射格式应为 0=RUNNING,1=DOWN");
            }
        } else if ("DELTA".equals(counterMode) && "BOOL".equals(dataType)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "累计值模式（DELTA）不能用 BOOL 类型；脉冲请改计数模式为 LEVEL");
        }
        BigDecimal scale = request.getScaleFactor() == null ? BigDecimal.ONE : request.getScaleFactor();
        BigDecimal pulse = request.getPulseQty() == null ? BigDecimal.ONE : request.getPulseQty();
        if (scale.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "换算系数必须大于 0");
        }
        if (pulse.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "脉冲数量必须大于 0");
        }
        point.setChannelId(channelId);
        point.setName(StringUtils.hasText(request.getName()) ? request.getName() : request.getAddress());
        point.setSemantic(semantic);
        point.setAddress(request.getAddress().trim().toUpperCase().replace(" ", ""));
        point.setDataType(dataType);
        point.setLittleWord(Boolean.TRUE.equals(request.getLittleWord()));
        point.setCounterMode("STATE".equals(semantic) ? "DELTA" : counterMode);
        point.setScaleFactor(scale);
        point.setValueOffset(request.getValueOffset() == null ? BigDecimal.ZERO : request.getValueOffset());
        point.setPulseQty(pulse);
        point.setStateMap(request.getStateMap());
        point.setSimMode(request.getSimMode());
        point.setSimValue(request.getSimValue());
        if (existing != null) {
            // 地址/语义变了，旧的增量基线就失效了，必须清空，否则第一轮会算出一个荒唐的差值
            if (!java.util.Objects.equals(existing.getAddress(), point.getAddress())
                    || !java.util.Objects.equals(existing.getSemantic(), semantic)) {
                point.setLastValue(null);
                point.setLastStableState(null);
            }
        }
    }

    private ChannelView toView(DevChannel channel) {
        ChannelView view = new ChannelView();
        view.setId(channel.getId());
        view.setName(channel.getName());
        view.setProtocol(channel.getProtocol());
        view.setHost(channel.getHost());
        view.setPort(channel.getPort());
        view.setUnitId(channel.getUnitId());
        view.setTimeoutMs(channel.getTimeoutMs());
        view.setPollIntervalMs(channel.getPollIntervalMs());
        view.setMaxFail(channel.getMaxFail());
        view.setFailCount(channel.getFailCount());
        view.setStatus(channel.getStatus());
        view.setLastError(channel.getLastError());
        view.setLastErrorAt(channel.getLastErrorAt());
        view.setLastPollAt(channel.getLastPollAt());
        view.setLastOkAt(channel.getLastOkAt());
        view.setHasConfig(StringUtils.hasText(channel.getConfigEnc()));
        view.setRemark(channel.getRemark());
        Long count = pointMapper.selectCount(Wrappers.<DevPoint>lambdaQuery()
                .eq(DevPoint::getChannelId, channel.getId()));
        view.setPointCount(count == null ? 0 : count.intValue());
        return view;
    }

    private List<PointView> withEquipment(List<DevPoint> points) {
        List<PointView> views = new ArrayList<>();
        if (points.isEmpty()) {
            return views;
        }
        Map<Long, CollectorDevice> devices = new HashMap<>();
        for (CollectorDevice device : deviceMapper.selectBatchIds(
                points.stream().map(DevPoint::getCollectorDeviceId).distinct().toList())) {
            devices.put(device.getId(), device);
        }
        List<Long> equipmentIds = devices.values().stream().map(CollectorDevice::getEquipmentId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, Equipment> equipments = new HashMap<>();
        if (!equipmentIds.isEmpty()) {
            for (Equipment e : equipmentService.listByIds(equipmentIds)) {
                equipments.put(e.getId(), e);
            }
        }
        for (DevPoint p : points) {
            PointView view = new PointView();
            view.setId(p.getId());
            view.setChannelId(p.getChannelId());
            view.setCollectorDeviceId(p.getCollectorDeviceId());
            CollectorDevice device = devices.get(p.getCollectorDeviceId());
            if (device != null) {
                Equipment equipment = equipments.get(device.getEquipmentId());
                view.setEquipmentCode(equipment == null ? null : equipment.getCode());
                view.setEquipmentName(equipment == null ? null : equipment.getName());
            }
            view.setName(p.getName());
            view.setSemantic(p.getSemantic());
            view.setAddress(p.getAddress());
            view.setDataType(p.getDataType());
            view.setLittleWord(p.getLittleWord());
            view.setCounterMode(p.getCounterMode());
            view.setScaleFactor(p.getScaleFactor());
            view.setValueOffset(p.getValueOffset());
            view.setPulseQty(p.getPulseQty());
            view.setStateMap(p.getStateMap());
            view.setLastValue(p.getLastValue());
            view.setLastStableState(p.getLastStableState());
            view.setSimMode(p.getSimMode());
            view.setSimValue(p.getSimValue());
            view.setLastError(p.getLastError());
            view.setLastErrorAt(p.getLastErrorAt());
            view.setStatus(p.getStatus());
            views.add(view);
        }
        return views;
    }

    private DevChannel requireChannel(Long id) {
        DevChannel channel = channelMapper.selectById(id);
        if (channel == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "采集通道不存在");
        }
        return channel;
    }

    private DevPoint requirePoint(Long id) {
        DevPoint point = pointMapper.selectById(id);
        if (point == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "采集点位不存在");
        }
        return point;
    }
}
