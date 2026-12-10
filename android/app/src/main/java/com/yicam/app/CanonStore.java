package com.yicam.app;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Photos and videos on the Canon's SD card, read over the live PTP session (standard PTP object ops). */
final class CanonStore {
    static final class Item {
        int handle, sid, format;
        long size;
        String name = "", date = "";
        boolean dir, video;

        String label() {
            String d = date.length() >= 13 ? date.substring(6, 8) + "/" + date.substring(4, 6) + " " + date.substring(9, 11) + ":" + date.substring(11, 13) : "";
            return (video ? "🎬 " : "") + name + "\n" + d + " · " + mb(size);
        }
    }

    interface Progress { void update(long done, long total); }

    private final CanonLink link;
    private final Map<Integer, Item> infos = Collections.synchronizedMap(new HashMap<>());
    private final Map<Integer, List<Integer>> folderHandles = Collections.synchronizedMap(new HashMap<>());

    CanonStore(CanonLink link) { this.link = link; }

    static String mb(long b) {
        return b >= 1_000_000_000L ? String.format(Locale.US, "%.2f GB", b / 1e9) : String.format(Locale.US, "%.1f MB", b / 1e6);
    }

    void invalidate() { folderHandles.clear(); }

    /** DCIM sub-folders (newest first). */
    List<Item> folders() throws IOException {
        return link.call(p -> {
            List<Item> out = new ArrayList<>();
            Ptp.Resp r = p.op(0x1004);
            if (r.code != Ptp.OK || r.data.length < 4) return out;
            ByteBuffer b = ByteBuffer.wrap(r.data).order(ByteOrder.LITTLE_ENDIAN);
            int n = b.getInt();
            for (int i = 0; i < n; i++) {
                int sid = b.getInt();
                for (int h : handles(p, sid, 0xFFFFFFFF)) {
                    Item root = info(p, h);
                    if (root == null || !root.dir) continue;
                    for (int h2 : handles(p, sid, h)) {
                        Item f = info(p, h2);
                        if (f != null && f.dir) out.add(f);
                    }
                }
            }
            Collections.sort(out, (a, c) -> c.name.compareTo(a.name));
            return out;
        }, 60000);
    }

    /** Files of a folder, newest first, one page at a time. total[0] receives the folder size. */
    List<Item> files(Item folder, int offset, int limit, int[] total) throws IOException {
        return link.call(p -> {
            List<Integer> hs = folderHandles.get(folder.handle);
            if (hs == null) {
                hs = handles(p, folder.sid, folder.handle);
                Collections.reverse(hs);
                folderHandles.put(folder.handle, hs);
            }
            total[0] = hs.size();
            List<Item> out = new ArrayList<>();
            for (int i = offset; i < Math.min(hs.size(), offset + limit); i++) {
                Item it = info(p, hs.get(i));
                if (it != null && !it.dir) out.add(it);
            }
            return out;
        }, 60000);
    }

    byte[] thumb(int h) throws IOException {
        return link.call(p -> {
            Ptp.Resp r = p.op(0x100A, h);
            return r.code == Ptp.OK ? r.data : null;
        }, 30000);
    }

    byte[] object(int h) throws IOException {
        return link.call(p -> {
            Ptp.Resp r = p.op(0x1009, h);
            return r.code == Ptp.OK ? r.data : null;
        }, 120000);
    }

    /** Copies a file in 1 MB pieces, so live view keeps running between them. */
    void download(Item it, OutputStream out, Progress prog) throws IOException {
        long done = 0;
        while (done < it.size) {
            final int off = (int) done, n = (int) Math.min(1 << 20, it.size - done);
            byte[] chunk = link.call(p -> {
                Ptp.Resp r = p.op(0x101B, it.handle, off, n);
                if (r.code != Ptp.OK) throw new IOException(String.format(Locale.US, "read 0x%04x", r.code));
                return r.data;
            }, 120000);
            if (chunk == null || chunk.length == 0) throw new IOException("empty read");
            out.write(chunk);
            done += chunk.length;
            prog.update(done, it.size);
        }
    }

    private static List<Integer> handles(Ptp p, int sid, int parent) throws IOException {
        List<Integer> out = new ArrayList<>();
        Ptp.Resp r = p.op(0x1007, sid, 0, parent);
        if (r.code != Ptp.OK || r.data.length < 4) return out;
        ByteBuffer b = ByteBuffer.wrap(r.data).order(ByteOrder.LITTLE_ENDIAN);
        int n = b.getInt();
        for (int i = 0; i < n && b.remaining() >= 4; i++) out.add(b.getInt());
        return out;
    }

    private Item info(Ptp p, int h) throws IOException {
        Item c = infos.get(h);
        if (c != null) return c;
        Ptp.Resp r = p.op(0x1008, h);
        if (r.code != Ptp.OK || r.data.length < 53) return null;
        ByteBuffer b = ByteBuffer.wrap(r.data).order(ByteOrder.LITTLE_ENDIAN);
        Item it = new Item();
        it.handle = h;
        it.sid = b.getInt(0);
        it.format = b.getShort(4) & 0xffff;
        it.size = b.getInt(8) & 0xffffffffL;
        it.dir = it.format == 0x3001;
        int[] at = {52};
        it.name = pstr(r.data, at);
        it.date = pstr(r.data, at);
        String u = it.name.toUpperCase(Locale.US);
        it.video = u.endsWith(".MP4") || u.endsWith(".MOV") || u.endsWith(".AVI") || u.endsWith(".MTS");
        infos.put(h, it);
        return it;
    }

    private static String pstr(byte[] d, int[] at) {
        int o = at[0];
        if (o >= d.length) return "";
        int n = d[o] & 0xff;
        int len = Math.max(0, Math.min(2 * n, d.length - o - 1));
        String s = new String(d, o + 1, len, StandardCharsets.UTF_16LE);
        at[0] = o + 1 + 2 * n;
        int z = s.indexOf('\0');
        return z >= 0 ? s.substring(0, z) : s;
    }
}
