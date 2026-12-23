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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.collector.poll.ModbusTcpClient;
import com.yichen.mes.collector.poll.OpcUaConnectionPool;
import com.yichen.mes.collector.poll.ProtocolRegistry;
import com.yichen.mes.collector.service.CollectorChannelService;
import com.yichen.mes.collector.service.CollectorPollService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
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
    private final OpcUaConnectionPool opcUaPool;
    private final ObjectMapper objectMapper;

    private static final String PROTOCOL_MODBUS = "MODBUS_TCP";
    private static final String PROTOCOL_OPC_UA = "OPC_UA";
    /** config 传空 JSON 对象 = 清除已存凭据（留空只有「不修改」一个含义，清不掉配错的凭据） */
    private static final String CLEAR_CONFIG = "{}";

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
        if (CLEAR_CONFIG.equals(request.getConfig() == null ? null : request.getConfig().trim())) {
            // updateById 跳过 null 字段，清凭据必须显式 set（同时补审计时间，坑 37）
            channelMapper.update(null, Wrappers.<DevChannel>lambdaUpdate()
                    .eq(DevChannel::getId, id)
                    .set(DevChannel::getConfigEnc, null)
                    .set(DevChannel::getUpdatedTime, LocalDateTime.now()));
        }
        // 配置可能改了：旧会话作废，下次 poll 用新参数重建
        opcUaPool.invalidate(id);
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
        opcUaPool.invalidate(id);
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
        boolean modbus = PROTOCOL_MODBUS.equals(protocol);
        boolean opcUa = PROTOCOL_OPC_UA.equals(protocol);
        if ((modbus || opcUa) && !StringUtils.hasText(request.getHost())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    (modbus ? "Modbus TCP" : "OPC-UA") + " 通道必须填 host");
        }
        if (opcUa) {
            if (request.getHost().contains("://")) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "OPC-UA 的 host 只填 IP 或域名，不要带 opc.tcp:// 前缀");
            }
            validateOpcUaConfig(request.getConfig());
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
        // 注意不要写成嵌套三元：`modbus ? 502 : (opcUa ? 4840 : null)` 在 SIM 下内层为 null，
        // 而 `int : Integer` 的三元会拆箱 → NPE（见 AGENTS 坑 117）
        Integer port = request.getPort();
        if (port == null && modbus) {
            port = 502;
        }
        if (port == null && opcUa) {
            port = 4840;
        }
        if (port != null && (port < 1 || port > 65535)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "端口必须在 1~65535 之间");
        }
        channel.setPort(port);
        // OPC-UA 没有从站号，置空避免界面上出现一个永远用不到的 1
        channel.setUnitId(opcUa ? null : (request.getUnitId() == null ? 1 : request.getUnitId()));
        channel.setTimeoutMs(request.getTimeoutMs() == null ? 2000 : request.getTimeoutMs());
        channel.setPollIntervalMs(interval);
        channel.setMaxFail(maxFail);
        if (StringUtils.hasText(request.getConfig())) {
            if (!CLEAR_CONFIG.equals(request.getConfig().trim())) {
                channel.setConfigEnc(secretCipher.encrypt(request.getConfig()));
            }
            // "{}" 表示清除凭据：更新路径由 updateChannel 显式 set null 落地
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
        boolean opcUaPoint = PROTOCOL_OPC_UA.equalsIgnoreCase(channel.getProtocol());
        if (PROTOCOL_MODBUS.equalsIgnoreCase(channel.getProtocol())) {
            // 地址格式与数据类型组合在这里就拦住，别等轮询时才报
            ModbusTcpClient.Address.parse(request.getAddress(), dataType);
        } else if (opcUaPoint) {
            // OPC-UA：地址就是 NodeId，大小写敏感；类型以读回的 Variant 为准，不校验 dataType
            try {
                NodeId.parse(request.getAddress().trim());
            } catch (Exception e) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "OPC-UA 节点地址无效：" + request.getAddress() + "（示例 ns=2;s=Device1.Tag 或 ns=2;i=1001）");
            }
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
        } else if (!opcUaPoint && "DELTA".equals(counterMode) && "BOOL".equals(dataType)) {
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
        // Modbus 寄存器地址大写化无副作用；OPC-UA 的 NodeId 大小写敏感，大写化会读不到，必须原样保留
        point.setAddress(opcUaPoint
                ? request.getAddress().trim()
                : request.getAddress().trim().toUpperCase().replace(" ", ""));
        point.setDataType(dataType);
        point.setLittleWord(!opcUaPoint && Boolean.TRUE.equals(request.getLittleWord()));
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

    /** 凭据 JSON 校验：{"user":"..","password":".."}；用户名与口令必须成对，格式错就当场拒 */
    private void validateOpcUaConfig(String config) {
        if (!StringUtils.hasText(config) || CLEAR_CONFIG.equals(config.trim())) {
            return;
        }
        JsonNode node;
        try {
            node = objectMapper.readTree(config);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "OPC-UA 访问凭据必须是 JSON，如 {\"user\":\"ops\",\"password\":\"******\"}；匿名访问请留空");
        }
        String user = node.path("user").asText("");
        String password = node.path("password").asText("");
        if (user.isBlank() != password.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "OPC-UA 凭据的用户名与口令必须同时填写");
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
