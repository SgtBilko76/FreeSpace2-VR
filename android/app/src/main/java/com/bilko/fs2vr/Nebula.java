package com.bilko.fs2vr;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * FSNebula client (the mod repository behind Knossos.NET): mod list, mod details, installed mods,
 * Knossos.NET's version rules and the dependency resolution of an install. Mods are installed like
 * Knossos.NET does it: one folder per mod version, /sdcard/FS2/<id>-<version>, each archive
 * unpacked into <folder>/<dest>, a mod.json with the installed packages, and launched with
 * -mod built from the mod's mod_flag list. Plain Java + org.json (no Android classes).
 */
public final class Nebula {
    public static final String REPO_URL = "https://fsnebula.org/storage/repo_minimal.json";
    public static final String API_URL = "https://api.fsnebula.org/api/1/mod/json/%s/%s";
    /** Recommended packages up to this size are selected by default; bigger ones are left to the player. */
    public static final long AUTO_RECOMMENDED = 200_000_000L;
    static final String AGENT = "FreeSpace2-VR mod installer";

    // ---- data ------------------------------------------------------------------------------

    /** One mod version from repo_minimal.json. */
    public static final class Entry {
        public String id, title, version, type, parent, tile, lastUpdate, firstRelease;
    }

    public static final class FileRef {
        public String filename, dest, sha256;
        public long size;
        public final List<String> urls = new ArrayList<>();
    }

    public static final class Dep {
        public String id, version;
        public final List<String> packages = new ArrayList<>();
    }

    public static final class Package {
        public String name, status, notes, folder;
        public boolean isVp;
        public final List<Dep> deps = new ArrayList<>();
        public final List<FileRef> files = new ArrayList<>();

        public long size() {
            long s = 0;
            for (FileRef f : files) s += f.size;
            return s;
        }
        public boolean required() { return "required".equals(status); }
        public boolean recommended() { return "recommended".equals(status); }
        /** Selected when the player opens the mod: required, and recommended ones that aren't big. */
        public boolean defaultOn() { return required() || (recommended() && size() <= AUTO_RECOMMENDED); }
    }

    public static final class Mod {
        public JSONObject json;
        public String id, title, version, type, parent, description, cmdline, releaseThread, tile, banner, lastUpdate;
        public final List<String> modFlag = new ArrayList<>();
        public final List<Package> packages = new ArrayList<>();

        public Package pkg(String name) {
            for (Package p : packages) if (p.name.equals(name)) return p;
            return null;
        }
        public String folderName() { return id + "-" + version; }
    }

    /** A mod version in the game folder (its mod.json lists the installed packages). */
    public static final class Installed {
        public Mod mod;
        public File dir;
        public final Set<String> packages = new LinkedHashSet<>();
        public String id() { return mod.id; }
        public String version() { return mod.version; }
    }

    // ---- repository ------------------------------------------------------------------------

    private final File cacheDir;
    private final Map<String, List<Entry>> byId = new HashMap<>();
    private long repoTime;

    public Nebula(File cacheDir) {
        this.cacheDir = cacheDir;
    }

    public boolean hasRepo() { return !byId.isEmpty(); }
    public long repoTime() { return repoTime; }

    /**
     * Loads repo_minimal.json: from the cache when it is younger than maxAgeMs, else from the
     * network (falling back to the cache when offline).
     */
    public synchronized void loadRepo(long maxAgeMs) throws IOException {
        File f = new File(cacheDir, "repo_minimal.json");
        boolean fresh = f.isFile() && System.currentTimeMillis() - f.lastModified() < maxAgeMs;
        if (!fresh) {
            try {
                download(REPO_URL, f);
            } catch (IOException e) {
                if (!f.isFile()) throw e;
            }
        }
        try {
            parseRepo(new JSONObject(readText(f)));
        } catch (Exception e) {
            f.delete();
            throw new IOException("bad mod list from FSNebula: " + e.getMessage());
        }
        repoTime = f.lastModified();
    }

    void parseRepo(JSONObject root) throws Exception {
        JSONArray mods = root.getJSONArray("mods");
        Map<String, List<Entry>> m = new HashMap<>();
        for (int i = 0; i < mods.length(); i++) {
            JSONObject o = mods.getJSONObject(i);
            Entry e = new Entry();
            e.id = o.getString("id");
            e.title = o.optString("title", e.id);
            e.version = o.getString("version");
            e.type = o.optString("type", "");
            e.parent = o.isNull("parent") ? "" : o.optString("parent", "");
            e.tile = o.isNull("tile") ? null : o.optString("tile", null);
            e.lastUpdate = o.optString("last_update", "");
            e.firstRelease = o.optString("first_release", "");
            List<Entry> l = m.get(e.id);
            if (l == null) m.put(e.id, l = new ArrayList<>());
            l.add(e);
        }
        for (List<Entry> l : m.values()) Collections.sort(l, (a, b) -> compare(b.version, a.version));
        byId.clear();
        byId.putAll(m);
    }

    /** Versions of a mod on Nebula, newest first (empty if unknown). */
    public List<Entry> versions(String id) {
        List<Entry> l = byId.get(id);
        return l != null ? l : Collections.<Entry>emptyList();
    }

    /** Newest stable version of every FreeSpace 2 mod, sorted by title. */
    public List<Entry> fs2Mods() {
        List<Entry> out = new ArrayList<>();
        for (List<Entry> l : byId.values()) {
            Entry best = null;
            for (Entry e : l) {
                if (!"FS2".equals(e.parent) || !"mod".equals(e.type)) continue;
                if (best == null) best = e;
                if (!isPrerelease(e.version)) { best = e; break; }
            }
            if (best != null) out.add(best);
        }
        Collections.sort(out, (a, b) -> a.title.compareToIgnoreCase(b.title));
        return out;
    }

    /** Mod details of one version (cached: a released version never changes). */
    public Mod mod(String id, String version) throws IOException {
        File f = new File(new File(cacheDir, "mods"), safe(id) + "-" + safe(version) + ".json");
        if (!f.isFile()) download(String.format(Locale.ROOT, API_URL, enc(id), enc(version)), f);
        try {
            JSONObject root = new JSONObject(readText(f));
            return parseMod(root.has("mod") ? root.getJSONObject("mod") : root);
        } catch (Exception e) {
            f.delete();
            throw new IOException("bad mod data for " + id + " " + version + ": " + e.getMessage());
        }
    }

    public static Mod parseMod(JSONObject o) throws Exception {
        Mod m = new Mod();
        m.json = o;
        m.id = o.getString("id");
        m.title = o.optString("title", m.id);
        m.version = o.getString("version");
        m.type = o.optString("type", "mod");
        m.parent = o.isNull("parent") ? "" : o.optString("parent", "");
        m.description = o.isNull("description") ? "" : o.optString("description", "");
        m.cmdline = o.isNull("cmdline") ? "" : o.optString("cmdline", "");
        m.releaseThread = o.isNull("release_thread") ? "" : o.optString("release_thread", "");
        m.tile = o.isNull("tile") ? null : o.optString("tile", null);
        m.banner = o.isNull("banner") ? null : o.optString("banner", null);
        m.lastUpdate = o.optString("last_update", "");
        JSONArray mf = o.optJSONArray("mod_flag");
        if (mf != null) for (int i = 0; i < mf.length(); i++) m.modFlag.add(mf.getString(i));
        if (m.modFlag.isEmpty()) m.modFlag.add(m.id);
        JSONArray pk = o.optJSONArray("packages");
        if (pk != null) for (int i = 0; i < pk.length(); i++) {
            JSONObject po = pk.getJSONObject(i);
            Package p = new Package();
            p.name = po.getString("name");
            p.status = po.optString("status", "required");
            p.notes = po.isNull("notes") ? "" : po.optString("notes", "");
            p.folder = po.isNull("folder") ? "" : po.optString("folder", "");
            p.isVp = po.optBoolean("is_vp", false);
            JSONArray ds = po.optJSONArray("dependencies");
            if (ds != null) for (int j = 0; j < ds.length(); j++) {
                JSONObject dj = ds.getJSONObject(j);
                Dep d = new Dep();
                d.id = dj.getString("id");
                d.version = dj.isNull("version") ? null : dj.optString("version", null);
                JSONArray dp = dj.optJSONArray("packages");
                if (dp != null) for (int k = 0; k < dp.length(); k++) d.packages.add(dp.getString(k));
                p.deps.add(d);
            }
            JSONArray fs = po.optJSONArray("files");
            if (fs != null) for (int j = 0; j < fs.length(); j++) {
                JSONObject fj = fs.getJSONObject(j);
                FileRef f = new FileRef();
                f.filename = fj.getString("filename");
                f.dest = fj.isNull("dest") ? "" : fj.optString("dest", "");
                f.size = fj.optLong("filesize", 0);
                JSONArray cs = fj.optJSONArray("checksum");
                if (cs != null && cs.length() == 2 && "sha256".equalsIgnoreCase(cs.getString(0))) f.sha256 = cs.getString(1).toLowerCase(Locale.ROOT);
                // the content-addressed FSNebula mirrors first, then the upload's own links
                if (f.sha256 != null && f.sha256.length() > 4) {
                    String tail = f.sha256.substring(0, 2) + "/" + f.sha256.substring(2, 4) + "/" + f.sha256.substring(4);
                    f.urls.add("https://cf.fsnebula.org/storage/" + tail);
                    f.urls.add("https://dl.fsnebula.org/storage/" + tail);
                }
                JSONArray us = fj.optJSONArray("urls");
                if (us != null) for (int k = 0; k < us.length(); k++) if (!f.urls.contains(us.getString(k))) f.urls.add(us.getString(k));
                p.files.add(f);
            }
            m.packages.add(p);
        }
        return m;
    }

    // ---- installed mods ----------------------------------------------------------------------

    public static final String MOD_JSON = "mod.json";

    /** Mod folders in the game folder that hold a mod.json (written by this installer or Knossos). */
    public static List<Installed> installed(File root) {
        List<Installed> out = new ArrayList<>();
        File[] dirs = root.listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            File j = new File(d, MOD_JSON);
            if (!d.isDirectory() || !j.isFile()) continue;
            try {
                JSONObject o = new JSONObject(readText(j));
                Installed in = new Installed();
                in.mod = parseMod(o);
                in.dir = d;
                for (Package p : in.mod.packages) in.packages.add(p.name);
                out.add(in);
            } catch (Exception e) {
                // not a mod.json we understand: ignore the folder
            }
        }
        Collections.sort(out, (a, b) -> {
            int c = a.mod.title.compareToIgnoreCase(b.mod.title);
            return c != 0 ? c : compare(b.version(), a.version());
        });
        return out;
    }

    /** Writes / extends <dir>/mod.json: the Nebula mod data with just the installed packages. */
    public static void writeInstalled(File dir, Mod mod, Set<String> packages) throws IOException {
        try {
            JSONObject o = new JSONObject(mod.json.toString());
            JSONArray all = mod.json.optJSONArray("packages"), keep = new JSONArray();
            if (all != null) for (int i = 0; i < all.length(); i++)
                if (packages.contains(all.getJSONObject(i).getString("name"))) keep.put(all.getJSONObject(i));
            o.put("packages", keep);
            File f = new File(dir, MOD_JSON), tmp = new File(dir, MOD_JSON + ".tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(o.toString(1).getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                if (!tmp.renameTo(f)) throw new IOException("cannot write " + f);
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.toString());
        }
    }

    /** Newest installed version of id that satisfies spec (null: any), or null. */
    public static Installed pickInstalled(List<Installed> installed, String id, String spec) {
        Installed best = null;
        for (Installed in : installed)
            if (in.id().equals(id) && satisfies(spec, in.version()) && (best == null || compare(in.version(), best.version()) > 0)) best = in;
        return best;
    }

    // ---- launching -----------------------------------------------------------------------------

    /** Dependency specs of the installed packages of a mod and, recursively, of its installed dependencies. */
    static Map<String, String> depSpecs(Installed mod, List<Installed> installed) {
        Map<String, String> specs = new LinkedHashMap<>();
        List<Installed> todo = new ArrayList<>();
        todo.add(mod);
        Set<String> seen = new java.util.HashSet<>();
        while (!todo.isEmpty()) {
            Installed cur = todo.remove(0);
            if (!seen.add(cur.id())) continue;
            for (Package p : cur.mod.packages) {
                for (Dep d : p.deps) {
                    if (d.id.equals("FSO") || d.id.equals("FS2") || specs.containsKey(d.id)) continue;
                    specs.put(d.id, d.version);
                    Installed di = pickInstalled(installed, d.id, d.version);
                    if (di != null) todo.add(di);
                }
            }
        }
        return specs;
    }

    /**
     * The -mod argument for an installed mod, as Knossos.NET builds it: the mod's mod_flag list,
     * each id replaced by the folder of the installed version that fits the dependency.
     * missing collects ids that are not installed.
     */
    public static String modArg(Installed mod, List<Installed> installed, List<String> missing) {
        Map<String, String> specs = depSpecs(mod, installed);
        StringBuilder sb = new StringBuilder();
        for (String id : mod.mod.modFlag) {
            if (id.equals("FS2") || id.equals("FSO")) continue; // retail runs from the game folder
            File dir;
            if (id.equals(mod.id())) dir = mod.dir;
            else {
                Installed di = pickInstalled(installed, id, specs.get(id));
                if (di == null) di = pickInstalled(installed, id, null);
                if (di == null) {
                    if (specs.containsKey(id) && missing != null) missing.add(id);
                    continue;
                }
                dir = di.dir;
            }
            if (sb.length() > 0) sb.append(',');
            sb.append(dir.getName());
        }
        return sb.toString();
    }

    /** Engine flags of the mod (Knossos passes the mod's cmdline) without the ones that cost too much in VR. */
    public static List<String> modFlags(Mod mod) {
        List<String> out = new ArrayList<>();
        if (mod.cmdline == null) return out;
        String[] t = mod.cmdline.trim().split("\\s+");
        for (int i = 0; i < t.length; i++) {
            String a = t[i];
            if (a.isEmpty()) continue;
            String l = a.toLowerCase(Locale.ROOT);
            boolean takesValue = l.equals("-res") || l.equals("-window_res") || l.equals("-aa_preset")
                    || l.equals("-msaa") || l.equals("-fov") || l.equals("-ambient_factor") || l.equals("-spec_exp")
                    || l.equals("-ogl_spec") || l.equals("-spec_static") || l.equals("-spec_point") || l.equals("-spec_tube")
                    || l.equals("-bloom_intensity") || l.equals("-fxaa_preset") || l.equals("-smaa_preset");
            boolean drop = l.startsWith("-aa") || l.startsWith("-fxaa") || l.startsWith("-smaa") || l.equals("-msaa")
                    || l.equals("-enable_shadows") || l.equals("-shadow_quality") || l.equals("-deferred_cockpit")
                    || l.equals("-window") || l.equals("-fullscreen_window") || l.equals("-res") || l.equals("-window_res")
                    || l.equals("-mod") || l.equals("-vr") || l.equals("-fov") || l.equals("-no_vsync");
            if (drop) {
                if (takesValue && i + 1 < t.length && !t[i + 1].startsWith("-")) i++;
                continue;
            }
            out.add(a);
            if (takesValue && i + 1 < t.length && !t[i + 1].startsWith("-")) out.add(t[++i]);
        }
        return out;
    }

    // ---- install plan --------------------------------------------------------------------------

    /** One mod version of an install: the packages still to install into its folder. */
    public static final class Step {
        public Mod mod;
        public File dir;
        public final Set<String> want = new LinkedHashSet<>();   // all packages it should have afterwards
        public final List<Package> todo = new ArrayList<>();     // packages to download
        public boolean isTarget, wasInstalled;

        public long download() {
            long s = 0;
            for (Package p : todo) s += p.size();
            return s;
        }
    }

    public static final class Plan {
        public final List<Step> steps = new ArrayList<>();  // dependencies first, the chosen mod last
        public final List<String> warnings = new ArrayList<>();
        /** Optional / recommended packages left out because they need a newer engine. */
        public final List<String> skipped = new ArrayList<>();
        final Map<String, Step> byId = new LinkedHashMap<>();

        public long download() {
            long s = 0;
            for (Step st : steps) s += st.download();
            return s;
        }
        public long biggestFile() {
            long b = 0;
            for (Step st : steps) for (Package p : st.todo) for (FileRef f : p.files) b = Math.max(b, f.size);
            return b;
        }
        public int files() {
            int n = 0;
            for (Step st : steps) for (Package p : st.todo) n += p.files.size();
            return n;
        }
        public boolean empty() { return files() == 0; }
    }

    /**
     * What installing `target` with the chosen packages takes: the mod plus every dependency
     * (recursively). Dependencies use an installed version that fits, else the newest fitting
     * version on Nebula, with their required packages, the ones the dependency names, and (for
     * a new install) the small recommended ones. Downloads mod details as needed.
     */
    public Plan plan(Mod target, Set<String> chosen, File root, String engineVersion) throws IOException {
        List<Installed> installed = installed(root);
        // Several mods can ask for the same dependency with different version rules: plan, then
        // pin each such dependency to a version that satisfies all of them (if there is one), again.
        Map<String, String> pins = new HashMap<>();
        Plan plan = null;
        Map<String, List<String[]>> specs = null;
        for (int round = 0; round < 5; round++) {
            specs = new LinkedHashMap<>();
            plan = planOnce(target, chosen, root, engineVersion, installed, pins, specs);
            boolean changed = false;
            for (Map.Entry<String, List<String[]>> e : specs.entrySet()) {
                Step st = plan.byId.get(e.getKey());
                if (st == null || fitsAll(e.getValue(), st.mod.version)) continue;
                String v = versionForAll(e.getKey(), e.getValue(), installed, engineVersion);
                if (v != null && !v.equals(st.mod.version) && !v.equals(pins.get(e.getKey()))) {
                    pins.put(e.getKey(), v);
                    changed = true;
                }
            }
            if (!changed) break;
        }
        for (Map.Entry<String, List<String[]>> e : specs.entrySet()) {
            Step st = plan.byId.get(e.getKey());
            if (st == null) continue;
            for (String[] sp : e.getValue())
                if (!satisfies(sp[0], st.mod.version))
                    addOnce(plan.warnings, sp[1] + " asks for " + st.mod.title + " " + sp[0] + ", version " + st.mod.version
                            + " is used (no version fits all mods; it usually still works).");
        }
        return plan;
    }

    private static boolean fitsAll(List<String[]> specs, String v) {
        for (String[] sp : specs) if (!satisfies(sp[0], v)) return false;
        return true;
    }

    /** A version satisfying every rule: installed ones first, else the newest on Nebula that runs here. */
    private String versionForAll(String id, List<String[]> specs, List<Installed> installed, String engine) throws IOException {
        Installed best = null;
        for (Installed in : installed)
            if (in.id().equals(id) && fitsAll(specs, in.version()) && (best == null || compare(in.version(), best.version()) > 0)) best = in;
        if (best != null) return best.version();
        int checked = 0;
        for (Entry e : versions(id)) {
            if (!fitsAll(specs, e.version)) continue;
            if (checked++ >= 6) break;
            if (engineFits(engineNeeded(mod(e.id, e.version)), engine)) return e.version;
        }
        return null;
    }

    private Plan planOnce(Mod target, Set<String> chosen, File root, String engineVersion, List<Installed> installed,
                          Map<String, String> pins, Map<String, List<String[]>> specs) throws IOException {
        Plan plan = new Plan();
        Map<String, Step> steps = plan.byId;
        List<Step> order = new ArrayList<>();

        Step t = new Step();
        t.mod = target;
        t.isTarget = true;
        t.dir = new File(root, target.folderName());
        Installed ti = find(installed, target.id, target.version);
        t.wasInstalled = ti != null;
        for (Package p : target.packages) if (p.required() || chosen.contains(p.name)) t.want.add(p.name);
        if (ti != null) t.want.addAll(ti.packages);
        steps.put(target.id, t);

        List<Step> queue = new ArrayList<>();
        queue.add(t);
        Map<Step, Set<String>> scanned = new HashMap<>();
        while (!queue.isEmpty()) {
            Step st = queue.remove(0);
            Set<String> done = scanned.get(st);
            if (done == null) scanned.put(st, done = new java.util.HashSet<>());
            for (Package p : st.mod.packages) {
                if (!st.want.contains(p.name) || !done.add(p.name)) continue;
                if (!p.required() && !wasInstalled(installed, st.mod, p.name) && !packageFits(p, installed, steps, engineVersion)) {
                    // an extra that needs a newer engine: leave it out instead of installing what can't run
                    st.want.remove(p.name);
                    plan.skipped.add(st.mod.title + ": " + p.name);
                    continue;
                }
                for (Dep d : p.deps) {
                    if (d.id.equals("FS2")) continue;
                    if (d.id.equals("FSO")) {
                        if (!engineFits(d.version, engineVersion))
                            addOnce(plan.warnings, st.mod.title + " is made for a newer FreeSpace Open (" + d.version
                                    + ") than this app's " + engineVersion + ": it may not work.");
                        continue;
                    }
                    if (d.version != null) {
                        List<String[]> l = specs.get(d.id);
                        if (l == null) specs.put(d.id, l = new ArrayList<>());
                        l.add(new String[] { d.version, st.mod.title });
                    }
                    Step ds = steps.get(d.id);
                    if (ds != null) {
                        if (addPackages(ds, d, false)) queue.add(ds);
                        continue;
                    }
                    ds = new Step();
                    String pin = pins.get(d.id);
                    Installed di = pin != null ? find(installed, d.id, pin) : pickInstalled(installed, d.id, d.version);
                    if (di != null) {
                        ds.mod = di.mod;
                        ds.dir = di.dir;
                        ds.wasInstalled = true;
                        ds.want.addAll(di.packages);
                        // the installed mod.json lists only installed packages: use the full data if we can
                        try { ds.mod = mod(di.id(), di.version()); } catch (IOException e) { /* offline: what we have */ }
                    } else {
                        Mod dm = pin != null ? mod(d.id, pin) : newestFitting(d.id, d.version, engineVersion);
                        if (dm == null) {
                            plan.warnings.add("Missing dependency: " + d.id + (d.version != null ? " " + d.version : "")
                                    + " (needed by " + st.mod.title + ") is not on FSNebula.");
                            continue;
                        }
                        ds.mod = dm;
                        ds.dir = new File(root, ds.mod.folderName());
                    }
                    steps.put(d.id, ds);
                    order.add(ds);
                    addPackages(ds, d, !ds.wasInstalled);
                    queue.add(ds);
                }
            }
        }
        // dependencies first (deepest last found = installed first), the chosen mod at the end
        for (int i = order.size() - 1; i >= 0; i--) plan.steps.add(order.get(i));
        plan.steps.add(t);
        for (Step st : plan.steps) {
            Installed in = find(installed, st.mod.id, st.mod.version);
            for (Package p : st.mod.packages)
                if (st.want.contains(p.name) && (in == null || !in.packages.contains(p.name))) st.todo.add(p);
        }
        return plan;
    }

    private static boolean wasInstalled(List<Installed> installed, Mod m, String pkg) {
        Installed in = find(installed, m.id, m.version);
        return in != null && in.packages.contains(pkg);
    }

    /** False when the package, or a dependency it would add, needs a newer engine than ours. */
    private boolean packageFits(Package p, List<Installed> installed, Map<String, Step> steps, String engine) throws IOException {
        for (Dep d : p.deps) {
            if (d.id.equals("FS2")) continue;
            if (d.id.equals("FSO")) {
                if (!engineFits(d.version, engine)) return false;
                continue;
            }
            if (steps.containsKey(d.id) || pickInstalled(installed, d.id, d.version) != null) continue;
            Mod dm = newestFitting(d.id, d.version, engine);
            if (dm != null && !engineFits(engineNeeded(dm), engine)) return false;
        }
        return true;
    }

    private static boolean addPackages(Step st, Dep d, boolean fresh) {
        int before = st.want.size();
        for (Package p : st.mod.packages) {
            if (p.required() || d.packages.contains(p.name) || (fresh && p.defaultOn())) st.want.add(p.name);
        }
        return st.want.size() != before;
    }

    private static void addOnce(List<String> l, String s) {
        if (!l.contains(s)) l.add(s);
    }

    static Installed find(List<Installed> installed, String id, String version) {
        for (Installed in : installed) if (in.id().equals(id) && in.version().equals(version)) return in;
        return null;
    }

    /** Newest Nebula version of id that satisfies spec; stable releases win over prereleases. */
    public Entry newest(String id, String spec) {
        Entry pre = null;
        for (Entry e : versions(id)) {
            if (!satisfies(spec, e.version)) continue;
            if (!isPrerelease(e.version)) return e;
            if (pre == null) pre = e;
        }
        return pre;
    }

    /**
     * Newest version of id that satisfies spec and runs on our engine (its required packages'
     * FSO requirement); stable before prerelease. Falls back to the newest one that satisfies spec.
     */
    public Mod newestFitting(String id, String spec, String engine) throws IOException {
        List<Entry> stable = new ArrayList<>(), pre = new ArrayList<>();
        for (Entry e : versions(id)) if (satisfies(spec, e.version)) (isPrerelease(e.version) ? pre : stable).add(e);
        stable.addAll(pre);
        Mod first = null;
        int checked = 0;
        for (Entry e : stable) {
            if (checked++ >= 8) break;  // don't fetch the whole history
            Mod m = mod(e.id, e.version);
            if (first == null) first = m;
            if (engineFits(engineNeeded(m), engine)) return m;
        }
        return first;
    }

    /** The highest FSO requirement of the mod's required packages (null: none). */
    public static String engineNeeded(Mod m) {
        String best = null, bestMin = null;
        for (Package p : m.packages) {
            if (!p.required()) continue;
            for (Dep d : p.deps) {
                if (!d.id.equals("FSO") || d.version == null) continue;
                String min = minVersion(d.version);
                if (min != null && (bestMin == null || compare(min, bestMin) > 0)) { best = d.version; bestMin = min; }
            }
        }
        return best;
    }

    public static String minVersion(String spec) {
        for (String p : singleOps(spec.trim())) {
            if (p.startsWith("<")) continue;
            return p.replaceAll("^[>=~^]+", "");
        }
        return null;
    }

    /** FSO requirements are minimum versions (newer engines run older mods). */
    public static boolean engineFits(String spec, String engine) {
        if (spec == null || spec.trim().isEmpty() || engine == null) return true;
        String min = null;
        for (String p : singleOps(spec.trim())) {
            if (p.startsWith("<")) continue;
            min = p.replaceAll("^[>=~^]+", "");
            break;
        }
        return min == null || compare(engine, min) >= 0;
    }

    // ---- versions (Knossos.NET SemanticVersion rules) ----------------------------------------

    static final class Ver {
        int major, minor, revision;
        String pre;
        Ver(String v) {
            v = v == null ? "" : v.replace(" ", "");
            int dash = v.indexOf('-');
            String core = dash >= 0 ? v.substring(0, dash) : v;
            pre = dash >= 0 ? v.substring(dash + 1).trim().toLowerCase(Locale.ROOT) : null;
            if (pre != null && pre.isEmpty()) pre = null;
            String[] p = core.split("\\.");
            major = num(p, 0);
            minor = num(p, 1);
            revision = num(p, 2);
        }
        private static int num(String[] p, int i) {
            if (i >= p.length) return 0;
            String d = p[i].replaceAll("[^0-9].*$", "");
            try { return d.isEmpty() ? 0 : Integer.parseInt(d); } catch (NumberFormatException e) { return 0; }
        }
    }

    public static boolean isPrerelease(String v) {
        return new Ver(v).pre != null;
    }

    /** Semantic version order; a prerelease sorts before its release. */
    public static int compare(String a, String b) {
        Ver x = new Ver(a), y = new Ver(b);
        if (x.major != y.major) return Integer.compare(x.major, y.major);
        if (x.minor != y.minor) return Integer.compare(x.minor, y.minor);
        if (x.revision != y.revision) return Integer.compare(x.revision, y.revision);
        if (x.pre == null) return y.pre == null ? 0 : 1;
        if (y.pre == null) return -1;
        String[] px = x.pre.split("\\."), py = y.pre.split("\\.");
        for (int i = 0; i < Math.min(px.length, py.length); i++) {
            boolean nx = px[i].matches("\\d+"), ny = py[i].matches("\\d+");
            int c;
            if (nx && ny) c = Long.compare(Long.parseLong(px[i]), Long.parseLong(py[i]));
            else if (nx) c = -1;
            else if (ny) c = 1;
            else c = px[i].compareTo(py[i]);
            if (c != 0) return c;
        }
        return Integer.compare(px.length, py.length);
    }

    /**
     * Knossos.NET's dependency check: null = any, "4.6.1" = exactly, "~4.6.1" = same major.minor
     * and not older, ">=", "<=", ">", "<", NuGet intervals and space-separated ranges.
     */
    public static boolean satisfies(String spec, String version) {
        if (spec == null || spec.trim().isEmpty() || spec.trim().equals("*")) return true;
        List<String> ops;
        try {
            ops = singleOps(spec.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (ops.isEmpty()) return false;
        for (String op : ops) if (!single(op, version)) return false;
        return true;
    }

    private static boolean single(String op, String v) {
        if (op.startsWith("~")) {
            String d = op.substring(1);
            Ver a = new Ver(v), b = new Ver(d);
            return a.major == b.major && a.minor == b.minor && compare(v, d) >= 0;
        }
        if (op.startsWith("^")) {
            String d = op.substring(1);
            return new Ver(v).major == new Ver(d).major && compare(v, d) >= 0;
        }
        if (op.startsWith(">=")) return compare(v, op.substring(2)) >= 0;
        if (op.startsWith("<=")) return compare(v, op.substring(2)) <= 0;
        if (op.startsWith(">")) return compare(v, op.substring(1)) > 0;
        if (op.startsWith("<")) return compare(v, op.substring(1)) < 0;
        if (op.startsWith("==")) op = op.substring(2);
        else if (op.startsWith("=")) op = op.substring(1);
        return compare(v, op) == 0;
    }

    static List<String> singleOps(String in) {
        List<String> r = new ArrayList<>();
        if (in.isEmpty()) return r;
        char o = in.charAt(0);
        if (o == '[' || o == '(') {
            char c = in.charAt(in.length() - 1);
            if (c != ']' && c != ')') throw new IllegalArgumentException(in);
            String inner = in.substring(1, in.length() - 1);
            int comma = inner.indexOf(',');
            if (comma < 0) {
                r.add(inner.trim());
                return r;
            }
            String lo = inner.substring(0, comma).trim(), hi = inner.substring(comma + 1).trim();
            if (!lo.isEmpty()) r.add((o == '[' ? ">=" : ">") + lo);
            if (!hi.isEmpty()) r.add((c == ']' ? "<=" : "<") + hi);
            return r;
        }
        if (in.contains(",")) {
            for (String p : in.split(",")) if (!p.trim().isEmpty()) r.addAll(singleOps(p.trim()));
            return r;
        }
        if (in.matches(".*\\s.*")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(>=|<=|>|<|~|\\^)?\\s*\\d+(?:\\.\\d+){0,2}(?:-\\S+)?").matcher(in);
            while (m.find()) r.add(m.group().replaceAll("\\s+", ""));
            if (r.isEmpty()) throw new IllegalArgumentException(in);
            return r;
        }
        r.add(in);
        return r;
    }

    // ---- helpers ---------------------------------------------------------------------------------

    static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9._+-]", "_");
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return s;
        }
    }

    static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        }
    }

    /** Small downloads (lists, mod data, pictures) into a file, written atomically. */
    public static void download(String url, File dst) throws IOException {
        File dir = dst.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File tmp = new File(dst.getPath() + ".tmp");
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", AGENT);
                int code = c.getResponseCode();
                if (code != 200) throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                }
                dst.delete();
                if (!tmp.renameTo(dst)) throw new IOException("cannot write " + dst);
                return;
            } catch (IOException e) {
                last = e;
                tmp.delete();
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw last;
    }
}
