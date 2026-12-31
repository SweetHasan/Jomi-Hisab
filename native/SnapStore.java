package com.jomihisab.app;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The phone's own copy of everything in the app, kept outside the web page, from which every app backup is made.
 * Up to v2.0.27 one file (jomi-snap.json) with all records, photos and PDFs was written again after every change.
 * Here only what changed is written:
 *   recs.log   one line per change: P id sig fileIds json, or D id. The last line for an id counts.
 *   files/ID   one file per photo or PDF (the text of its data URL, as it stands inside a JSON string).
 * The old jomi-snap.json is never touched: photos already in it are read from there (base.idx says where each one is).
 * Plain Java on purpose, so it can be tested on a computer.
 */
class SnapStore {
    static final Charset U8 = Charset.forName("UTF-8");
    static final String ORG = "~org", READY = "~ready";

    static final class Rec { String sig, fids; long off; int len; }
    static final class Done { int recs, files; List<String> missing = new ArrayList<>(); }

    private final File dir, log, files, base, idx;
    private LinkedHashMap<String, Rec> map;
    private long size, live;
    private Map<String, long[]> baseIdx;
    private long recsOff = -1, recsLen = 0;

    SnapStore(File dir, File base) {
        this.dir = dir;
        this.base = base;
        this.log = new File(dir, "recs.log");
        this.files = new File(dir, "files");
        this.idx = new File(dir, "base.idx");
    }

    static boolean okId(String s) { return s != null && s.matches("[A-Za-z0-9_~-]{2,90}"); }

    // ------------------------------------------------------------------ records
    private void load() throws IOException {
        if (map != null) return;
        LinkedHashMap<String, Rec> m = new LinkedHashMap<>();
        long good = 0, lv = 0;
        if (log.exists()) {
            try (Bytes in = new Bytes(log)) {
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                while (true) {
                    head.reset();
                    int tabs = 0, c;
                    boolean del = false;
                    // the part before the json: P id sig fids   (or D id)
                    while ((c = in.read()) >= 0 && c != '\n') {
                        if (c == '\t' && ++tabs == 4) break;
                        head.write(c);
                    }
                    if (c < 0) break;
                    String[] h = head.toString("UTF-8").split("\t", -1);
                    if (c == '\n') {
                        del = h.length == 2 && "D".equals(h[0]);
                        if (del) { Rec o = m.remove(h[1]); if (o != null) lv -= o.len; }
                        good = in.pos();
                        continue;
                    }
                    long off = in.pos();
                    if (!in.skipTo('\n')) break;
                    Rec r = new Rec();
                    r.sig = h[2];
                    r.fids = h[3];
                    r.off = off;
                    r.len = (int) (in.pos() - 1 - off);
                    Rec o = m.put(h[1], r);
                    lv += r.len - (o == null ? 0 : o.len);
                    good = in.pos();
                }
            }
            if (good < log.length()) {
                // the phone went off in the middle of a line: drop that unfinished line
                try (RandomAccessFile f = new RandomAccessFile(log, "rw")) { f.setLength(good); }
            }
        }
        map = m;
        size = good;
        live = lv;
    }

    /** Each item is {id, sig, fileIds, json}. Written and flushed to the disk before this returns. */
    synchronized void put(List<String[]> items, List<String> dels) throws IOException {
        load();
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        List<Object[]> add = new ArrayList<>();
        for (String[] it : items) {
            if (!okId(it[0]) || it[3] == null || it[3].indexOf('\n') >= 0) throw new IOException("bad record");
            bo.write(("P\t" + it[0] + "\t" + clean(it[1]) + "\t" + clean(it[2]) + "\t").getBytes(U8));
            byte[] j = it[3].getBytes(U8);
            Rec r = new Rec();
            r.sig = clean(it[1]);
            r.fids = clean(it[2]);
            r.off = size + bo.size();
            r.len = j.length;
            bo.write(j);
            bo.write('\n');
            add.add(new Object[]{it[0], r});
        }
        if (dels != null) for (String d : dels) if (okId(d) && map.containsKey(d)) {
            bo.write(("D\t" + d + "\n").getBytes(U8));
            add.add(new Object[]{d, null});
        }
        if (bo.size() == 0) return;
        try (FileOutputStream os = new FileOutputStream(log, true)) {
            bo.writeTo(os);
            os.flush();
            os.getFD().sync();
        } catch (IOException e) {
            map = null; // read the file again next time; load() drops an unfinished line
            throw e;
        }
        size += bo.size();
        for (Object[] a : add) {
            Rec r = (Rec) a[1], o = r == null ? map.remove((String) a[0]) : map.put((String) a[0], r);
            live += (r == null ? 0 : r.len) - (o == null ? 0 : o.len);
        }
        if (size > 1_000_000L + live * 2) compact();
    }

    private static String clean(String s) { return s == null ? "" : s.replaceAll("[\\t\\n\\r]", ""); }

    /** Writes the log again without lines that no longer count. The old file stays until the new one is complete. */
    private void compact() throws IOException {
        File t = new File(dir, "recs.tmp");
        LinkedHashMap<String, Rec> m = new LinkedHashMap<>();
        long at = 0;
        try (RandomAccessFile in = new RandomAccessFile(log, "r"); FileOutputStream fo = new FileOutputStream(t); BufferedOutputStream os = new BufferedOutputStream(fo, 262144)) {
            for (Map.Entry<String, Rec> e : map.entrySet()) {
                Rec r = e.getValue(), n = new Rec();
                byte[] h = ("P\t" + e.getKey() + "\t" + r.sig + "\t" + r.fids + "\t").getBytes(U8);
                os.write(h);
                byte[] j = new byte[r.len];
                in.seek(r.off);
                in.readFully(j);
                os.write(j);
                os.write('\n');
                n.sig = r.sig;
                n.fids = r.fids;
                n.off = at + h.length;
                n.len = r.len;
                m.put(e.getKey(), n);
                at += h.length + r.len + 1;
            }
            os.flush();
            fo.getFD().sync();
        }
        if (!t.renameTo(log)) { //noinspection ResultOfMethodCallIgnored
            t.delete();
            return;
        }
        map = m;
        size = at;
    }

    synchronized boolean ready() throws IOException { load(); return map.containsKey(READY); }

    synchronized void setReady() throws IOException {
        if (ready()) return;
        List<String[]> l = new ArrayList<>();
        l.add(new String[]{READY, "1", "", "{}"});
        put(l, null);
    }

    /** "id sig" lines, for the app to compare with what it has. */
    synchronized String recState() throws IOException {
        load();
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Rec> e : map.entrySet()) b.append(e.getKey()).append(' ').append(e.getValue().sig).append('\n');
        return b.toString();
    }

    synchronized String fileState() throws IOException {
        StringBuilder b = new StringBuilder();
        String[] l = files.list();
        if (l != null) for (String n : l) if (!n.endsWith(".tmp")) b.append(n).append('\n');
        return b.toString();
    }

    synchronized String baseState() throws IOException {
        StringBuilder b = new StringBuilder();
        for (String k : baseIndex().keySet()) b.append(k).append('\n');
        return b.toString();
    }

    /** All records as a JSON array, from here or, if this copy was never filled, from the old jomi-snap.json. */
    synchronized String recsJson() throws IOException {
        load();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (!ready()) {
            baseIndex();
            if (recsOff < 0 || recsLen > 60_000_000L) return "[]";
            byte[] b = new byte[(int) recsLen];
            try (RandomAccessFile in = new RandomAccessFile(base, "r")) { in.seek(recsOff); in.readFully(b); }
            return new String(b, U8);
        }
        bo.write('[');
        writeRecs(bo, null);
        bo.write(']');
        return bo.toString("UTF-8");
    }

    private int writeRecs(OutputStream os, List<String> fids) throws IOException {
        int n = 0;
        if (map.isEmpty()) return 0;
        try (RandomAccessFile in = new RandomAccessFile(log, "r")) {
            // the log is read through once in blocks; records are written in the order they were added
            byte[] j = new byte[8192];
            for (Map.Entry<String, Rec> e : map.entrySet()) {
                if (e.getKey().charAt(0) == '~') continue;
                Rec r = e.getValue();
                if (j.length < r.len) j = new byte[r.len * 2];
                in.seek(r.off);
                in.readFully(j, 0, r.len);
                if (n++ > 0) os.write(',');
                os.write(j, 0, r.len);
                if (fids != null && !r.fids.isEmpty()) for (String f : r.fids.split(",")) fids.add(f);
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ photos and PDFs
    synchronized void filePut(String id, String data) throws IOException {
        if (!okId(id) || data == null) throw new IOException("bad file");
        //noinspection ResultOfMethodCallIgnored
        files.mkdirs();
        File t = new File(files, id + ".tmp"), f = new File(files, id);
        boolean plain = true;
        for (int i = 0, n = data.length(); i < n; i++) {
            char c = data.charAt(i);
            if (c < 0x20 || c > 0x7e || c == '"' || c == '\\') { plain = false; break; }
        }
        if (!plain) data = escape(data);
        try (FileOutputStream os = new FileOutputStream(t)) {
            byte[] b = new byte[65536];
            for (int i = 0, n = data.length(); i < n; ) {
                int k = Math.min(b.length, n - i);
                //noinspection deprecation
                data.getBytes(i, i + k, b, 0);
                os.write(b, 0, k);
                i += k;
            }
            os.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            t.delete();
            throw e;
        }
        if (!t.renameTo(f)) throw new IOException("rename");
    }

    /** As it stands inside a JSON string, ASCII only. */
    static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 64);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c > 0x7e) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.toString();
    }

    synchronized void fileDel(String id) {
        if (okId(id)) //noinspection ResultOfMethodCallIgnored
            new File(files, id).delete();
    }

    /** The text of one file (inside a JSON string), or null. */
    synchronized String fileGet(String id) throws IOException {
        if (!okId(id)) return null;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        return copyFile(id, bo) ? bo.toString("UTF-8") : null;
    }

    private boolean copyFile(String id, OutputStream os) throws IOException {
        File f = new File(files, id);
        byte[] b = new byte[65536];
        int n;
        if (f.exists()) {
            try (InputStream in = new FileInputStream(f)) { while ((n = in.read(b)) > 0) os.write(b, 0, n); }
            return true;
        }
        long[] p = baseIndex().get(id);
        if (p == null) return false;
        try (RandomAccessFile in = new RandomAccessFile(base, "r")) {
            in.seek(p[0]);
            long left = p[1];
            while (left > 0) {
                n = in.read(b, 0, (int) Math.min(b.length, left));
                if (n < 0) throw new EOFException();
                os.write(b, 0, n);
                left -= n;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ the old jomi-snap.json
    private Map<String, long[]> baseIndex() throws IOException {
        if (baseIdx != null) return baseIdx;
        Map<String, long[]> m = new LinkedHashMap<>();
        if (!base.exists()) { baseIdx = m; return m; }
        String want = "V1\t" + base.length() + "\t" + base.lastModified();
        if (idx.exists()) {
            String[] l = new String(all(idx), U8).split("\n");
            if (l.length > 2 && l[0].equals(want) && l[l.length - 1].equals("END")) {
                String[] r = l[1].split("\t");
                recsOff = Long.parseLong(r[0]);
                recsLen = Long.parseLong(r[1]);
                for (int i = 2; i < l.length - 1; i++) { String[] p = l[i].split("\t"); m.put(p[0], new long[]{Long.parseLong(p[1]), Long.parseLong(p[2])}); }
                baseIdx = m;
                return m;
            }
        }
        recsOff = -1;
        recsLen = 0;
        try (Bytes in = new Bytes(base)) {
            in.need('{');
            while (true) {
                String key = in.string();
                in.need(':');
                if ("photos".equals(key)) {
                    in.need('{');
                    if (in.peek() == '}') in.ws();
                    else while (true) {
                        String id = in.string();
                        in.need(':');
                        if (in.ws() != '"') throw new IOException("photo");
                        long off = in.pos();
                        in.endString();
                        if (okId(id)) m.put(id, new long[]{off, in.pos() - 1 - off});
                        int c = in.ws();
                        if (c == '}') break;
                        if (c != ',') throw new IOException("photos");
                    }
                } else {
                    in.peek();
                    long off = in.pos();
                    in.value();
                    if ("recs".equals(key)) { recsOff = off; recsLen = in.pos() - off; }
                }
                int c = in.ws();
                if (c == '}') break;
                if (c != ',') throw new IOException("top");
            }
        } catch (IOException ignored) {
            // the old file may be cut short; every photo found complete before that point still counts
        }
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        StringBuilder b = new StringBuilder(want).append('\n').append(recsOff).append('\t').append(recsLen).append('\n');
        for (Map.Entry<String, long[]> e : m.entrySet()) b.append(e.getKey()).append('\t').append(e.getValue()[0]).append('\t').append(e.getValue()[1]).append('\n');
        b.append("END");
        try (FileOutputStream os = new FileOutputStream(idx)) { os.write(b.toString().getBytes(U8)); }
        baseIdx = m;
        return m;
    }

    static byte[] all(File f) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        try (InputStream in = new FileInputStream(f)) { while ((n = in.read(b)) > 0) bo.write(b, 0, n); }
        return bo.toByteArray();
    }

    // ------------------------------------------------------------------ backup file, same format as always
    /** Writes one complete backup file: all records, photos and PDFs. Reads and writes in small pieces. */
    synchronized Done compose(File out, String at) throws IOException {
        load();
        Done d = new Done();
        List<String> fids = new ArrayList<>();
        try (FileOutputStream fo = new FileOutputStream(out); BufferedOutputStream os = new BufferedOutputStream(fo, 262144)) {
            os.write(("{\"app\":\"jomi-hisab\",\"v\":2,\"at\":\"" + at + "\",\"org\":").getBytes(U8));
            Rec o = map.get(ORG);
            if (o == null) os.write('{');
            else {
                byte[] j = new byte[o.len];
                try (RandomAccessFile in = new RandomAccessFile(log, "r")) { in.seek(o.off); in.readFully(j); }
                os.write(j);
            }
            os.write((o == null ? "},\"recs\":[" : ",\"recs\":[").getBytes(U8));
            d.recs = writeRecs(os, fids);
            os.write("],\"photos\":{".getBytes(U8));
            Set<String> seen = new HashSet<>();
            for (String id : fids) {
                if (!okId(id) || !seen.add(id)) continue;
                if (!new File(files, id).exists() && !baseIndex().containsKey(id)) { d.missing.add(id); continue; }
                os.write(((d.files > 0 ? "," : "") + "\"" + id + "\":\"").getBytes(U8));
                copyFile(id, os);
                os.write('"');
                d.files++;
            }
            os.write("}}".getBytes(U8));
            os.flush();
            fo.getFD().sync();
        }
        return d;
    }

    /** Bytes of a file with the position, and just enough JSON to walk over a backup file of any size. */
    static final class Bytes implements java.io.Closeable {
        private final InputStream in;
        private final byte[] b = new byte[262144];
        private int p = 0, n = 0;
        private long before = 0;

        Bytes(File f) throws IOException { in = new FileInputStream(f); }

        long pos() { return before + p; }

        private boolean fill() throws IOException {
            before += n;
            p = 0;
            n = Math.max(0, in.read(b));
            return n > 0;
        }

        int read() throws IOException { return p < n || fill() ? b[p++] & 255 : -1; }

        boolean skipTo(int ch) throws IOException {
            while (true) {
                while (p < n) if (b[p++] == ch) return true;
                if (!fill()) return false;
            }
        }

        int ws() throws IOException {
            int c;
            do c = read(); while (c == ' ' || c == '\n' || c == '\r' || c == '\t');
            if (c < 0) throw new EOFException();
            return c;
        }

        /** Skips blanks and shows the next byte without taking it. */
        int peek() throws IOException { int c = ws(); p--; return c; }

        void need(int ch) throws IOException { if (ws() != ch) throw new IOException("json"); }

        void endString() throws IOException {
            while (true) {
                while (p < n) {
                    byte c = b[p++];
                    if (c == '"') return;
                    if (c == '\\' && read() < 0) throw new EOFException();
                }
                if (!fill()) throw new EOFException();
            }
        }

        String string() throws IOException {
            need('"');
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            int c;
            while ((c = read()) != '"') {
                if (c < 0) throw new EOFException();
                bo.write(c);
                if (c == '\\') bo.write(read());
            }
            return bo.toString("UTF-8");
        }

        void value() throws IOException {
            int c = ws();
            if (c == '"') { endString(); return; }
            if (c == '{' || c == '[') {
                int depth = 1;
                while (depth > 0) {
                    c = read();
                    if (c < 0) throw new EOFException();
                    if (c == '"') endString();
                    else if (c == '{' || c == '[') depth++;
                    else if (c == '}' || c == ']') depth--;
                }
                return;
            }
            // number, true, false, null: up to the next separator
            while (true) {
                c = read();
                if (c < 0) throw new EOFException();
                if (c == ',' || c == '}' || c == ']') { p--; return; }
            }
        }

        @Override
        public void close() throws IOException { in.close(); }
    }
}
