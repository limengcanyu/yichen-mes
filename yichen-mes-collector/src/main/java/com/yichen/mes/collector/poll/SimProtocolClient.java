package com.yichen.mes.collector.poll;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模拟协议：没有 PLC 也能让整条轮询链路跑起来（演示、真机验收、回归测试）。
 * INCREMENT 造累计值、TOGGLE 在状态映射前两个值间来回切、FIXED 恒为 simValue。
 */
@Slf4j
@Component
public class SimProtocolClient implements CollectorProtocolClient {

    public static final String PROTOCOL = "SIM";

    /** 假数据入口要在启动日志里留痕：生产环境看到这条 WARN 就说明有人在用模拟通道 */
    @PostConstruct
    void warnOnStartup() {
        log.warn("采集模拟协议 SIM 已注册：SIM 通道读到的是程序造的值，只用于演示/验收，生产环境请删除 SIM 通道");
    }

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public List<PointReading> probe(ChannelConfig config, List<PointConfig> points) {
        List<PointReading> list = new ArrayList<>();
        for (PointConfig p : points) {
            list.add(PointReading.ok(p.id(), next(p)));
        }
        return list;
    }

    @Override
    public Map<Long, BigDecimal> read(ChannelConfig config, List<PointConfig> points) {
        Map<Long, BigDecimal> map = new LinkedHashMap<>();
        for (PointConfig p : points) {
            map.put(p.id(), next(p));
        }
        return map;
    }

    private BigDecimal next(PointConfig p) {
        String mode = p.simMode() == null ? "FIXED" : p.simMode().toUpperCase();
        BigDecimal base = p.simValue() == null ? BigDecimal.ZERO : p.simValue();
        return switch (mode) {
            case "INCREMENT" -> {
                BigDecimal step = p.pulseQty() == null || p.pulseQty().signum() == 0
                        ? BigDecimal.ONE : p.pulseQty();
                BigDecimal last = p.lastValue() == null ? base : p.lastValue();
                yield last.add(step);
            }
            case "TOGGLE" -> {
                BigDecimal last = p.lastValue();
                List<BigDecimal> keys = stateKeys(p.stateMap());
                if (keys.size() < 2) {
                    yield base;
                }
                // 没读过 → 第一个；否则在 keys 里找当前值，取下一个
                if (last == null) {
                    yield keys.get(0);
                }
                int idx = keys.indexOf(last);
                yield keys.get((idx + 1) % keys.size());
            }
            default -> base;
        };
    }

    /** "0=RUNNING,1=DOWN" → [0, 1] */
    static List<BigDecimal> stateKeys(String stateMap) {
        List<BigDecimal> keys = new ArrayList<>();
        if (stateMap == null || stateMap.isBlank()) {
            return keys;
        }
        for (String part : stateMap.split(",")) {
            String[] kv = part.split("=");
            if (kv.length >= 1) {
                try {
                    keys.add(new BigDecimal(kv[0].trim()));
                } catch (NumberFormatException ignored) {
                    // 配错的项跳过，由点位校验拦住
                }
            }
        }
        return keys;
    }
}
