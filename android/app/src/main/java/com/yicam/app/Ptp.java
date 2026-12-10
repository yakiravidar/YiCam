package com.yicam.app;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Minimal PTP/IP client (Canon PowerShot over Wi-Fi). Not thread safe: use from one thread. */
final class Ptp implements Closeable {
    static final int OK = 0x2001, BUSY = 0x2019, NOT_READY = 0xA102;

    static final class Resp {
        int code;
        int[] params;
        byte[] data;
    }

    private final Socket cmd;
    private final DataInputStream cin;
    private final OutputStream cout;
    private Socket evt;
    private int tid = 0;
    final String cameraName;

    Ptp(String host, byte[] guid, String name) throws IOException {
        cmd = new Socket();
        cmd.connect(new InetSocketAddress(host, 15740), 10000);
        cmd.setSoTimeout(20000);
        cmd.setTcpNoDelay(true);
        cin = new DataInputStream(cmd.getInputStream());
        cout = cmd.getOutputStream();
        byte[] nm = (name + "\0").getBytes(StandardCharsets.UTF_16LE);
        ByteBuffer b = le(16 + nm.length + 4);
        b.put(guid).put(nm).putShort((short) 0).putShort((short) 1);
        send(cout, 1, b.array());
        Pkt p = read(cin);
        if (p.type != 2) throw new IOException("PTP/IP init refused (" + p.type + ")");
        ByteBuffer a = ByteBuffer.wrap(p.data).order(ByteOrder.LITTLE_ENDIAN);
        int conn = a.getInt();
        String cam = new String(p.data, 20, Math.max(0, p.data.length - 20), StandardCharsets.UTF_16LE);
        int z = cam.indexOf('\0');
        cameraName = (z >= 0 ? cam.substring(0, z) : cam).trim();

        evt = new Socket();
        evt.connect(new InetSocketAddress(host, 15740), 10000);
        evt.setSoTimeout(20000);
        DataInputStream ein = new DataInputStream(evt.getInputStream());
        OutputStream eout = evt.getOutputStream();
        send(eout, 3, le(4).putInt(conn).array());
        if (read(ein).type != 4) throw new IOException("PTP/IP event channel refused");
        evt.setSoTimeout(0);
        Thread t = new Thread(() -> {            // drain the event channel, answer pings
            try {
                while (true) {
                    Pkt e = read(ein);
                    if (e.type == 13) synchronized (eout) { send(eout, 14, new byte[0]); }
                }
            } catch (IOException ignored) {
            }
        }, "ptp-events");
        t.setDaemon(true);
        t.start();
    }

    Resp op(int code, int... params) throws IOException {
        return op(code, null, params);
    }

    Resp op(int code, byte[] dataOut, int... params) throws IOException {
        int id = ++tid;
        ByteBuffer b = le(10 + 4 * params.length);
        b.putInt(dataOut != null ? 2 : 1).putShort((short) code).putInt(id);
        for (int p : params) b.putInt(p);
        send(cout, 6, b.array());
        if (dataOut != null) {
            send(cout, 9, le(12).putInt(id).putLong(dataOut.length).array());
            ByteBuffer d = le(4 + dataOut.length);
            d.putInt(id).put(dataOut);
            send(cout, 12, d.array());
        }
        ByteArrayOutputStream in = new ByteArrayOutputStream();
        while (true) {
            Pkt p = read(cin);
            if (p.type == 10 || p.type == 12) {
                in.write(p.data, 4, p.data.length - 4);
            } else if (p.type == 7) {
                ByteBuffer r = ByteBuffer.wrap(p.data).order(ByteOrder.LITTLE_ENDIAN);
                Resp resp = new Resp();
                resp.code = r.getShort() & 0xffff;
                r.getInt();
                int n = r.remaining() / 4;
                resp.params = new int[n];
                for (int i = 0; i < n; i++) resp.params[i] = r.getInt();
                resp.data = in.toByteArray();
                return resp;
            } else if (p.type == 13) {
                send(cout, 14, new byte[0]);
            } else if (p.type != 9) {
                throw new IOException("unexpected PTP/IP packet " + p.type);
            }
        }
    }

    /** Canon EOS SetDevicePropValueEx with a 32-bit value. */
    Resp setProp(int prop, int value) throws IOException {
        return op(0x9110, le(12).putInt(12).putInt(prop).putInt(value).array());
    }

    @Override
    public void close() {
        try { cmd.close(); } catch (IOException ignored) { }
        try { if (evt != null) evt.close(); } catch (IOException ignored) { }
    }

    // ---- framing ----
    private static final class Pkt {
        int type;
        byte[] data;
    }

    static ByteBuffer le(int n) {
        return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void send(OutputStream o, int type, byte[] payload) throws IOException {
        ByteBuffer h = le(8 + payload.length);
        h.putInt(8 + payload.length).putInt(type).put(payload);
        o.write(h.array());
        o.flush();
    }

    private static Pkt read(DataInputStream in) throws IOException {
        byte[] h = new byte[8];
        in.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int len = b.getInt();
        Pkt p = new Pkt();
        p.type = b.getInt();
        if (len < 8 || len > 64 * 1024 * 1024) throw new IOException("bad PTP/IP length " + len);
        p.data = new byte[len - 8];
        in.readFully(p.data);
        return p;
    }
}
