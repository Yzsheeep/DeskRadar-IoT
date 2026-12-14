package io.deskradar.guard;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight MQTT 3.1.1 TCP client tailored for DeskRadar-IoT.
 * Supports authenticated CONNECT, SUBSCRIBE, QoS 0/1 incoming PUBLISH,
 * thread-safe outgoing PUBLISH, and periodic PINGREQ keepalive.
 */
public final class MqttClient {

    public interface Listener {
        void onConnected();
        void onMessage(String topic, String payload);
        void onDisconnected(String reason);
    }

    private final String host;
    private final int port;
    private final String clientId;
    private final String username;
    private final String password;
    private final Listener listener;

    private final Object writeLock = new Object();
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean closed = false;

    public MqttClient(String host, int port, String clientId,
                      String username, String password, Listener listener) {
        this.host = host;
        this.port = port;
        this.clientId = clientId;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.listener = listener;
    }

    public void connectAndLoop(String subscribeTopic) throws IOException {
        Socket sock = new Socket();
        sock.setTcpNoDelay(true);
        sock.setKeepAlive(true);
        sock.connect(new InetSocketAddress(host, port), 8000);
        sock.setSoTimeout(45000);

        DataInputStream in = new DataInputStream(sock.getInputStream());
        OutputStream output = sock.getOutputStream();

        synchronized (writeLock) {
            if (closed) {
                sock.close();
                return;
            }
            this.socket = sock;
            this.out = output;
            sendConnectLocked();
        }

        // Expect CONNACK (0x20, remaining length 2)
        int first = in.readUnsignedByte();
        int remLen = readRemainingLength(in);
        byte[] ack = new byte[remLen];
        in.readFully(ack);
        if ((first & 0xF0) != 0x20 || ack.length < 2) {
            throw new IOException("协议响应异常 (非 MQTT CONNACK)");
        }
        int rc = ack[1] & 0xFF;
        if (rc != 0) {
            throw new IOException(connAckMessage(rc));
        }

        // Subscribe to status topic
        sendSubscribe(1, subscribeTopic);
        listener.onConnected();

        // Start background PINGREQ heartbeat every 20s (keepalive = 30s)
        Thread pinger = new Thread(() -> {
            while (!closed && !sock.isClosed()) {
                try {
                    Thread.sleep(20000);
                    sendPingReq();
                } catch (InterruptedException ignored) {
                    break;
                } catch (IOException e) {
                    closeQuietly();
                    break;
                }
            }
        }, "mqtt-pinger");
        pinger.setDaemon(true);
        pinger.start();

        try {
            while (!closed) {
                int hdr = in.read();
                if (hdr < 0) {
                    throw new EOFException("服务器断开了连接");
                }
                int len = readRemainingLength(in);
                byte[] body = new byte[len];
                if (len > 0) {
                    in.readFully(body);
                }

                int pktType = hdr & 0xF0;
                if (pktType == 0x30) { // PUBLISH
                    int qos = (hdr >> 1) & 0x03;
                    if (body.length < 2) continue;
                    int topicLen = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                    if (2 + topicLen > body.length) continue;
                    String topic = new String(body, 2, topicLen, StandardCharsets.UTF_8);
                    int pos = 2 + topicLen;
                    if (qos > 0) {
                        if (pos + 2 > body.length) continue;
                        int pktId = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
                        pos += 2;
                        if (qos == 1) {
                            sendPubAck(pktId);
                        }
                    }
                    String payload = new String(body, pos, body.length - pos, StandardCharsets.UTF_8);
                    listener.onMessage(topic, payload);
                }
            }
        } finally {
            pinger.interrupt();
            closeQuietly();
        }
    }

    public void publish(String topic, String payloadText) throws IOException {
        byte[] topicBytes = topic.getBytes(StandardCharsets.UTF_8);
        byte[] payloadBytes = payloadText.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream varBody = new ByteArrayOutputStream(2 + topicBytes.length + payloadBytes.length);
        writeUtf8(varBody, topicBytes);
        varBody.write(payloadBytes);

        byte[] content = varBody.toByteArray();
        synchronized (writeLock) {
            if (out == null || socket == null || socket.isClosed()) {
                throw new IOException("MQTT 尚未连接");
            }
            out.write(0x30); // PUBLISH, QoS 0, Retain 0
            writeRemainingLength(out, content.length);
            out.write(content);
            out.flush();
        }
    }

    public void close() {
        closed = true;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            synchronized (writeLock) {
                if (out != null && socket != null && !socket.isClosed()) {
                    try {
                        out.write(new byte[]{(byte) 0xE0, 0x00}); // DISCONNECT
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        closeQuietly();
    }

    private void closeQuietly() {
        Socket s = this.socket;
        this.socket = null;
        this.out = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void sendConnectLocked() throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(128);
        // Protocol Name "MQTT" + Level 4 (MQTT 3.1.1)
        writeUtf8(body, "MQTT".getBytes(StandardCharsets.UTF_8));
        body.write(0x04);

        boolean hasUser = !username.isEmpty();
        boolean hasPass = hasUser && !password.isEmpty();
        int flags = 0x02; // Clean Session
        if (hasUser) flags |= 0x80;
        if (hasPass) flags |= 0x40;
        body.write(flags);

        // Keep Alive = 30 seconds
        body.write(0x00);
        body.write(30);

        // Payload: ClientId, Username, Password
        writeUtf8(body, clientId.getBytes(StandardCharsets.UTF_8));
        if (hasUser) {
            writeUtf8(body, username.getBytes(StandardCharsets.UTF_8));
        }
        if (hasPass) {
            writeUtf8(body, password.getBytes(StandardCharsets.UTF_8));
        }

        byte[] content = body.toByteArray();
        out.write(0x10); // CONNECT
        writeRemainingLength(out, content.length);
        out.write(content);
        out.flush();
    }

    private void sendSubscribe(int packetId, String topic) throws IOException {
        byte[] topicBytes = topic.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream(2 + 2 + topicBytes.length + 1);
        body.write((packetId >> 8) & 0xFF);
        body.write(packetId & 0xFF);
        writeUtf8(body, topicBytes);
        body.write(0x00); // Requested QoS 0

        byte[] content = body.toByteArray();
        synchronized (writeLock) {
            if (out == null) throw new IOException("连接已关闭");
            out.write(0x82); // SUBSCRIBE
            writeRemainingLength(out, content.length);
            out.write(content);
            out.flush();
        }
    }

    private void sendPubAck(int packetId) throws IOException {
        synchronized (writeLock) {
            if (out == null) return;
            out.write(0x40);
            out.write(0x02);
            out.write((packetId >> 8) & 0xFF);
            out.write(packetId & 0xFF);
            out.flush();
        }
    }

    private void sendPingReq() throws IOException {
        synchronized (writeLock) {
            if (out == null) throw new IOException("连接已关闭");
            out.write(0xC0);
            out.write(0x00);
            out.flush();
        }
    }

    private static void writeUtf8(ByteArrayOutputStream buf, byte[] utf8) {
        buf.write((utf8.length >> 8) & 0xFF);
        buf.write(utf8.length & 0xFF);
        buf.write(utf8, 0, utf8.length);
    }

    private static void writeRemainingLength(OutputStream out, int length) throws IOException {
        int x = length;
        do {
            int encodedByte = x % 128;
            x = x / 128;
            if (x > 0) {
                encodedByte = encodedByte | 0x80;
            }
            out.write(encodedByte);
        } while (x > 0);
    }

    private static int readRemainingLength(DataInputStream in) throws IOException {
        int multiplier = 1;
        int value = 0;
        int encodedByte;
        int count = 0;
        do {
            encodedByte = in.readUnsignedByte();
            value += (encodedByte & 127) * multiplier;
            multiplier *= 128;
            count++;
            if (count > 4) {
                throw new IOException("MQTT 报文长度字段格式错误");
            }
        } while ((encodedByte & 128) != 0);
        return value;
    }

    private static String connAckMessage(int rc) {
        switch (rc) {
            case 1: return "协议版本不支持 (RC=1)";
            case 2: return "ClientID 被拒绝 (RC=2)";
            case 3: return "MQTT 服务暂不可用 (RC=3)";
            case 4: return "MQTT 用户名或密码错误 (RC=4)";
            case 5: return "MQTT 未授权访问，请检查账号密码 (RC=5)";
            default: return "连接被拒绝 (RC=" + rc + ")";
        }
    }
}
