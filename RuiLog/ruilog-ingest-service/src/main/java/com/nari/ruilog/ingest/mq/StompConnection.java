package com.nari.ruilog.ingest.mq;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 最小 STOMP 1.2 客户端（ActiveMQ 61613）。
 *
 * <p>为什么不用 OpenWire：云上给的 ActiveMQ 只开放 STOMP 端口（61613），
 * Python 版走的就是 STOMP；这里按同一协议实现，交付形态保持不变。
 * 只覆盖生产（SEND）与消费（SUBSCRIBE / ACK）用到的帧。
 */
public class StompConnection implements AutoCloseable {

    public record Frame(String command, Map<String, String> headers, byte[] body) {
        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private int subscriptionSeq;

    public StompConnection(String host, int port, String login, String passcode, int timeoutMs)
            throws IOException {
        this(host, port, login, passcode, timeoutMs, 30000);
    }

    /**
     * @param connectTimeoutMs 建连超时
     * @param readTimeoutMs    读超时：消费端应设为「心跳周期 + 余量」，空闲超时属于正常现象，由调用方忽略
     */
    public StompConnection(String host, int port, String login, String passcode,
                           int connectTimeoutMs, int readTimeoutMs) throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        socket.setSoTimeout(readTimeoutMs);
        in = new BufferedInputStream(socket.getInputStream());
        out = socket.getOutputStream();
        StringBuilder connect = new StringBuilder("CONNECT\n");
        connect.append("accept-version:1.2\n");
        connect.append("host:").append(host).append('\n');
        if (login != null && !login.isEmpty()) {
            connect.append("login:").append(login).append('\n');
            connect.append("passcode:").append(passcode == null ? "" : passcode).append('\n');
        }
        // 0,10000：客户端不发心跳，要求 broker 每 10s 发一次；配合读超时即可发现半开连接
        connect.append("heart-beat:0,10000\n\n").append('\0');
        out.write(connect.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
        Frame frame = readFrame();
        if (!"CONNECTED".equals(frame.command())) {
            throw new IOException("STOMP 连接失败：" + frame.command() + " "
                    + frame.headers().getOrDefault("message", ""));
        }
    }

    public synchronized void send(String destination, String body, boolean persistent, String contentType)
            throws IOException {
        send(destination, body, persistent, contentType, null, null);
    }

    /**
     * 发送一帧；receiptId 非空时要求 broker 回 RECEIPT（持久化到 KahaDB 后才回），
     * 生产端据此确认"真的落盘了"，而不是只写进了 socket 缓冲。
     */
    public synchronized void send(String destination, String body, boolean persistent, String contentType,
                                  String receiptId, String tenant) throws IOException {
        StringBuilder head = new StringBuilder("SEND\n");
        head.append("destination:").append(destination).append('\n');
        head.append("content-type:").append(contentType == null ? "application/json" : contentType).append('\n');
        head.append("persistent:").append(persistent).append('\n');
        if (tenant != null && !tenant.isEmpty()) {
            head.append("tenant:").append(tenant).append('\n');
        }
        if (receiptId != null && !receiptId.isEmpty()) {
            head.append("receipt:").append(receiptId).append('\n');
        }
        head.append("content-length:").append(body.getBytes(StandardCharsets.UTF_8).length).append("\n\n");
        out.write(head.toString().getBytes(StandardCharsets.UTF_8));
        out.write(body.getBytes(StandardCharsets.UTF_8));
        out.write('\0');
        out.flush();
    }

    public synchronized String subscribe(String destination, String ackMode) throws IOException {
        String id = "sub-" + (++subscriptionSeq);
        String frame = "SUBSCRIBE\nid:" + id + "\ndestination:" + destination
                + "\nack:" + (ackMode == null ? "client" : ackMode) + "\n\n" + '\0';
        out.write(frame.getBytes(StandardCharsets.UTF_8));
        out.flush();
        return id;
    }

    public synchronized void ack(String ackId) throws IOException {
        out.write(("ACK\nid:" + ackId + "\n\n" + '\0').getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    public void setTimeout(int timeoutMs) throws IOException {
        socket.setSoTimeout(timeoutMs);
    }

    /**
     * 读一帧。必须与 {@link #send} 一起串行使用：同一个 socket 上并发读会互相抢帧，
     * 导致 RECEIPT 被别的线程读走、帧边界错乱，最终整条连接被判死（Socket closed）。
     */
    public synchronized Frame readFrame() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        String command = null;
        Map<String, String> headers = new LinkedHashMap<>();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                String text = line.toString(StandardCharsets.UTF_8);
                line.reset();
                if (command == null) {
                    if (text.isEmpty()) {
                        continue;
                    }
                    command = text.trim();
                } else if (text.isEmpty()) {
                    break; // 头部结束
                } else {
                    int idx = text.indexOf(':');
                    if (idx > 0) {
                        headers.put(text.substring(0, idx), text.substring(idx + 1));
                    }
                }
            } else if (b != '\r') {
                line.write(b);
            }
        }
        if (command == null) {
            throw new IOException("STOMP 连接已关闭");
        }
        int length = -1;
        if (headers.containsKey("content-length")) {
            try {
                length = Integer.parseInt(headers.get("content-length"));
            } catch (NumberFormatException ignored) {
                length = -1;
            }
        }
        byte[] body;
        if (length >= 0) {
            body = new byte[length];
            int read = 0;
            while (read < length) {
                int n = in.read(body, read, length - read);
                if (n < 0) {
                    throw new IOException("STOMP 报文不完整");
                }
                read += n;
            }
            int trailer = in.read(); // 结尾 \0
            if (trailer != 0 && trailer != -1) {
                // 个别实现会多一个换行，忽略即可
            }
        } else {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            while ((b = in.read()) != -1 && b != 0) {
                buf.write(b);
            }
            body = buf.toByteArray();
        }
        return new Frame(command, headers, body);
    }

    /** 等一条 MESSAGE 帧；遇到 ERROR / 心跳直接跳过，超时由 Socket 抛出。 */
    public Frame readMessage() throws IOException {
        while (true) {
            Frame frame = readFrame();
            if ("MESSAGE".equals(frame.command())) {
                return frame;
            }
            if ("ERROR".equals(frame.command())) {
                throw new IOException("STOMP ERROR：" + frame.headers().getOrDefault("message", ""));
            }
        }
    }

    public synchronized void disconnect() {
        try {
            out.write(("DISCONNECT\n\n" + '\0').getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // 关闭阶段失败无需处理
        }
    }

    @Override
    public void close() {
        disconnect();
        try {
            socket.close();
        } catch (IOException ignored) {
            // 忽略
        }
    }
}
