package com.yichen.mes.collector.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.collector.dto.ChannelProbeResult;
import com.yichen.mes.collector.dto.SignalBatchRequest;
import com.yichen.mes.collector.dto.SignalItem;
import com.yichen.mes.collector.dto.SignalResult;
import com.yichen.mes.collector.crypto.SecretCipher;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.entity.DevChannel;
import com.yichen.mes.collector.entity.DevPoint;
import com.yichen.mes.collector.mapper.CollectorDeviceMapper;
import com.yichen.mes.collector.mapper.DevChannelMapper;
import com.yichen.mes.collector.mapper.DevPointMapper;
import com.yichen.mes.collector.poll.ChannelConfig;
import com.yichen.mes.collector.poll.CollectorProtocolClient;
import com.yichen.mes.collector.poll.PointConfig;
import com.yichen.mes.collector.poll.ProtocolRegistry;
import com.yichen.mes.collector.service.CollectorPollService;
import com.yichen.mes.collector.service.CollectorSignalService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 轮询主流程：读点位 → 换算 → 组装 SignalItem → 交既有 ingest。
 *
 * 三条不变量：
 * 1) 读不到的点跳过，绝不把「缺席」当 0（0 件产出会让报工数量悄悄少掉）；
 * 2) DELTA 第一次只记基线，不把 PLC 里已有的累计值当成今天的产量；
 * 3) 状态连续两次读到同一新值才落信号，单次读抖动不改设备状态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectorPollServiceImpl implements CollectorPollService {

    private static final int SIGNAL_ID_MAX = 64;

    private final DevPointMapper pointMapper;
    private final DevChannelMapper channelMapper;
    private final CollectorDeviceMapper deviceMapper;
    private final ProtocolRegistry protocolRegistry;
    private final CollectorSignalService signalService;
    private final SecretCipher secretCipher;

    /** 状态去抖：pointId → 本轮候选状态（与 lastStableState 不同、尚未确认） */
    private final Map<Long, String> candidate = new ConcurrentHashMap<>();

    @Override
    public ChannelProbeResult poll(DevChannel channel, boolean ingest) {
        ChannelProbeResult result = new ChannelProbeResult();
        result.setChannelId(channel.getId());
        List<DevPoint> points = pointMapper.selectList(Wrappers.<DevPoint>lambdaQuery()
                .eq(DevPoint::getChannelId, channel.getId())
                .eq(DevPoint::getStatus, "ENABLED")
                .orderByAsc(DevPoint::getId));
        if (points.isEmpty()) {
            result.setOk(true);
            result.setMessage("通道没有启用的点位");
            result.setSignalCount(0);
            return result;
        }

        // OPC-UA 的用户名口令存在 config_enc，解密后交给协议客户端（Modbus/SIM 忽略该字段）
        String secret = null;
        if (StringUtils.hasText(channel.getConfigEnc())) {
            try {
                secret = secretCipher.decrypt(channel.getConfigEnc());
            } catch (Exception e) {
                log.warn("采集通道 {} 连接参数解密失败，按空参数连接：{}", channel.getName(), e.getMessage());
            }
        }
        ChannelConfig config = new ChannelConfig(channel.getProtocol(), channel.getId(), channel.getHost(),
                channel.getPort(), channel.getUnitId(), channel.getTimeoutMs(), secret);
        CollectorProtocolClient client = protocolRegistry.require(channel.getProtocol());
        List<PointConfig> configs = new ArrayList<>();
        for (DevPoint p : points) {
            configs.add(toPointConfig(p));
        }

        Map<Long, BigDecimal> readings;
        try {
            readings = client.read(config, configs);
        } catch (Exception e) {
            String msg = "读取失败：" + e.getMessage();
            if (ingest) {
                markChannel(channel, false, e.getMessage());
            }
            result.setOk(false);
            result.setMessage(msg);
            for (DevPoint p : points) {
                result.getPoints().add(probeOf(p, null, null, "通道读取失败"));
            }
            log.warn("采集通道 {} 读取失败：{}", channel.getName(), e.getMessage());
            return result;
        }
        if (ingest) {
            markChannel(channel, true, null);
        }

        Map<Long, List<SignalItem>> signalsByDevice = new LinkedHashMap<>();
        for (DevPoint p : points) {
            BigDecimal raw = readings.get(p.getId());
            if (raw == null) {
                result.getPoints().add(probeOf(p, null, null, "本次未读到"));
                if (ingest) {
                    markPointError(p, "本次未读到");
                }
                continue;
            }
            String semantic = p.getSemantic() == null ? "" : p.getSemantic().toUpperCase();
            if ("STATE".equals(semantic)) {
                String state = mapState(p.getStateMap(), raw);
                if (state == null) {
                    String err = "状态映射里没有值 " + plain(raw) + "（配置：" + p.getStateMap() + "）";
                    result.getPoints().add(probeOf(p, raw, null, err));
                    if (ingest) {
                        markPointError(p, err);
                    }
                    continue;
                }
                result.getPoints().add(probeOf(p, raw, state, null));
                if (ingest) {
                    String stable = p.getLastStableState();
                    if (state.equals(stable)) {
                        candidate.remove(p.getId());
                    } else if (state.equals(candidate.get(p.getId()))) {
                        candidate.remove(p.getId());
                        signal(signalsByDevice, p, "STATE", null, state, raw);
                        updateLastValue(p, raw, state);
                    } else {
                        candidate.put(p.getId(), state);
                        updateLastValue(p, raw, null);
                    }
                }
            } else {
                result.getPoints().add(probeOf(p, raw, plain(scale(raw, p)), null));
                if (ingest) {
                    BigDecimal qty = nextQty(p, raw, semantic);
                    if (qty.signum() > 0) {
                        signal(signalsByDevice, p, semantic, qty, null, raw);
                    }
                    updateLastValue(p, raw, null);
                }
            }
        }

        if (!ingest) {
            result.setOk(true);
            result.setMessage("读取成功（" + points.size() + " 个点位）");
            return result;
        }

        int count = 0;
        for (Map.Entry<Long, List<SignalItem>> entry : signalsByDevice.entrySet()) {
            CollectorDevice device = deviceMapper.selectById(entry.getKey());
            if (device == null) {
                log.warn("采集点位绑定的设备不存在 device={}，本轮跳过", entry.getKey());
                continue;
            }
            if (!"ENABLED".equalsIgnoreCase(device.getStatus())) {
                log.debug("采集设备 {} 已停用，本轮跳过", device.getAppKey());
                continue;
            }
            SignalBatchRequest request = new SignalBatchRequest();
            request.setSignals(entry.getValue());
            List<SignalResult> results = signalService.ingest(device, request);
            count += results.size();
        }
        result.setOk(true);
        result.setMessage("采集完成，写入信号 " + count + " 条");
        result.setSignalCount(count);
        return result;
    }

    // ------------------------------------------------------------------ 换算

    /** 绝对读数 × scale + offset（测试连接展示用） */
    private BigDecimal scale(BigDecimal raw, DevPoint p) {
        BigDecimal factor = p.getScaleFactor() == null ? BigDecimal.ONE : p.getScaleFactor();
        BigDecimal offset = p.getValueOffset() == null ? BigDecimal.ZERO : p.getValueOffset();
        return raw.multiply(factor).add(offset);
    }

    /**
     * 本次应计多少件。DELTA 只乘 scale 不乘 offset（偏移量对「差值」没有意义）。
     */
    private BigDecimal nextQty(DevPoint p, BigDecimal cur, String semantic) {
        String mode = p.getCounterMode() == null ? "DELTA" : p.getCounterMode().toUpperCase();
        BigDecimal last = p.getLastValue();
        if ("LEVEL".equals(mode)) {
            boolean now = cur.signum() != 0;
            boolean before = last != null && last.signum() != 0;
            if (!now || before) {
                return BigDecimal.ZERO;
            }
            BigDecimal pulse = p.getPulseQty() == null ? BigDecimal.ONE : p.getPulseQty();
            return pulse.signum() > 0 ? pulse : BigDecimal.ONE;
        }
        if (last == null) {
            // 第一次只记基线：PLC 里已有的累计值不是本班产量
            return BigDecimal.ZERO;
        }
        int cmp = cur.compareTo(last);
        if (cmp == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal delta = cmp < 0 ? cur : cur.subtract(last);
        BigDecimal factor = p.getScaleFactor() == null ? BigDecimal.ONE : p.getScaleFactor();
        return delta.multiply(factor).setScale(4, RoundingMode.HALF_UP);
    }

    /** "0=RUNNING,1=DOWN,2=IDLE" → 值对应的状态 */
    static String mapState(String stateMap, BigDecimal raw) {
        if (stateMap == null || stateMap.isBlank() || raw == null) {
            return null;
        }
        for (String part : stateMap.split(",")) {
            String[] kv = part.split("=");
            if (kv.length != 2) {
                continue;
            }
            BigDecimal key;
            try {
                key = new BigDecimal(kv[0].trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if (key.compareTo(raw) == 0) {
                String state = kv[1].trim().toUpperCase();
                return state.isBlank() ? null : state;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 落库与健康度

    private void updateLastValue(DevPoint p, BigDecimal raw, String stableState) {
        DevPoint patch = new DevPoint();
        patch.setId(p.getId());
        patch.setLastValue(raw);
        patch.setLastStableState(stableState);
        patch.setVersion(p.getVersion());
        int rows = pointMapper.updateById(patch);
        if (rows == 0) {
            // 被「立即采集」与定时任务同时改过：本轮跳过，不覆盖对方的增量基线（坑 52）
            log.debug("点位 {} 上次值写入冲突，本轮跳过", p.getId());
        }
        p.setLastValue(raw);
        if (stableState != null) {
            p.setLastStableState(stableState);
        }
    }

    private void markPointError(DevPoint p, String error) {
        pointMapper.update(null, new LambdaUpdateWrapper<DevPoint>()
                .eq(DevPoint::getId, p.getId())
                .set(DevPoint::getLastError, truncate(error))
                .set(DevPoint::getLastErrorAt, LocalDateTime.now())
                .set(DevPoint::getUpdatedTime, LocalDateTime.now()));
    }

    private void markChannel(DevChannel channel, boolean ok, String error) {
        LocalDateTime now = LocalDateTime.now();
        LambdaUpdateWrapper<DevChannel> wrapper = new LambdaUpdateWrapper<DevChannel>()
                .eq(DevChannel::getId, channel.getId())
                .set(DevChannel::getLastPollAt, now)
                .set(DevChannel::getUpdatedTime, now);
        if (ok) {
            wrapper.set(DevChannel::getFailCount, 0)
                    .set(DevChannel::getLastOkAt, now)
                    .set(DevChannel::getLastError, null)
                    // 人工停用的通道不被「读成功」偷偷启用
                    .setSql("status = CASE WHEN status = 'PAUSED' THEN 'PAUSED' ELSE 'ACTIVE' END");
        } else {
            wrapper.set(DevChannel::getLastError, truncate(error))
                    .set(DevChannel::getLastErrorAt, now)
                    .setSql("fail_count = COALESCE(fail_count, 0) + 1")
                    .setSql("status = CASE WHEN status = 'PAUSED' THEN 'PAUSED' "
                            + "WHEN COALESCE(fail_count, 0) + 1 >= COALESCE(max_fail, 3) THEN 'FAULT' "
                            + "ELSE 'ACTIVE' END");
        }
        channelMapper.update(null, wrapper);
    }

    private void signal(Map<Long, List<SignalItem>> bucket, DevPoint p, String type,
                        BigDecimal qty, String state, BigDecimal raw) {
        SignalItem item = new SignalItem();
        item.setSignalType(type);
        item.setQty(qty);
        item.setState(state);
        item.setOccurredAt(LocalDateTime.now());
        item.setSignalId(signalId(p, type, raw, state));
        bucket.computeIfAbsent(p.getCollectorDeviceId(), k -> new ArrayList<>()).add(item);
    }

    /**
     * 幂等键：DELTA 用原始值（同一读数重投 → DUPLICATE），LEVEL 用毫秒（每次边沿都是一次事件），
     * STATE 用「状态 + 秒」——配合 ingest 对同状态的幂等。
     */
    private String signalId(DevPoint p, String type, BigDecimal raw, String state) {
        long channelId = p.getChannelId() == null ? 0 : p.getChannelId();
        long pointId = p.getId() == null ? 0 : p.getId();
        String suffix;
        if ("STATE".equals(type)) {
            suffix = "S" + state + (System.currentTimeMillis() / 1000);
        } else if ("LEVEL".equalsIgnoreCase(p.getCounterMode())) {
            suffix = "T" + System.currentTimeMillis();
        } else {
            // 用「本次读数」而不是 lastValue：lastValue 此刻还没写回，用它会在每次读数上错位一格
            suffix = "N" + (raw == null ? "0" : plain(raw));
        }
        String id = "CH" + channelId + "P" + pointId + suffix;
        return id.length() > SIGNAL_ID_MAX ? id.substring(0, SIGNAL_ID_MAX) : id;
    }

    private PointConfig toPointConfig(DevPoint p) {
        return new PointConfig(p.getId(), p.getAddress(), p.getDataType(), Boolean.TRUE.equals(p.getLittleWord()),
                p.getSemantic(), p.getStateMap(), p.getLastValue(), p.getSimMode(), p.getSimValue(), p.getPulseQty());
    }

    private ChannelProbeResult.PointProbe probeOf(DevPoint p, BigDecimal raw, String value, String error) {
        ChannelProbeResult.PointProbe probe = new ChannelProbeResult.PointProbe();
        probe.setPointId(p.getId());
        probe.setName(p.getName());
        probe.setAddress(p.getAddress());
        probe.setSemantic(p.getSemantic());
        probe.setRaw(raw == null ? null : plain(raw));
        probe.setValue(value);
        probe.setError(error);
        return probe;
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().toPlainString();
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
