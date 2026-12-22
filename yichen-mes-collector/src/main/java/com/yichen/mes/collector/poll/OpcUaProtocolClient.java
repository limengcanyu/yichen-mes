package com.yichen.mes.collector.poll;

import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * OPC-UA 客户端（M34）：一个通道 = 一个 endpoint，一次 {@code Read} 批量读通道下所有点位。
 *
 * <p>与 Modbus 客户端的口径一致：<b>缺席 = 没读到</b>（读失败、质量位非 Good、类型不支持都不进返回 Map），
 * 上层据此跳过，绝不把缺席当 0 件产出。单点坏地址只坏那一个点，不影响同通道其它点。
 *
 * <p>类型以 {@code Variant} 自带类型为准，不依赖点位上的 {@code dataType}：
 * Boolean→1/0（配 stateMap）、整数族→十进制、Float/Double→小数、String→尝试解析数字，其余类型视为读不到。
 */
@Slf4j
@Component
public class OpcUaProtocolClient implements CollectorProtocolClient {

    public static final String PROTOCOL = "OPC_UA";

    private static final int ERROR_MAX = 200;

    private final OpcUaConnectionPool pool;

    public OpcUaProtocolClient(OpcUaConnectionPool pool) {
        this.pool = pool;
    }

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public List<PointReading> probe(ChannelConfig config, List<PointConfig> points) throws Exception {
        List<PointReading> out = new ArrayList<>();
        OpcUaClient client;
        try {
            client = pool.acquire(config);
        } catch (Exception e) {
            String msg = "连接失败：" + rootMessage(e);
            for (PointConfig p : points) {
                out.add(PointReading.fail(p.id(), msg));
            }
            return out;
        }
        for (PointConfig p : points) {
            NodeId nodeId = parseNodeId(p.address());
            if (nodeId == null) {
                out.add(PointReading.fail(p.id(), "节点地址无效：" + p.address()));
                continue;
            }
            try {
                ReadResponse response = client.read(0.0, TimestampsToReturn.Neither,
                                List.of(new ReadValueId(nodeId, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE)))
                        .get(requestTimeout(config), TimeUnit.MILLISECONDS);
                DataValue[] results = response.getResults();
                DataValue dv = results == null || results.length == 0 ? null : results[0];
                BigDecimal raw = toNumber(dv);
                out.add(raw == null ? PointReading.fail(p.id(), qualityMessage(dv)) : PointReading.ok(p.id(), raw));
            } catch (Exception e) {
                out.add(PointReading.fail(p.id(), rootMessage(e)));
            }
        }
        return out;
    }

    @Override
    public Map<Long, BigDecimal> read(ChannelConfig config, List<PointConfig> points) throws Exception {
        Map<Long, NodeId> nodes = new LinkedHashMap<>();
        for (PointConfig p : points) {
            NodeId nodeId = parseNodeId(p.address());
            if (nodeId != null) {
                nodes.put(p.id(), nodeId);
            } else {
                log.debug("OPC-UA 点位 {} 地址无效：{}", p.id(), p.address());
            }
        }
        if (nodes.isEmpty()) {
            return Map.of();
        }
        List<DataValue> values;
        try {
            values = readOnce(config, nodes);
        } catch (Exception first) {
            // 会话被踢 / 交换机抖动：重建连接并在本次 poll 内重试一次（设计 D3）
            log.debug("OPC-UA 首次读取失败，进入重建重试：{}", rootMessage(first));
            pool.invalidate(config.channelId());
            values = readOnce(config, nodes);
        }
        Map<Long, BigDecimal> result = new LinkedHashMap<>();
        int i = 0;
        for (Long pointId : nodes.keySet()) {
            DataValue dv = i < values.size() ? values.get(i) : null;
            i++;
            BigDecimal raw = toNumber(dv);
            if (raw != null) {
                result.put(pointId, raw);
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ 内部

    private List<DataValue> readOnce(ChannelConfig config, Map<Long, NodeId> nodes) throws Exception {
        OpcUaClient client = pool.acquire(config);
        List<ReadValueId> readIds = new ArrayList<>(nodes.size());
        for (NodeId nodeId : nodes.values()) {
            readIds.add(new ReadValueId(nodeId, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE));
        }
        ReadResponse response = client.read(0.0, TimestampsToReturn.Neither, readIds)
                .get(requestTimeout(config), TimeUnit.MILLISECONDS);
        DataValue[] results = response.getResults();
        return results == null ? List.of() : Arrays.asList(results);
    }

    private long requestTimeout(ChannelConfig config) {
        int timeout = config.timeoutMs() == null ? 2000 : config.timeoutMs();
        return Math.max(5000L, timeout * 3L);
    }

    private NodeId parseNodeId(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        try {
            return NodeId.parse(address.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** 质量位非 Good、空值、不支持的 Variant 类型 → null（= 本次没读到） */
    private BigDecimal toNumber(DataValue dv) {
        if (dv == null) {
            return null;
        }
        StatusCode status = dv.getStatusCode();
        if (status != null && !status.isGood()) {
            return null;
        }
        Variant variant = dv.getValue();
        if (variant == null || variant.getValue() == null) {
            return null;
        }
        Object v = variant.getValue();
        if (v instanceof Boolean b) {
            return b ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        if (v instanceof Float || v instanceof Double) {
            double d = ((Number) v).doubleValue();
            // NaN / Infinity 不是「件数」，当读不到处理
            return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
        }
        if (v instanceof Number n) {
            // UInteger/ULong 的 toString 是无符号十进制，不经过 double，不会丢精度
            try {
                return new BigDecimal(n.toString());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (v instanceof String s) {
            String t = s.trim();
            if (t.isEmpty()) {
                return null;
            }
            try {
                return new BigDecimal(t);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private String qualityMessage(DataValue dv) {
        if (dv == null) {
            return "空值";
        }
        StatusCode status = dv.getStatusCode();
        if (status != null && !status.isGood()) {
            return "质量位 " + status;
        }
        Variant variant = dv.getValue();
        if (variant == null || variant.getValue() == null) {
            return "空值";
        }
        return "不支持的数据类型 " + variant.getValue().getClass().getSimpleName();
    }

    private String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        return msg.length() > ERROR_MAX ? msg.substring(0, ERROR_MAX) : msg;
    }
}
