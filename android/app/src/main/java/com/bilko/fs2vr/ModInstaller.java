package com.bilko.fs2vr;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Runs a Nebula.Plan: downloads every archive of the packages to install (resumable, sha256
 * checked, FSNebula mirrors in turn), unpacks it into <mod folder>/<dest> like Knossos.NET does,
 * and writes the mod's mod.json when a mod is complete. Big ship / planet / effect textures
 * (data/maps, data/effects, DDS of 2048 pixels or more, not cockpits) lose their top mip level
 * while unpacking, as loose files and inside the .vp archives the mods ship: half the size on
 * the headset, faster loading. Plain Java (no Android classes) so it can be tested on a PC.
 *
 * Progress survives interruptions: downloads go to <state>/<sha>.part and continue with HTTP
 * Range requests; <state>/<mod folder>_<sha>.done marks an unpacked archive.
 */
public final class ModInstaller implements Runnable {
    public static final int IDLE = 0, DOWNLOADING = 1, VERIFYING = 2, EXTRACTING = 3, DONE = 4, FAILED = 5, CANCELLED = 6;
    /** Textures at least this large (with mipmaps) are halved. */
    public static final int SHRINK_MIN = 2048;
    /** Space kept free on the headset. */
    public static final long RESERVE = 300_000_000L;

    public interface Space { long free(); }

    // Read by the UI thread.
    public volatile int phase = IDLE;
    public volatile int index, count;
    public volatile String current = "", error;
    public volatile long doneBytes, totalBytes;   // download sizes of all archives (unpacking counts the archive size)
    public volatile long stepDone, stepTotal;     // current download / check / unpack step
    public volatile long downloaded;              // bytes received from the network (for the speed)
    public volatile int shrunk;                   // textures halved so far
    public volatile boolean cancel;
    /** Optional log of the downloads (mirror, speed, retries). */
    public java.util.function.Consumer<String> log;

    private void log(String s) {
        java.util.function.Consumer<String> l = log;
        if (l != null) l.accept(s);
    }

    public final Nebula.Plan plan;
    private final File stateDir;
    private final boolean shrink;
    private final Space space;

    public ModInstaller(Nebula.Plan plan, File stateDir, boolean shrink, Space space) {
        this.plan = plan;
        this.stateDir = stateDir;
        this.shrink = shrink;
        this.space = space;
        this.count = plan.files();
        this.totalBytes = Math.max(1, plan.download());
    }

    public boolean isRunning() {
        int p = phase;
        return p == DOWNLOADING || p == VERIFYING || p == EXTRACTING;
    }

    @Override
    public void run() {
        phase = DOWNLOADING;
        try {
            if (!stateDir.isDirectory() && !stateDir.mkdirs()) throw new IOException("cannot create " + stateDir);
            for (Nebula.Step st : plan.steps) {
                if (!st.dir.isDirectory() && !st.dir.mkdirs()) throw new IOException("cannot create " + st.dir);
                Set<String> have = new LinkedHashSet<>();
                File mj = new File(st.dir, Nebula.MOD_JSON);
                if (mj.isFile()) for (Nebula.Installed in : Nebula.installed(st.dir.getParentFile()))
                    if (in.dir.equals(st.dir)) have.addAll(in.packages);
                for (Nebula.Package p : st.todo) {
                    for (Nebula.FileRef f : p.files) {
                        index++;
                        current = st.mod.title + ": " + f.filename;
                        installFile(st, f);
                    }
                    have.add(p.name);
                    // record each finished package: an interrupted install keeps what is complete
                    Nebula.writeInstalled(st.dir, st.mod, have);
                }
                if (st.todo.isEmpty() && !mj.isFile()) Nebula.writeInstalled(st.dir, st.mod, st.want);
            }
            // all done: drop the markers
            File[] left = stateDir.listFiles();
            if (left != null) for (File f : left) if (f.getName().endsWith(".done")) f.delete();
            phase = DONE;
        } catch (Throwable t) {
            error = cancel ? "cancelled" : (t.getMessage() != null ? t.getMessage() : t.toString());
            phase = cancel ? CANCELLED : FAILED;
        }
    }

    private void installFile(Nebula.Step st, Nebula.FileRef f) throws IOException {
        String key = f.sha256 != null ? f.sha256 : Nebula.safe(st.mod.id + "_" + f.filename);
        File done = new File(stateDir, st.dir.getName() + "_" + key + ".done");
        if (done.exists()) {
            doneBytes += f.size;
            return;
        }
        File dest = new File(st.dir, f.dest == null ? "" : f.dest);
        if (!inside(st.dir, dest)) throw new IOException("bad install folder " + f.dest + " in " + st.mod.id);
        File arc = new File(stateDir, key + ext(f.filename));
        long base = doneBytes;
        if (!(arc.isFile() && arc.length() == f.size)) download(f, arc, base);
        else doneBytes = base + f.size / 2;
        doneBytes = base + f.size / 2;
        extract(f, arc, dest, base + f.size / 2, f.size - f.size / 2);
        if (!done.createNewFile() && !done.exists()) throw new IOException("cannot write " + done);
        arc.delete();
        doneBytes = base + f.size;
    }

    private static String ext(String name) {
        String l = name.toLowerCase(Locale.ROOT);
        if (l.endsWith(".7z")) return ".7z";
        if (l.endsWith(".zip")) return ".zip";
        int dot = l.lastIndexOf('.');
        return dot >= 0 ? l.substring(dot) : "";
    }

    static boolean inside(File root, File f) throws IOException {
        String r = root.getCanonicalPath(), p = f.getCanonicalPath();
        return p.equals(r) || p.startsWith(r + File.separator);
    }

    // ---- download ------------------------------------------------------------------------------

    private void download(Nebula.FileRef f, File arc, long base) throws IOException {
        File part = new File(arc.getPath() + ".part");
        long half = f.size / 2;  // downloading is the first half of a file's progress, unpacking the second
        IOException last = null;
        int tries = Math.max(6, f.urls.size() * 2);
        for (int attempt = 0; attempt < tries; attempt++) {
            if (cancel) throw new IOException("cancelled");
            String url = f.urls.get(attempt % f.urls.size());
            try {
                long need = f.size - (part.exists() ? part.length() : 0) + RESERVE;
                if (space != null && space.free() < need)
                    throw new NoSpace("Not enough free space for " + f.filename + ": " + mb(need) + " needed, " + mb(space.free()) + " free.");
                long t0 = System.currentTimeMillis(), before = downloaded;
                fetch(url, part, f.size, base, half);
                long ms = Math.max(1, System.currentTimeMillis() - t0);
                log(String.format(Locale.US, "%s: %s from %s in %.1f s (%.1f MB/s)", f.filename, mb(downloaded - before),
                        new URL(url).getHost(), ms / 1000.0, (downloaded - before) / 1e3 / ms));
                if (f.sha256 != null) {
                    phase = VERIFYING;
                    String sum = sha256(part);
                    if (!sum.equalsIgnoreCase(f.sha256)) {
                        part.delete();
                        last = new IOException("checksum mismatch for " + f.filename);
                        log(f.filename + ": checksum mismatch from " + new URL(url).getHost());
                        continue;
                    }
                }
                arc.delete();
                if (!part.renameTo(arc)) throw new IOException("cannot rename " + part);
                return;
            } catch (NoSpace e) {
                throw e;
            } catch (IOException e) {
                last = e;
                if (cancel) throw e;
                log(f.filename + ": " + new URL(url).getHost() + " failed: " + e);
                try {
                    Thread.sleep(1500L * Math.min(attempt + 1, 5));
                } catch (InterruptedException ie) {
                    throw new IOException("interrupted");
                }
            }
        }
        throw new IOException("Download of " + f.filename + " failed: " + (last != null ? last.getMessage() : "?"));
    }

    static final class NoSpace extends IOException {
        NoSpace(String m) { super(m); }
    }

    static String mb(long b) {
        return b >= 1_000_000_000L ? String.format(Locale.US, "%.1f GB", b / 1e9) : String.format(Locale.US, "%d MB", b / 1_000_000L);
    }

    private void fetch(String url, File part, long size, long base, long weight) throws IOException {
        long have = part.exists() ? part.length() : 0;
        if (have > size) {
            part.delete();
            have = 0;
        }
        phase = DOWNLOADING;
        stepTotal = size;
        stepDone = have;
        doneBytes = base + scale(have, size, weight);
        if (have == size && size > 0) return;

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);   // a mirror that doesn't answer: try the next one soon
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", Nebula.AGENT);
        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            int code = c.getResponseCode();
            boolean append;
            if (code == 206) {
                String cr = c.getHeaderField("Content-Range");
                if (cr != null && !cr.startsWith("bytes " + have + "-")) throw new IOException("bad Content-Range " + cr);
                append = true;
            } else if (code == 200) {
                append = false;
                have = 0;
            } else {
                throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
            }
            stepDone = have;
            byte[] buf = new byte[1 << 16];
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel) throw new IOException("cancelled");
                    out.write(buf, 0, n);
                    have += n;
                    stepDone = have;
                    doneBytes = base + scale(have, size, weight);
                    downloaded += n;
                    if (size > 0 && have > size) throw new IOException("server sent too much data");
                }
            }
        } finally {
            c.disconnect();
        }
        if (size > 0 && have != size) throw new IOException("connection closed early");
    }

    private static long scale(long v, long total, long weight) {
        return total <= 0 ? 0 : (long) ((double) v / total * weight);
    }

    private String sha256(File f) throws IOException {
        stepTotal = f.length();
        stepDone = 0;
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancel) throw new IOException("cancelled");
                md.update(buf, 0, n);
                stepDone += n;
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e.toString());
        }
    }

    // ---- archives --------------------------------------------------------------------------------

    /** Sequential reader over a 7z or zip archive. */
    interface Arc extends Closeable {
        boolean next() throws IOException;
        String name();
        long size();
        boolean isDir();
        long time();
        int read(byte[] b, int off, int len) throws IOException;
    }

    static final class SevenZ implements Arc {
        final SevenZFile z;
        SevenZArchiveEntry e;
        SevenZ(File f) throws IOException { z = new SevenZFile(f); }
        public boolean next() throws IOException { return (e = z.getNextEntry()) != null; }
        public String name() { return e.getName(); }
        public long size() { return e.getSize(); }
        public boolean isDir() { return e.isDirectory() || e.isAntiItem(); }
        public long time() { return e.getHasLastModifiedDate() ? e.getLastModifiedDate().getTime() : 0; }
        public int read(byte[] b, int off, int len) throws IOException { return z.read(b, off, len); }
        public void close() throws IOException { z.close(); }
    }

    static final class Zip implements Arc {
        final ZipFile z;
        final Enumeration<ZipArchiveEntry> en;
        ZipArchiveEntry e;
        InputStream in;
        Zip(File f) throws IOException { z = new ZipFile(f); en = z.getEntriesInPhysicalOrder(); }
        public boolean next() throws IOException {
            if (in != null) in.close();
            in = null;
            if (!en.hasMoreElements()) return false;
            e = en.nextElement();
            if (!e.isDirectory()) in = z.getInputStream(e);
            return true;
        }
        public String name() { return e.getName(); }
        public long size() { return e.getSize(); }
        public boolean isDir() { return e.isDirectory(); }
        public long time() { return e.getTime(); }
        public int read(byte[] b, int off, int len) throws IOException { return in == null ? -1 : in.read(b, off, len); }
        public void close() throws IOException { if (in != null) in.close(); z.close(); }
    }

    static Arc open(File f) throws IOException {
        byte[] sig = new byte[6];
        try (InputStream in = new FileInputStream(f)) {
            int n = in.read(sig);
            if (n < 4) throw new IOException("archive too short: " + f.getName());
        }
        if (sig[0] == '7' && sig[1] == 'z' && (sig[2] & 0xff) == 0xBC && (sig[3] & 0xff) == 0xAF) return new SevenZ(f);
        if (sig[0] == 'P' && sig[1] == 'K') return new Zip(f);
        throw new IOException("unsupported archive type: " + f.getName());
    }

    /** A file in a VP directory. */
    static final class VpFile {
        final String path;
        final long offset, size;
        final int time;
        VpFile(String p, long o, long s, int t) { path = p; offset = o; size = s; time = t; }
    }

    /** Reads a VP's header and directory from the current entry (consumes the entry); null if it is no VP. */
    private List<VpFile> scanVp(Arc a, long entrySize, byte[] buf) throws IOException {
        if (entrySize < 16) return null;
        byte[] h = new byte[16];
        readFully(a, h, 16);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(0) != 0x50565056) return null; // "VPVP"
        long dirOff = b.getInt(8) & 0xffffffffL, n = b.getInt(12) & 0xffffffffL;
        if (dirOff < 16 || dirOff + 44 * n != entrySize || n > 2_000_000) return null;
        discard(a, dirOff - 16, buf);
        byte[] dir = new byte[(int) (44 * n)];
        readFully(a, dir, dir.length);
        ByteBuffer d = ByteBuffer.wrap(dir).order(ByteOrder.LITTLE_ENDIAN);
        List<VpFile> files = new ArrayList<>();
        List<String> path = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int off = d.getInt(i * 44), size = d.getInt(i * 44 + 4), time = d.getInt(i * 44 + 40);
            int len = 0;
            while (len < 32 && dir[i * 44 + 8 + len] != 0) len++;
            String name = new String(dir, i * 44 + 8, len, StandardCharsets.ISO_8859_1);
            if (size == 0) { // folders, as FSO reads them (cfilesystem.cpp)
                if (name.equals("..")) { if (!path.isEmpty()) path.remove(path.size() - 1); }
                else path.add(name);
                continue;
            }
            StringBuilder p = new StringBuilder();
            for (String s : path) p.append(s).append('/');
            files.add(new VpFile(p.append(name).toString(), off & 0xffffffffL, size & 0xffffffffL, time));
        }
        // halving needs the files one after the other inside the data area
        List<VpFile> sorted = new ArrayList<>(files);
        Collections.sort(sorted, (x, y) -> Long.compare(x.offset, y.offset));
        long pos = 16;
        for (VpFile f : sorted) {
            if (f.offset < pos || f.offset + f.size > dirOff) return null;
            pos = f.offset + f.size;
        }
        return sorted;
    }

    private void extract(Nebula.FileRef f, File arcFile, File dest, long base, long weight) throws IOException {
        phase = EXTRACTING;
        byte[] buf = new byte[1 << 20];
        // pass 1: sizes, and the directories of the .vp archives inside (to halve their textures)
        long total = 0, vpBytes = 0;
        java.util.Map<String, List<VpFile>> vps = new java.util.HashMap<>();
        try (Arc a = open(arcFile)) {
            while (a.next()) {
                if (a.isDir()) continue;
                total += Math.max(0, a.size());
                if (shrink && a.name().toLowerCase(Locale.ROOT).endsWith(".vp") && a.size() > 16) vpBytes += a.size();
            }
        }
        if (space != null && space.free() < total + RESERVE)
            throw new NoSpace("Not enough free space to unpack " + f.filename + ": " + mb(total + RESERVE) + " needed, " + mb(space.free()) + " free.");
        stepTotal = total + vpBytes;
        stepDone = 0;
        progressBase = base;
        progressWeight = weight;
        if (vpBytes > 0) {
            try (Arc a = open(arcFile)) {
                while (a.next()) {
                    if (cancel) throw new IOException("cancelled");
                    if (a.isDir() || !a.name().toLowerCase(Locale.ROOT).endsWith(".vp") || a.size() <= 16) continue;
                    long before = stepDone;
                    List<VpFile> dir = scanVp(a, a.size(), buf);
                    if (dir != null && hasCandidate(dir)) vps.put(a.name(), dir);
                    discard(a, a.size() - (stepDone - before), buf);
                }
            }
        }
        // pass 2: write the files
        try (Arc a = open(arcFile)) {
            while (a.next()) {
                if (cancel) throw new IOException("cancelled");
                if (a.isDir()) continue;
                String name = a.name().replace('\\', '/');
                while (name.startsWith("./")) name = name.substring(2);
                File out = new File(dest, name);
                if (name.startsWith("/") || name.contains("../") || !inside(dest, out)) throw new IOException("bad path in archive: " + name);
                File dir = out.getParentFile();
                if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
                List<VpFile> vp = vps.get(a.name());
                File tmp = new File(out.getPath() + ".part");
                tmp.delete();
                try (RandomAccessFile o = new RandomAccessFile(tmp, "rw")) {
                    if (vp != null) writeShrunkVp(a, a.size(), vp, o, buf);
                    else writeFile(a, name, a.size(), o, buf);
                }
                out.delete();
                if (!tmp.renameTo(out)) throw new IOException("cannot write " + out);
                if (a.time() > 0) out.setLastModified(a.time());
            }
        }
    }

    private long progressBase, progressWeight;

    private void progress(long n) {
        stepDone += n;
        doneBytes = progressBase + scale(stepDone, Math.max(1, stepTotal), progressWeight);
    }

    static boolean candidate(String path, long size) {
        String l = path.toLowerCase(Locale.ROOT);
        return l.endsWith(".dds") && !l.contains("cockpit") && size > 148
                && (l.startsWith("data/maps/") || l.startsWith("data/effects/") || l.contains("/data/maps/") || l.contains("/data/effects/"));
    }

    private static boolean hasCandidate(List<VpFile> dir) {
        for (VpFile f : dir) if (candidate(f.path, f.size)) return true;
        return false;
    }

    /** Copies a file, halving it if it is a big mipmapped texture. */
    private void writeFile(Arc a, String name, long size, RandomAccessFile out, byte[] buf) throws IOException {
        if (shrink && candidate(name, size)) {
            byte[] head = new byte[148];
            readFully(a, head, 148);
            long skip = topMipBytes(head, size);
            if (skip > 0) {
                int hdr = dx10(head) ? 148 : 128;
                out.write(head, 0, hdr);
                long already = 148 - hdr;  // the rest of the header buffer is top-level data
                discard(a, skip - already, buf);
                copy(a, out, size - 148 - (skip - already), buf);
                shrunk++;
                return;
            }
            out.write(head, 0, 148);
            copy(a, out, size - 148, buf);
            return;
        }
        copy(a, out, size, buf);
    }

    /** Streams a VP with its big textures halved into a new VP (same files, new offsets). */
    private void writeShrunkVp(Arc a, long size, List<VpFile> files, RandomAccessFile out, byte[] buf) throws IOException {
        out.write(new byte[16]);
        long pos = 0;
        List<VpFile> written = new ArrayList<>();
        List<Long> offsets = new ArrayList<>(), sizes = new ArrayList<>();
        for (VpFile f : files) {
            discard(a, f.offset - pos, buf);
            long start = out.getFilePointer();
            writeFile(a, f.path, f.size, out, buf);
            written.add(f);
            offsets.add(start);
            sizes.add(out.getFilePointer() - start);
            pos = f.offset + f.size;
            if (out.getFilePointer() > 0x7fffffffL) throw new IOException("VP too large");
        }
        discard(a, size - pos, buf);
        // directory: folders in order, each entered once
        long dirOffset = out.getFilePointer();
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < written.size(); i++) order.add(i);
        Collections.sort(order, (x, y) -> comparePaths(written.get(x).path, written.get(y).path));
        ByteArrayOutputStreamEx dir = new ByteArrayOutputStreamEx();
        List<String> cur = new ArrayList<>();
        int n = 0;
        for (int idx : order) {
            String[] parts = written.get(idx).path.split("/");
            int common = 0;
            while (common < cur.size() && common < parts.length - 1 && cur.get(common).equalsIgnoreCase(parts[common])) common++;
            for (int i = cur.size(); i > common; i--) { dir.entry(0, 0, "..", 0); n++; cur.remove(cur.size() - 1); }
            for (int i = common; i < parts.length - 1; i++) { dir.entry(0, 0, parts[i], 0); n++; cur.add(parts[i]); }
            dir.entry(offsets.get(idx), sizes.get(idx), parts[parts.length - 1], written.get(idx).time);
            n++;
        }
        for (int i = cur.size(); i > 0; i--) { dir.entry(0, 0, "..", 0); n++; }
        out.write(dir.buf, 0, dir.len);
        ByteBuffer h = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        h.put("VPVP".getBytes(StandardCharsets.US_ASCII)).putInt(2).putInt((int) dirOffset).putInt(n);
        out.seek(0);
        out.write(h.array());
    }

    static int comparePaths(String a, String b) {
        String[] pa = a.toLowerCase(Locale.ROOT).split("/"), pb = b.toLowerCase(Locale.ROOT).split("/");
        for (int i = 0; i < Math.min(pa.length, pb.length); i++) {
            // files sort after the folders of the same level, so each folder is entered once
            boolean fa = i == pa.length - 1, fb = i == pb.length - 1;
            if (fa != fb) return fa ? 1 : -1;
            int c = pa[i].compareTo(pb[i]);
            if (c != 0) return c;
        }
        return pa.length - pb.length;
    }

    private static final class ByteArrayOutputStreamEx {
        byte[] buf = new byte[1 << 16];
        int len;
        void entry(long offset, long size, String name, int time) {
            if (len + 44 > buf.length) buf = java.util.Arrays.copyOf(buf, buf.length * 2);
            ByteBuffer b = ByteBuffer.wrap(buf, len, 44).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt((int) offset).putInt((int) size);
            byte[] nb = name.getBytes(StandardCharsets.ISO_8859_1);
            byte[] fixed = new byte[32];
            System.arraycopy(nb, 0, fixed, 0, Math.min(nb.length, 31));
            b.put(fixed).putInt(time);
            len += 44;
        }
    }

    // ---- DDS halving (same as FotG VR's installer / tools/quest/shrink_textures.py) --------------

    private static boolean dx10(byte[] h) {
        return h[84] == 'D' && h[85] == 'X' && h[86] == '1' && h[87] == '0';
    }

    /**
     * For a DDS that can be halved: rewrites the header in place (half size, one mip less) and
     * returns the byte size of the top level; 0 = leave the file as it is.
     */
    static long topMipBytes(byte[] head, long fileSize) {
        ByteBuffer b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        if (head[0] != 'D' || head[1] != 'D' || head[2] != 'S' || head[3] != ' ') return 0;
        int h = b.getInt(12), w = b.getInt(16), mips = b.getInt(28);
        int pfFlags = b.getInt(80), rgbBits = b.getInt(88), caps2 = b.getInt(112);
        if (mips < 2 || Math.max(w, h) < SHRINK_MIN || (caps2 & 0x200) != 0 || (caps2 & 0x200000) != 0) return 0;
        int block = 0, bpp = 0, hdr = 128;
        if ((pfFlags & 0x4) != 0) {
            String cc = new String(head, 84, 4, StandardCharsets.ISO_8859_1);
            if (cc.equals("DX10")) {
                int dxgi = b.getInt(128), array = b.getInt(140);
                if (array != 1) return 0;
                block = dxgiBlock(dxgi);
                if (block == 0) return 0;
                hdr = 148;
            } else if (cc.equals("DXT1") || cc.equals("ATI1") || cc.equals("BC4U")) {
                block = 8;
            } else if (cc.equals("DXT3") || cc.equals("DXT5") || cc.equals("ATI2") || cc.equals("BC5U")) {
                block = 16;
            } else {
                return 0;
            }
        } else if (rgbBits == 24 || rgbBits == 32) {
            bpp = rgbBits;
        } else {
            return 0;
        }
        long total = 0;
        for (int i = 0; i < mips; i++) total += level(Math.max(1, w >> i), Math.max(1, h >> i), block, bpp);
        if (hdr + total != fileSize) return 0; // layout we don't understand
        long top = level(w, h, block, bpp);
        int nw = Math.max(1, w / 2), nh = Math.max(1, h / 2);
        long pitch = block != 0 ? level(nw, nh, block, bpp) : (long) nw * bpp / 8;
        b.putInt(12, nh).putInt(16, nw).putInt(20, (int) pitch).putInt(28, mips - 1);
        return top;
    }

    private static int dxgiBlock(int f) {
        if ((f >= 70 && f <= 72) || f == 79 || f == 80 || f == 81) return 8;
        if ((f >= 73 && f <= 78) || f == 82 || f == 83 || f == 84 || (f >= 94 && f <= 99)) return 16;
        return 0;
    }

    private static long level(int w, int h, int block, int bpp) {
        if (block != 0) return (long) Math.max(1, (w + 3) / 4) * Math.max(1, (h + 3) / 4) * block;
        return (long) w * h * bpp / 8;
    }

    // ---- stream helpers ----------------------------------------------------------------------

    private void readFully(Arc a, byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = a.read(b, off, len - off);
            if (n <= 0) throw new IOException("archive ended early");
            off += n;
        }
        progress(len);
    }

    private void discard(Arc a, long len, byte[] buf) throws IOException {
        while (len > 0) {
            int n = a.read(buf, 0, (int) Math.min(buf.length, len));
            if (n <= 0) throw new IOException("archive ended early");
            len -= n;
            progress(n);
        }
    }

    private void copy(Arc a, RandomAccessFile out, long len, byte[] buf) throws IOException {
        while (len > 0) {
            if (cancel) throw new IOException("cancelled");
            int n = a.read(buf, 0, (int) Math.min(buf.length, len));
            if (n <= 0) throw new IOException("archive ended early");
            out.write(buf, 0, n);
            len -= n;
            progress(n);
        }
    }
}
