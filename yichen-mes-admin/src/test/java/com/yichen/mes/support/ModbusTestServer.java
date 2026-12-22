package com.yichen.mes.support;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 最小 Modbus TCP 从站：只实现 FC03（读保持寄存器），用于验证真实协议路径。
 *
 * 为什么不引 j2mod 的模拟器：一个从站只需要「收 7 字节 MBAP + 读寄存器 + 回 7 字节头 + 数据」，
 * 自己写 60 行就能把「客户端自己实现的协议」用同一套帧格式验证一遍，且测试零新增依赖。
 */
public class ModbusTestServer implements AutoCloseable {

    private final ServerSocket server;
    private final Map<Integer, Integer> registers = new ConcurrentHashMap<>();

    public ModbusTestServer() throws IOException {
        this.server = new ServerSocket(0);
        Thread thread = new Thread(this::loop, "modbus-test-server");
        thread.setDaemon(true);
        thread.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    public void set(int address, int value) {
        registers.put(address, value);
    }

    private void loop() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                Thread worker = new Thread(() -> handle(socket), "modbus-test-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (true) {
                byte[] head = in.readNBytes(7);
                if (head.length < 7) {
                    return;
                }
                int length = ((head[4] & 0xFF) << 8) | (head[5] & 0xFF);
                byte[] pdu = in.readNBytes(length - 1);
                if (pdu.length < 5) {
                    return;
                }
                int function = pdu[0] & 0xFF;
                int start = ((pdu[1] & 0xFF) << 8) | (pdu[2] & 0xFF);
                int count = ((pdu[3] & 0xFF) << 8) | (pdu[4] & 0xFF);
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                if (function != 3) {
                    body.write(function | 0x80);
                    body.write(1);
                } else {
                    body.write(3);
                    body.write(count * 2);
                    for (int i = 0; i < count; i++) {
                        int value = registers.getOrDefault(start + i, 0);
                        body.write((value >> 8) & 0xFF);
                        body.write(value & 0xFF);
                    }
                }
                byte[] payload = body.toByteArray();
                ByteBuffer response = ByteBuffer.allocate(7 + payload.length);
                response.put(head[0]).put(head[1]).put((byte) 0).put((byte) 0);
                response.putShort((short) (1 + payload.length));
                response.put(head[6]);
                response.put(payload);
                out.write(response.array());
                out.flush();
            }
        } catch (IOException ignored) {
            // 客户端断开即结束本次连接
        }
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException ignored) {
            // 关闭失败不影响测试
        }
    }
}
