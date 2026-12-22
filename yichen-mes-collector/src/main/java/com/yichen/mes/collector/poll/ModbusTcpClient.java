package com.yichen.mes.collector.poll;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Modbus TCP 客户端（零依赖，自带 MBAP/PDU 编解码）。
 *
 * 为什么不用 j2mod：只需要 FC01/02/03/04 四个读功能码，协议本身是「7 字节头 + 若干字节数据」，
 * 自己写 200 行就能完全掌控超时、批量合并与错误码；引库反而带来版本与离线构建风险
 * （本机 Maven 长期用 -o 离线构建）。测试里的最小从站也复用同一套帧格式，不存在「客户端用 A 库、
 * 从站自己写」的口径争议。
 *
 * 地址一律按协议原始 0 基址：COIL:5 / DISCRETE:2 / HOLDING:100 / INPUT:0。
 */
@Slf4j
@Component
public class ModbusTcpClient implements CollectorProtocolClient {

    public static final String PROTOCOL = "MODBUS_TCP";

    private static final int GAP_MERGE = 8;
    private static final int MAX_REGISTERS = 120;
    private static final int MAX_BITS = 1900;

    private final AtomicInteger txId = new AtomicInteger(1);

    @Override
    public String protocol() {
        return PROTOCOL;
    }

    @Override
    public List<PointReading> probe(ChannelConfig config, List<PointConfig> points) throws Exception {
        List<PointReading> out = new ArrayList<>();
        Socket socket;
        try {
            socket = connect(config);
        } catch (Exception e) {
            String msg = "连接失败：" + e.getMessage();
            for (PointConfig p : points) {
                out.add(PointReading.fail(p.id(), msg));
            }
            return out;
        }
        try (Socket s = socket) {
            for (PointConfig p : points) {
                try {
                    Address a = Address.parse(p.address(), p.dataType());
                    byte[] data = read(s, config, a.function(), a.start(), a.words());
                    out.add(PointReading.ok(p.id(), decode(p.dataType(), Boolean.TRUE.equals(p.littleWord()), data)));
                } catch (Exception e) {
                    out.add(PointReading.fail(p.id(), e.getMessage()));
                }
            }
        }
        return out;
    }

    @Override
    public Map<Long, BigDecimal> read(ChannelConfig config, List<PointConfig> points) throws Exception {
        Map<Long, BigDecimal> result = new LinkedHashMap<>();
        if (points == null || points.isEmpty()) {
            return result;
        }
        List<Address> addresses = new ArrayList<>();
        Map<Long, Address> byPoint = new HashMap<>();
        for (PointConfig p : points) {
            Address a = Address.parse(p.address(), p.dataType());
            addresses.add(a);
            byPoint.put(p.id(), a);
        }
        List<Segment> segments = Segment.merge(addresses);
        Map<String, byte[]> cache = new HashMap<>();
        try (Socket socket = connect(config)) {
            for (Segment seg : segments) {
                byte[] data = read(socket, config, seg.function, seg.start, seg.count);
                cache.put(seg.key(), data);
            }
        }
        for (PointConfig p : points) {
            Address a = byPoint.get(p.id());
            Segment seg = Segment.covering(segments, a);
            if (seg == null) {
                continue;
            }
            byte[] data = cache.get(seg.key());
            int offset = (a.function() <= 2) ? (a.start - seg.start) : (a.start - seg.start) * 2;
            result.put(p.id(), decodeAt(p.dataType(), Boolean.TRUE.equals(p.littleWord()), data, offset));
        }
        return result;
    }

    // ------------------------------------------------------------------ 连接与帧

    private Socket connect(ChannelConfig config) throws IOException {
        if (config.host() == null || config.host().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "通道未配置 host");
        }
        int port = config.port() == null ? 502 : config.port();
        int timeout = config.timeoutMs() == null ? 2000 : config.timeoutMs();
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(config.host(), port), timeout);
        socket.setSoTimeout(timeout);
        socket.setTcpNoDelay(true);
        return socket;
    }

    private byte[] read(Socket socket, ChannelConfig config, int function, int start, int count) throws IOException {
        OutputStream out = socket.getOutputStream();
        InputStream in = socket.getInputStream();
        int unitId = config.unitId() == null ? 1 : config.unitId();

        ByteArrayOutputStream pdu = new ByteArrayOutputStream();
        pdu.write(function);
        pdu.write((start >> 8) & 0xFF);
        pdu.write(start & 0xFF);
        pdu.write((count >> 8) & 0xFF);
        pdu.write(count & 0xFF);

        ByteBuffer req = ByteBuffer.allocate(7 + pdu.size());
        req.putShort((short) (txId.getAndIncrement() & 0xFFFF));
        req.putShort((short) 0);
        req.putShort((short) (1 + pdu.size()));
        req.put((byte) unitId);
        req.put(pdu.toByteArray());
        out.write(req.array());
        out.flush();

        byte[] head = readFully(in, 7);
        int length = ((head[4] & 0xFF) << 8) | (head[5] & 0xFF);
        if (length < 2) {
            throw new IOException("Modbus 响应长度非法：" + length);
        }
        // 头部已含 unitId，剩余 PDU 长度 = length - 1
        byte[] body = readFully(in, length - 1);
        int fn = body[0] & 0xFF;
        if ((fn & 0x80) != 0) {
            int code = body.length > 1 ? (body[1] & 0xFF) : -1;
            throw new IOException("Modbus 异常响应 function=" + function + " code=" + code);
        }
        int byteCount = body[1] & 0xFF;
        return Arrays.copyOfRange(body, 2, Math.min(2 + byteCount, body.length));
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int read = 0;
        while (read < len) {
            int n = in.read(buf, read, len - read);
            if (n < 0) {
                throw new IOException("连接被对端关闭（期望 " + len + " 字节，实际 " + read + "）");
            }
            read += n;
        }
        return buf;
    }

    // ------------------------------------------------------------------ 解码

    static BigDecimal decode(String dataType, boolean littleWord, byte[] data) {
        return decodeAt(dataType, littleWord, data, 0);
    }

    static BigDecimal decodeAt(String dataType, boolean littleWord, byte[] data, int offset) {
        String type = dataType == null ? "UINT16" : dataType.toUpperCase();
        return switch (type) {
            case "BOOL" -> {
                int bit = offset;
                int idx = bit / 8;
                int shift = bit % 8;
                int value = (idx < data.length ? (data[idx] >> shift) & 1 : 0);
                yield BigDecimal.valueOf(value);
            }
            case "INT16" -> BigDecimal.valueOf((short) (((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF)));
            case "UINT16" -> BigDecimal.valueOf(((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF));
            case "INT32", "UINT32" -> {
                long hi = ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
                long lo = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
                long raw = littleWord ? ((lo << 16) | hi) : ((hi << 16) | lo);
                yield "INT32".equals(type) ? BigDecimal.valueOf((int) raw) : BigDecimal.valueOf(raw);
            }
            case "FLOAT32" -> {
                long hi = ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
                long lo = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
                int bits = (int) (littleWord ? ((lo << 16) | hi) : ((hi << 16) | lo));
                yield new BigDecimal(Float.toString(Float.intBitsToFloat(bits)));
            }
            default -> throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持的数据类型：" + dataType);
        };
    }

    // ------------------------------------------------------------------ 地址与合并

    /** 一个点位的读地址 */
    public record Address(int function, int start, int words) {

        public static Address parse(String address, String dataType) {
            if (address == null || address.isBlank()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "点位地址不能为空");
            }
            int idx = address.indexOf(':');
            if (idx <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "点位地址格式应为 COIL:5 / DISCRETE:2 / HOLDING:100 / INPUT:0，实际：" + address);
            }
            String kind = address.substring(0, idx).trim().toUpperCase();
            int start;
            try {
                start = Integer.parseInt(address.substring(idx + 1).trim());
            } catch (NumberFormatException e) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "点位地址序号不是数字：" + address);
            }
            if (start < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "点位地址不能为负数：" + address);
            }
            int function = switch (kind) {
                case "COIL" -> 1;
                case "DISCRETE" -> 2;
                case "HOLDING" -> 3;
                case "INPUT" -> 4;
                default -> throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "不支持的地址类型：" + kind + "（只能是 COIL/DISCRETE/HOLDING/INPUT）");
            };
            boolean bit = function <= 2;
            String type = dataType == null ? "UINT16" : dataType.toUpperCase();
            int words = bit ? 1 : switch (type) {
                case "INT32", "UINT32", "FLOAT32" -> 2;
                default -> 1;
            };
            return new Address(function, start, words);
        }
    }

    /** 一次请求读的连续段 */
    record Segment(int function, int start, int count) {

        String key() {
            return function + "@" + start + "x" + count;
        }

        static List<Segment> merge(List<Address> addresses) {
            List<Address> sorted = new ArrayList<>(addresses);
            sorted.sort((a, b) -> a.function() != b.function()
                    ? Integer.compare(a.function(), b.function())
                    : Integer.compare(a.start(), b.start()));
            List<Segment> segments = new ArrayList<>();
            int i = 0;
            while (i < sorted.size()) {
                Address first = sorted.get(i);
                int function = first.function();
                int start = first.start();
                int end = first.start() + first.words();
                int max = function <= 2 ? MAX_BITS : MAX_REGISTERS;
                int j = i + 1;
                while (j < sorted.size()) {
                    Address next = sorted.get(j);
                    if (next.function() != function) {
                        break;
                    }
                    int gap = next.start() - end;
                    int newEnd = Math.max(end, next.start() + next.words());
                    if (gap > GAP_MERGE || newEnd - start > max) {
                        break;
                    }
                    end = newEnd;
                    j++;
                }
                segments.add(new Segment(function, start, end - start));
                i = j;
            }
            return segments;
        }

        static Segment covering(List<Segment> segments, Address a) {
            for (Segment s : segments) {
                if (s.function == a.function() && a.start() >= s.start
                        && a.start() + a.words() <= s.start + s.count) {
                    return s;
                }
            }
            return null;
        }
    }
}
