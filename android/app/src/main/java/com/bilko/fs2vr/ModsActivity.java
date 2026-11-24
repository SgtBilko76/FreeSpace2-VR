package com.bilko.fs2vr;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mod launcher: 2D panel shown before the game. Lists the installed mods (pick the one to play,
 * delete, update, add extras), browses all FreeSpace 2 mods on FSNebula (the Knossos.NET
 * repository) and installs them with their dependencies (Nebula / ModInstaller), then starts
 * the game (FS2Activity) with the chosen mod.
 */
public class ModsActivity extends Activity {
    private static final String TAG = "FS2Mods";
    static final String PREFS = "mods", KEY_ACTIVE = "active", KEY_DEFERRED = "deferredLighting";

    static File root() { return new File(FS2Activity.GAME_DATA_DIR); }
    static File knDir() { return new File(root(), ".knossos"); }
    static File pendingFile() { return new File(knDir(), "pending.json"); }
    static File downloadsDir() { return new File(knDir(), "downloads"); }

    /** Engine version from the library name (fs2_open_26_1_0_arm64 -> 26.1.0). */
    static String engineVersion() {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)_(\\d+)_(\\d+)").matcher(BuildConfigLib.ENGINE);
        return m.find() ? m.group(1) + "." + m.group(2) + "." + m.group(3) : "0.0.0";
    }

    // Survive the panel being closed or recreated.
    private static ModInstaller sInstaller;
    private static Nebula sNebula;
    private static PowerManager.WakeLock sWakeLock;
    private static WifiManager.WifiLock sWifiLock;
    private static final ExecutorService sBg = Executors.newSingleThreadExecutor();
    private static volatile String sRepoError;
    private static volatile boolean sRepoLoading;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private float dp;
    private TextView mActiveText, mStatusText, mStatusDetail, mGetInfo;
    private Button mPlay, mTabMine, mTabGet, mStatusButton, mStatusButton2;
    private LinearLayout mStatusBox;
    private ProgressBar mStatusBar;
    private FrameLayout mContent;
    private View mMineView, mGetView;
    private ListView mMineList, mGetList;
    private EditText mSearch;
    private final List<Object> mMineItems = new ArrayList<>();   // "" = retail, or Nebula.Installed
    private final List<Nebula.Entry> mGetItems = new ArrayList<>();
    private BaseAdapter mMineAdapter, mGetAdapter;
    private List<Nebula.Installed> mInstalled = new ArrayList<>();
    private int mLastPhase = -1;
    private long mLastNet = -1, mLastTime;
    private double mSpeed;
    private boolean mStarted, mInDetail;
    private int mDetailGen;
    private Tiles mTiles;

    private static final int STORAGE_REQUEST = 1;

    static synchronized Nebula nebula() {
        if (sNebula == null) sNebula = new Nebula(new File(knDir(), "cache"));
        return sNebula;
    }

    static boolean hasFileAccess(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return Environment.isExternalStorageManager();
        return ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean hasRetailData() {
        File[] f = root().listFiles((d, n) -> n.equalsIgnoreCase("root_fs2.vp"));
        return f != null && f.length > 0;
    }

    static long freeSpace() {
        try {
            return new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        } catch (Exception e) {
            return root().getUsableSpace();
        }
    }

    static String gb(long b) {
        if (b < 1_000_000_000L) return String.format(Locale.US, "%d MB", Math.max(1, b / 1_000_000L));
        return String.format(Locale.US, "%.1f GB", b / 1e9);
    }

    // ---- layout ----------------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
        dp = getResources().getDisplayMetrics().density;
        mTiles = new Tiles(new File(getCacheDir(), "tiles"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = px(20);
        root.setPadding(pad, pad, pad, pad);

        // header: title, active mod, Play
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(title);
        mActiveText = new TextView(this);
        mActiveText.setTextSize(17);
        titles.addView(mActiveText);
        CheckBox lighting = new CheckBox(this);
        lighting.setTextSize(15);
        lighting.setText("Deferred lighting (more weapon and explosion light on ships; about 20 fps slower)");
        lighting.setChecked(prefs().getBoolean(KEY_DEFERRED, false));
        lighting.setOnCheckedChangeListener((b, c) -> prefs().edit().putBoolean(KEY_DEFERRED, c).apply());
        titles.addView(lighting);
        head.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        mPlay = new Button(this);
        mPlay.setText("Play");
        mPlay.setTextSize(24);
        mPlay.setPadding(px(40), px(14), px(40), px(14));
        mPlay.setOnClickListener(v -> play());
        head.addView(mPlay);
        root.addView(head);

        // installation status
        mStatusBox = new LinearLayout(this);
        mStatusBox.setOrientation(LinearLayout.VERTICAL);
        mStatusBox.setPadding(0, px(10), 0, px(4));
        mStatusText = new TextView(this);
        mStatusText.setTextSize(17);
        mStatusBox.addView(mStatusText);
        mStatusBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mStatusBar.setMax(1000);
        mStatusBox.addView(mStatusBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(18)));
        LinearLayout sRow = new LinearLayout(this);
        sRow.setOrientation(LinearLayout.HORIZONTAL);
        sRow.setGravity(Gravity.CENTER_VERTICAL);
        mStatusDetail = new TextView(this);
        mStatusDetail.setTextSize(15);
        sRow.addView(mStatusDetail, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        mStatusButton2 = new Button(this);
        sRow.addView(mStatusButton2);
        mStatusButton = new Button(this);
        sRow.addView(mStatusButton);
        mStatusBox.addView(sRow);
        mStatusBox.setVisibility(View.GONE);
        root.addView(mStatusBox);

        // tabs
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(0, px(8), 0, px(4));
        mTabMine = new Button(this);
        mTabMine.setText("My mods");
        mTabMine.setTextSize(18);
        mTabMine.setOnClickListener(v -> showMine());
        tabs.addView(mTabMine);
        mTabGet = new Button(this);
        mTabGet.setText("Get mods (FSNebula)");
        mTabGet.setTextSize(18);
        mTabGet.setOnClickListener(v -> showGet());
        tabs.addView(mTabGet);
        root.addView(tabs);

        mContent = new FrameLayout(this);
        root.addView(mContent, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        buildMineView();
        buildGetView();
        setContentView(root);
        showMine();
        loadRepo(6 * 3600_000L);
        // for testing: adb shell am start -n com.bilko.fs2vr/.LaunchActivity --es modSearch SCPUI
        String q = getIntent() != null ? getIntent().getStringExtra("modSearch") : null;
        if (q != null) {
            showGet();
            mSearch.setText(q);
            mSearch.clearFocus();
        }
    }

    private int px(float v) { return (int) (v * dp); }

    private TextView text(String s, float size) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        return t;
    }

    private void buildMineView() {
        mMineList = new ListView(this);
        mMineAdapter = new BaseAdapter() {
            @Override public int getCount() { return mMineItems.size(); }
            @Override public Object getItem(int i) { return mMineItems.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View v, ViewGroup parent) { return mineRow(mMineItems.get(i), v); }
        };
        mMineList.setAdapter(mMineAdapter);
        mMineList.setOnItemClickListener((p, v, i, id) -> {
            Object o = mMineItems.get(i);
            setActive(o instanceof Nebula.Installed ? ((Nebula.Installed) o).dir.getName() : "");
        });
        mMineList.setOnItemLongClickListener((p, v, i, id) -> {
            Object o = mMineItems.get(i);
            if (o instanceof Nebula.Installed) modOptions((Nebula.Installed) o);
            return true;
        });
        mMineView = mMineList;
    }

    private void buildGetView() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        mSearch = new EditText(this);
        mSearch.setHint("Search mods");
        mSearch.setSingleLine(true);
        mSearch.setTextSize(18);
        mSearch.setImeOptions(EditorInfo.IME_ACTION_DONE);
        mSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { filterGet(); }
            @Override public void afterTextChanged(Editable s) { }
        });
        mSearch.setOnEditorActionListener((v, action, ev) -> {
            hideKeyboard();
            return true;
        });
        bar.addView(mSearch, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button refresh = new Button(this);
        refresh.setText("Refresh");
        refresh.setOnClickListener(v -> loadRepo(0));
        bar.addView(refresh);
        box.addView(bar);
        mGetInfo = text("", 15);
        box.addView(mGetInfo);
        mGetList = new ListView(this);
        mGetAdapter = new BaseAdapter() {
            @Override public int getCount() { return mGetItems.size(); }
            @Override public Object getItem(int i) { return mGetItems.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View v, ViewGroup parent) { return getRow(mGetItems.get(i), v); }
        };
        mGetList.setAdapter(mGetAdapter);
        mGetList.setOnItemClickListener((p, v, i, id) -> {
            hideKeyboard();
            showDetail(mGetItems.get(i).id, null, null);
        });
        box.addView(mGetList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        mGetView = box;
    }

    private void hideKeyboard() {
        android.view.inputmethod.InputMethodManager im =
                (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (im != null) im.hideSoftInputFromWindow(mSearch.getWindowToken(), 0);
        mSearch.clearFocus();
    }

    private static final class RowHolder {
        ImageView tile;
        TextView title, sub;
    }

    private View row(View v) {
        if (v != null && v.getTag() instanceof RowHolder) return v;
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(px(4), px(8), px(4), px(8));
        RowHolder h = new RowHolder();
        h.tile = new ImageView(this);
        h.tile.setScaleType(ImageView.ScaleType.FIT_CENTER);
        r.addView(h.tile, new LinearLayout.LayoutParams(px(110), px(62)));
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setPadding(px(14), 0, 0, 0);
        h.title = text("", 19);
        h.sub = text("", 15);
        t.addView(h.title);
        t.addView(h.sub);
        r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.setTag(h);
        return r;
    }

    private View mineRow(Object o, View v) {
        View r = row(v);
        RowHolder h = (RowHolder) r.getTag();
        String active = activeName();
        if (!(o instanceof Nebula.Installed)) {
            h.title.setText((active.isEmpty() ? "\u25CF  " : "\u25CB  ") + "FreeSpace 2 (no mods)");
            h.sub.setText("The original game as it is in /sdcard/FS2");
            h.title.setTypeface(active.isEmpty() ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            mTiles.load(null, h.tile);
            return r;
        }
        Nebula.Installed in = (Nebula.Installed) o;
        boolean on = in.dir.getName().equals(active);
        h.title.setText((on ? "\u25CF  " : "\u25CB  ") + in.mod.title + "  " + in.version());
        h.title.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        StringBuilder sb = new StringBuilder();
        List<String> missing = new ArrayList<>();
        Nebula.modArg(in, mInstalled, missing);
        List<String> users = usedBy(in);
        if (!users.isEmpty()) sb.append("Needed by ").append(join(users)).append(". ");
        if (!missing.isEmpty()) sb.append("Missing: ").append(join(missing)).append(" (hold for options). ");
        Nebula nb = nebula();
        if (nb.hasRepo()) {
            Nebula.Entry e = nb.newest(in.id(), null);
            if (e != null && Nebula.compare(e.version, in.version()) > 0 && newestInstalled(in.id()) == in)
                sb.append("Update available: ").append(e.version).append(". ");
        }
        if (sb.length() == 0) sb.append(in.packages.size()).append(in.packages.size() == 1 ? " package" : " packages").append(". Hold for options.");
        h.sub.setText(sb.toString().trim());
        mTiles.load(in.mod.tile, h.tile);
        return r;
    }

    private View getRow(Nebula.Entry e, View v) {
        View r = row(v);
        RowHolder h = (RowHolder) r.getTag();
        h.title.setText(e.title);
        h.title.setTypeface(Typeface.DEFAULT);
        String inst = "";
        Nebula.Installed in = newestInstalled(e.id);
        if (in != null) inst = Nebula.compare(e.version, in.version()) > 0 ? "   \u2022 installed " + in.version() + ", update available" : "   \u2022 installed";
        h.sub.setText(e.version + (e.lastUpdate.isEmpty() ? "" : "   \u2022 updated " + e.lastUpdate) + inst);
        mTiles.load(e.tile, h.tile);
        return r;
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) sb.append(sb.length() > 0 ? ", " : "").append(s);
        return sb.toString();
    }

    // ---- state -------------------------------------------------------------------------------------

    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }

    private String activeName() { return prefs().getString(KEY_ACTIVE, ""); }

    private void setActive(String name) {
        prefs().edit().putString(KEY_ACTIVE, name).apply();
        reloadInstalled();
    }

    private Nebula.Installed activeMod() {
        String a = activeName();
        for (Nebula.Installed in : mInstalled) if (in.dir.getName().equals(a)) return in;
        return null;
    }

    private Nebula.Installed newestInstalled(String id) {
        return Nebula.pickInstalled(mInstalled, id, null);
    }

    /** Installed mods that use this one (as the version they would load). */
    private List<String> usedBy(Nebula.Installed dep) {
        List<String> out = new ArrayList<>();
        for (Nebula.Installed in : mInstalled) {
            if (in == dep) continue;
            if (Nebula.depSpecs(in, mInstalled).containsKey(dep.id())) {
                Nebula.Installed pick = Nebula.pickInstalled(mInstalled, dep.id(), Nebula.depSpecs(in, mInstalled).get(dep.id()));
                if (pick == dep) out.add(in.mod.title);
            }
        }
        return out;
    }

    private void reloadInstalled() {
        if (!hasFileAccess(this)) return;
        mInstalled = Nebula.installed(root());
        if (!activeName().isEmpty() && activeMod() == null) prefs().edit().putString(KEY_ACTIVE, "").apply();
        mMineItems.clear();
        mMineItems.add("");
        // the mods players start first, the dependencies (MediaVPs, ...) after them
        List<Nebula.Installed> deps = new ArrayList<>();
        for (Nebula.Installed in : mInstalled) {
            if (usedBy(in).isEmpty()) mMineItems.add(in);
            else deps.add(in);
        }
        mMineItems.addAll(deps);
        mMineAdapter.notifyDataSetChanged();
        mGetAdapter.notifyDataSetChanged();
        Nebula.Installed a = activeMod();
        mActiveText.setText("Playing: " + (a == null ? "FreeSpace 2 (no mods)" : a.mod.title + " " + a.version()));
    }

    private void loadRepo(long maxAge) {
        if (sRepoLoading || !hasFileAccess(this)) return;
        sRepoLoading = true;
        sRepoError = null;
        if (mGetInfo != null) mGetInfo.setText("Loading the mod list from FSNebula ...");
        sBg.submit(() -> {
            try {
                nebula().loadRepo(maxAge);
            } catch (Exception e) {
                Log.w(TAG, "mod list", e);
                sRepoError = e.getMessage();
            } finally {
                sRepoLoading = false;
            }
            mHandler.post(() -> { filterGet(); reloadInstalled(); });
        });
    }

    private void filterGet() {
        Nebula nb = nebula();
        mGetItems.clear();
        if (nb.hasRepo()) {
            String q = mSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (Nebula.Entry e : nb.fs2Mods())
                if (q.isEmpty() || e.title.toLowerCase(Locale.ROOT).contains(q) || e.id.toLowerCase(Locale.ROOT).contains(q)) mGetItems.add(e);
            mGetInfo.setText(mGetItems.size() + " FreeSpace 2 mods and campaigns. Tap one for details. "
                    + "Mod list from " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new java.util.Date(nb.repoTime())) + ".");
        } else if (sRepoLoading) {
            mGetInfo.setText("Loading the mod list from FSNebula ...");
        } else {
            mGetInfo.setText("Could not load the mod list" + (sRepoError != null ? " (" + sRepoError + ")" : "")
                    + ". Check the Wi-Fi connection and press Refresh.");
        }
        mGetAdapter.notifyDataSetChanged();
    }

    // ---- views -----------------------------------------------------------------------------------

    private void showMine() {
        mInDetail = false;
        mDetailGen++;
        mContent.removeAllViews();
        mContent.addView(mMineView);
        mTabMine.setEnabled(false);
        mTabGet.setEnabled(true);
        reloadInstalled();
    }

    private void showGet() {
        mInDetail = false;
        mDetailGen++;
        mContent.removeAllViews();
        mContent.addView(mGetView);
        mTabMine.setEnabled(true);
        mTabGet.setEnabled(false);
        if (!nebula().hasRepo()) loadRepo(6 * 3600_000L);
        filterGet();
    }

    @Override
    public void onBackPressed() {
        if (mInDetail) showGet();
        else super.onBackPressed();
    }

    /** Long press on an installed mod. */
    private void modOptions(final Nebula.Installed in) {
        final List<String> labels = new ArrayList<>();
        final List<Runnable> acts = new ArrayList<>();
        labels.add("Play this mod");
        acts.add(() -> { setActive(in.dir.getName()); play(); });
        Nebula nb = nebula();
        Nebula.Entry upd = nb.hasRepo() ? nb.newest(in.id(), null) : null;
        if (upd != null && Nebula.compare(upd.version, in.version()) > 0) {
            labels.add("Update to " + upd.version);
            acts.add(() -> showDetail(in.id(), null, in));
        }
        labels.add("Packages / repair");
        acts.add(() -> showDetail(in.id(), in.version(), in));
        labels.add("Delete (" + in.dir.getName() + ")");
        acts.add(() -> confirmDelete(in));
        new AlertDialog.Builder(this)
                .setTitle(in.mod.title + " " + in.version())
                .setItems(labels.toArray(new String[0]), (d, w) -> acts.get(w).run())
                .setNegativeButton("Close", null)
                .show();
    }

    private void confirmDelete(final Nebula.Installed in) {
        if (sInstaller != null && sInstaller.isRunning()) {
            info("Please wait until the installation has finished.");
            return;
        }
        List<String> users = usedBy(in);
        String msg = "Delete " + in.mod.title + " " + in.version() + " (" + in.dir.getPath() + ")?";
        if (!users.isEmpty()) msg += "\n\nIt is needed by: " + join(users) + ". They won't start without it.";
        msg += "\n\nPilots and saved campaigns are kept.";
        new AlertDialog.Builder(this)
                .setTitle("Delete mod")
                .setMessage(msg)
                .setPositiveButton("Delete", (d, w) -> {
                    final File dir = in.dir;
                    mActiveText.setText("Deleting " + dir.getName() + " ...");
                    sBg.submit(() -> {
                        Log.i(TAG, "deleting " + dir);
                        deleteTree(dir);
                        mHandler.post(this::reloadInstalled);
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    static void deleteTree(File f) {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    private void info(String msg) {
        new AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK", null).show();
    }

    /** BBCode from Nebula descriptions as plain text. */
    static String plain(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?i)\\[hr\\]", "\n").replaceAll("(?i)\\[\\*\\]", "\u2022 ")
             .replaceAll("(?i)\\[img\\][^\\[]*\\[/img\\]", "")
             .replaceAll("\\[/?[a-zA-Z*]+(=[^\\]]*)?\\]", "")
             .replaceAll("<[^>]+>", "").replaceAll("\r", "").replaceAll("\n{3,}", "\n\n");
        return s.trim();
    }

    /**
     * Details of a Nebula mod: description, packages to pick, what the install takes (dependencies,
     * size, free space), Install. version null = newest that runs on our engine; have = the
     * installed version the player came from (update / add packages).
     */
    private void showDetail(final String id, final String version, final Nebula.Installed have) {
        mInDetail = true;
        final int gen = ++mDetailGen;
        mTabMine.setEnabled(true);
        mTabGet.setEnabled(true);
        mContent.removeAllViews();
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        mContent.addView(sv);
        box.addView(text("Loading " + id + " from FSNebula ...", 18));
        sBg.submit(() -> {
            Nebula nb = nebula();
            Nebula.Mod m = null;
            String note = "", err = null;
            try {
                if (!nb.hasRepo()) nb.loadRepo(6 * 3600_000L);
                if (version != null) {
                    m = nb.mod(id, version);
                } else {
                    m = nb.newestFitting(id, null, engineVersion());
                    Nebula.Entry newest = nb.newest(id, null);
                    if (m != null && newest != null && !newest.version.equals(m.version))
                        note = "Version " + newest.version + " needs a newer FreeSpace Open than this app has (" + engineVersion()
                                + "); version " + m.version + " is the newest that runs here.";
                }
                if (m == null) err = "This mod is not on FSNebula.";
            } catch (Exception e) {
                err = "Could not load the mod details: " + e.getMessage() + ". Check the Wi-Fi connection.";
            }
            final Nebula.Mod mod = m;
            final String fnote = note, ferr = err;
            mHandler.post(() -> {
                if (gen != mDetailGen) return;
                box.removeAllViews();
                if (ferr != null) {
                    box.addView(text(ferr, 18));
                    Button back = new Button(this);
                    back.setText("Back");
                    back.setOnClickListener(v -> showGet());
                    box.addView(back);
                    return;
                }
                fillDetail(box, mod, fnote, have, gen);
            });
        });
    }

    private void fillDetail(LinearLayout box, final Nebula.Mod m, String note, Nebula.Installed have, final int gen) {
        Nebula.Installed same = Nebula.find(mInstalled, m.id, m.version);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView tile = new ImageView(this);
        tile.setScaleType(ImageView.ScaleType.FIT_CENTER);
        top.addView(tile, new LinearLayout.LayoutParams(px(160), px(90)));
        mTiles.load(m.tile, tile);
        LinearLayout tt = new LinearLayout(this);
        tt.setOrientation(LinearLayout.VERTICAL);
        tt.setPadding(px(14), 0, 0, 0);
        TextView title = text(m.title, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        tt.addView(title);
        tt.addView(text("Version " + m.version + (m.lastUpdate.isEmpty() ? "" : ", updated " + m.lastUpdate)
                + (same != null ? "  \u2022 installed" : ""), 16));
        top.addView(tt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button back = new Button(this);
        back.setText("Back");
        back.setOnClickListener(v -> { if (have != null) showMine(); else showGet(); });
        top.addView(back);
        final Button install = new Button(this);
        install.setText("Install");
        install.setTextSize(20);
        install.setEnabled(false);
        top.addView(install);
        box.addView(top);

        if (!note.isEmpty()) {
            TextView n = text(note, 16);
            n.setTextColor(Color.rgb(255, 200, 80));
            box.addView(n);
        }
        final TextView summary = text("Working out what to download ...", 17);
        summary.setPadding(0, px(10), 0, px(6));
        box.addView(summary);

        TextView ph = text("Packages", 19);
        ph.setTypeface(Typeface.DEFAULT_BOLD);
        ph.setPadding(0, px(8), 0, 0);
        box.addView(ph);
        final Set<String> chosen = new LinkedHashSet<>();
        final Runnable[] replan = new Runnable[1];
        for (final Nebula.Package p : m.packages) {
            CheckBox cb = new CheckBox(this);
            cb.setTextSize(16);
            boolean installed = same != null && same.packages.contains(p.name);
            String st = p.required() ? "required" : p.recommended() ? "recommended" : "optional";
            cb.setText(p.name + "  (" + st + ", " + gb(p.size()) + ")" + (installed ? "  \u2022 installed" : "")
                    + (p.notes.trim().isEmpty() ? "" : "\n" + plain(p.notes)));
            boolean on = p.required() || installed
                    || (have != null && have.packages.contains(p.name))
                    || (have == null && p.defaultOn());
            cb.setChecked(on);
            if (on) chosen.add(p.name);
            cb.setEnabled(!p.required() && !installed);
            cb.setOnCheckedChangeListener((b, c) -> {
                if (c) chosen.add(p.name);
                else chosen.remove(p.name);
                replan[0].run();
            });
            box.addView(cb);
        }

        TextView dh = text("About", 19);
        dh.setTypeface(Typeface.DEFAULT_BOLD);
        dh.setPadding(0, px(12), 0, 0);
        box.addView(dh);
        box.addView(text(plain(m.description), 16));
        if (!m.releaseThread.isEmpty()) box.addView(text("Release thread: " + m.releaseThread, 14));

        final int[] planGen = {0};
        replan[0] = () -> {
            final int pg = ++planGen[0];
            final Set<String> sel = new HashSet<>(chosen);
            install.setEnabled(false);
            summary.setText("Working out what to download ...");
            sBg.submit(() -> {
                Nebula.Plan plan = null;
                String err = null;
                try {
                    plan = nebula().plan(m, sel, root(), engineVersion());
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final Nebula.Plan fp = plan;
                final String fe = err;
                mHandler.post(() -> {
                    if (gen != mDetailGen || pg != planGen[0]) return;
                    if (fp == null) {
                        summary.setText("Could not work out the download: " + fe + ". Check the Wi-Fi connection.");
                        return;
                    }
                    showPlan(m, fp, summary, install);
                });
            });
        };
        replan[0].run();
    }

    private void showPlan(final Nebula.Mod m, final Nebula.Plan plan, TextView summary, Button install) {
        StringBuilder sb = new StringBuilder();
        long dl = plan.download(), free = freeSpace();
        if (plan.empty()) {
            sb.append("Everything is installed.");
        } else {
            sb.append("Download: ").append(gb(dl)).append(" (").append(plan.files()).append(plan.files() == 1 ? " file" : " files").append(")\n");
            for (Nebula.Step st : plan.steps) {
                if (st.todo.isEmpty()) continue;
                sb.append("\u2022 ").append(st.mod.title).append(' ').append(st.mod.version);
                if (!st.isTarget) sb.append(st.wasInstalled ? " (installed, more packages)" : " (needed)");
                sb.append(": ").append(gb(st.download())).append('\n');
            }
            long need = (long) (dl * 1.25) + plan.biggestFile() + ModInstaller.RESERVE;
            sb.append("Free space on the headset: ").append(gb(free)).append(", about ").append(gb(need)).append(" needed while installing.");
            if (free < need) sb.append("\nThat may not be enough: delete other mods, apps or videos first.");
            sb.append("\nBig textures are halved while unpacking (less space, faster loading).");
        }
        for (String w : plan.warnings) sb.append("\n\u26A0 ").append(w);
        if (!plan.skipped.isEmpty()) sb.append("\nLeft out (need a newer FreeSpace Open): ").append(join(plan.skipped)).append('.');
        if (!hasRetailData()) sb.append("\n\u26A0 The FreeSpace 2 game files are not in /sdcard/FS2 yet: mods need them to start.");
        summary.setText(sb.toString());
        boolean busy = sInstaller != null && sInstaller.isRunning();
        if (plan.empty()) {
            install.setText("Play");
            install.setEnabled(true);
            install.setOnClickListener(v -> {
                Nebula.Step t = plan.steps.get(plan.steps.size() - 1);
                setActive(t.dir.getName());
                play();
            });
        } else {
            install.setText(busy ? "Installing ..." : "Install (" + gb(dl) + ")");
            install.setEnabled(!busy);
            install.setOnClickListener(v -> startInstall(m, plan));
        }
    }

    // ---- installing ------------------------------------------------------------------------------

    private void startInstall(Nebula.Mod m, Nebula.Plan plan) {
        if (sInstaller != null && sInstaller.isRunning()) return;
        Nebula.Step target = plan.steps.get(plan.steps.size() - 1);
        try {
            JSONObject p = new JSONObject();
            p.put("id", m.id);
            p.put("version", m.version);
            p.put("title", m.title);
            JSONArray pk = new JSONArray();
            for (String n : target.want) pk.put(n);
            p.put("packages", pk);
            knDir().mkdirs();
            try (OutputStream o = new FileOutputStream(pendingFile())) {
                o.write(p.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "cannot write " + pendingFile(), e);
        }
        Log.i(TAG, "installing " + m.id + " " + m.version + ": " + plan.files() + " files, " + gb(plan.download()));
        final ModInstaller inst = new ModInstaller(plan, downloadsDir(), true, ModsActivity::freeSpace);
        inst.log = msg -> Log.i(TAG, msg);
        inst.phase = ModInstaller.DOWNLOADING;
        sInstaller = inst;
        mLastNet = -1;
        mSpeed = 0;
        final Context app = getApplicationContext();
        final String targetDir = target.dir.getName();
        acquireLocks(app);
        new Thread(() -> {
            try {
                inst.run();
            } finally {
                Log.i(TAG, "installation ended: phase " + inst.phase + (inst.error != null ? ", " + inst.error : "")
                        + ", " + inst.shrunk + " textures halved");
                if (inst.phase == ModInstaller.DONE) {
                    pendingFile().delete();
                    app.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_ACTIVE, targetDir).apply();
                }
                releaseLocks();
            }
        }, "FS2ModInstall").start();
        showMine();
        refreshStatus();
    }

    /** Continues an install that was interrupted (app closed, error, cancelled). */
    private void resumePending() {
        final JSONObject p;
        try {
            p = new JSONObject(Nebula.readText(pendingFile()));
        } catch (Exception e) {
            pendingFile().delete();
            refreshStatus();
            return;
        }
        mStatusText.setText("Preparing the installation ...");
        sBg.submit(() -> {
            try {
                Nebula nb = nebula();
                if (!nb.hasRepo()) nb.loadRepo(6 * 3600_000L);
                final Nebula.Mod m = nb.mod(p.getString("id"), p.getString("version"));
                Set<String> sel = new HashSet<>();
                JSONArray pk = p.optJSONArray("packages");
                if (pk != null) for (int i = 0; i < pk.length(); i++) sel.add(pk.getString(i));
                final Nebula.Plan plan = nb.plan(m, sel, root(), engineVersion());
                mHandler.post(() -> {
                    if (plan.empty()) {
                        pendingFile().delete();
                        refreshStatus();
                    } else {
                        startInstall(m, plan);
                    }
                });
            } catch (Exception e) {
                mHandler.post(() -> mStatusDetail.setText("Could not continue: " + e.getMessage() + ". Check the Wi-Fi connection."));
            }
        });
    }

    private void discardPending() {
        sInstaller = null;
        pendingFile().delete();
        sBg.submit(() -> {
            deleteTree(downloadsDir());
            mHandler.post(this::refreshStatus);
        });
        refreshStatus();
    }

    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            refreshStatus();
            mHandler.postDelayed(this, 500);
        }
    };

    private void setStatusButton(Button b, String label, Runnable act) {
        if (label == null) {
            b.setVisibility(View.GONE);
            return;
        }
        b.setVisibility(View.VISIBLE);
        b.setText(label);
        b.setOnClickListener(v -> act.run());
    }

    private String pendingTitle() {
        try {
            JSONObject p = new JSONObject(Nebula.readText(pendingFile()));
            return p.optString("title", p.optString("id")) + " " + p.optString("version");
        } catch (Exception e) {
            return "a mod";
        }
    }

    private void refreshStatus() {
        if (mStarted) return;
        if (!hasFileAccess(this)) {
            mStatusBox.setVisibility(View.VISIBLE);
            mStatusBar.setVisibility(View.GONE);
            mStatusText.setText("To read the game files and install mods in /sdcard/FS2, this app needs access to all files.");
            mStatusDetail.setText("Press the button, switch on \"Allow access\", then come back.");
            setStatusButton(mStatusButton, "Allow file access", this::askFileAccess);
            setStatusButton(mStatusButton2, null, null);
            mPlay.setEnabled(false);
            return;
        }
        ModInstaller inst = sInstaller;
        int phase = inst != null ? inst.phase : -1;
        if (phase != mLastPhase) {
            mLastPhase = phase;
            reloadInstalled();
            if (!nebula().hasRepo()) loadRepo(6 * 3600_000L);
        }
        mPlay.setEnabled(inst == null || !inst.isRunning());
        if (inst != null && inst.isRunning()) {
            showProgress(inst);
            return;
        }
        boolean pending = pendingFile().isFile();
        if (inst != null && phase == ModInstaller.DONE) {
            mStatusBox.setVisibility(View.VISIBLE);
            mStatusBar.setVisibility(View.GONE);
            Nebula.Step t = inst.plan.steps.get(inst.plan.steps.size() - 1);
            String old = "";
            for (Nebula.Installed in : mInstalled)
                if (in.id().equals(t.mod.id) && !in.version().equals(t.mod.version)) old += (old.isEmpty() ? "" : ", ") + in.version();
            mStatusText.setText(t.mod.title + " " + t.mod.version + " is installed and selected. Press Play to start it."
                    + (inst.shrunk > 0 ? " (" + inst.shrunk + " big textures halved.)" : ""));
            mStatusDetail.setText(old.isEmpty() ? "" : "The older version " + old + " is still installed: hold it in My mods to delete it.");
            setStatusButton(mStatusButton, "OK", () -> { sInstaller = null; refreshStatus(); });
            setStatusButton(mStatusButton2, null, null);
            return;
        }
        if (pending) {
            mStatusBox.setVisibility(View.VISIBLE);
            mStatusBar.setVisibility(View.GONE);
            if (inst != null && phase == ModInstaller.FAILED)
                mStatusText.setText("Installing " + pendingTitle() + " stopped: " + inst.error);
            else if (inst != null && phase == ModInstaller.CANCELLED)
                mStatusText.setText("Installing " + pendingTitle() + " was cancelled.");
            else
                mStatusText.setText("Installing " + pendingTitle() + " did not finish.");
            mStatusDetail.setText("Continue goes on where it stopped (needs Wi-Fi). Discard deletes the unfinished downloads.");
            setStatusButton(mStatusButton, "Continue", this::resumePending);
            setStatusButton(mStatusButton2, "Discard", this::discardPending);
            return;
        }
        mStatusBox.setVisibility(View.GONE);
    }

    private void showProgress(ModInstaller inst) {
        mStatusBox.setVisibility(View.VISIBLE);
        mStatusBar.setVisibility(View.VISIBLE);
        long total = Math.max(inst.totalBytes, 1);
        mStatusBar.setProgress((int) (1000 * Math.min(inst.doneBytes, total) / total));
        long now = System.currentTimeMillis();
        long net = inst.downloaded;
        if (mLastNet >= 0 && now > mLastTime) {
            double s = (net - mLastNet) * 1000.0 / (now - mLastTime);
            mSpeed = mSpeed == 0 ? s : mSpeed * 0.8 + s * 0.2;
        }
        mLastNet = net;
        mLastTime = now;
        String what;
        switch (inst.phase) {
            case ModInstaller.DOWNLOADING:
                what = String.format(Locale.US, "Downloading: %d of %d MB (%.1f MB/s)", inst.stepDone >> 20, inst.stepTotal >> 20, mSpeed / (1 << 20));
                break;
            case ModInstaller.VERIFYING:
                what = String.format(Locale.US, "Checking: %d%%", inst.stepTotal > 0 ? 100 * inst.stepDone / inst.stepTotal : 0);
                break;
            default:
                what = String.format(Locale.US, "Unpacking: %d%%", inst.stepTotal > 0 ? 100 * inst.stepDone / inst.stepTotal : 0);
                break;
        }
        mStatusText.setText(String.format(Locale.US, "Installing %s: %d%%   (file %d of %d)", pendingTitle(),
                100 * Math.min(inst.doneBytes, total) / total, inst.index, inst.count));
        mStatusDetail.setText(inst.current + "\n" + what + ". Keep the headset on and connected to Wi-Fi.");
        setStatusButton(mStatusButton, "Cancel", () -> inst.cancel = true);
        setStatusButton(mStatusButton2, null, null);
    }

    private static synchronized void acquireLocks(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            sWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fs2vr:install");
            sWakeLock.acquire();
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            sWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "fs2vr:install");
            sWifiLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "could not take the wake/wifi lock", e);
        }
    }

    private static synchronized void releaseLocks() {
        try {
            if (sWakeLock != null && sWakeLock.isHeld()) sWakeLock.release();
            if (sWifiLock != null && sWifiLock.isHeld()) sWifiLock.release();
        } catch (Exception ignored) {
        }
        sWakeLock = null;
        sWifiLock = null;
    }

    // ---- permissions, start ------------------------------------------------------------------------

    private void askFileAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            requestPermissions(new String[] { Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE }, STORAGE_REQUEST);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception e2) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mLastPhase = -2;
        mHandler.post(mTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mHandler.removeCallbacks(mTick);
    }

    private void play() {
        if (sInstaller != null && sInstaller.isRunning()) {
            info("Please wait until the installation has finished.");
            return;
        }
        if (!hasRetailData()) {
            info("The FreeSpace 2 game files are missing.\n\nCopy the .vp files of your FreeSpace 2 (GOG or Steam) "
                    + "and the folders data2 and data3 to /sdcard/FS2 on the headset (for example with SideQuest), "
                    + "then start the app again. Mods need these files too.\n\nInstall guide: portroyale.online/freespace2.html");
            return;
        }
        final Nebula.Installed a = activeMod();
        if (a != null) {
            List<String> missing = new ArrayList<>();
            Nebula.modArg(a, mInstalled, missing);
            if (!missing.isEmpty()) {
                new AlertDialog.Builder(this)
                        .setTitle(a.mod.title)
                        .setMessage("This mod needs " + join(missing) + ", which is not installed. Install it now?")
                        .setPositiveButton("Install", (d, w) -> showDetail(a.id(), a.version(), a))
                        .setNegativeButton("Play anyway", (d, w) -> startGame())
                        .show();
                return;
            }
        }
        startGame();
    }

    private void startGame() {
        if (mStarted) return;
        mStarted = true;
        Log.i(TAG, "starting the game with " + (activeName().isEmpty() ? "no mod" : activeName()));
        Intent i = new Intent(this, FS2Activity.class);
        Intent src = getIntent();
        if (src != null && src.getExtras() != null) {
            i.putExtras(src.getExtras());
            i.removeExtra("modSearch");
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        finish();
    }

    // ---- mod pictures ----------------------------------------------------------------------------

    /** Loads Nebula tile pictures into list rows (memory + disk cache, small decode). */
    private final class Tiles {
        private final File dir;
        private final LruCache<String, Bitmap> mem = new LruCache<>(120);
        private final ExecutorService pool = Executors.newFixedThreadPool(3);

        Tiles(File dir) { this.dir = dir; }

        void load(final String url, final ImageView iv) {
            iv.setTag(url);
            if (url == null || url.isEmpty()) {
                iv.setImageResource(R.mipmap.ic_launcher);
                return;
            }
            Bitmap b = mem.get(url);
            if (b != null) {
                iv.setImageBitmap(b);
                return;
            }
            iv.setImageDrawable(null);
            pool.submit(() -> {
                try {
                    File f = new File(dir, Integer.toHexString(url.hashCode()) + "_" + url.length());
                    if (!f.isFile()) Nebula.download(url, f);
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(f.getPath(), o);
                    int s = 1;
                    while (o.outWidth / (s * 2) >= 320) s *= 2;
                    o = new BitmapFactory.Options();
                    o.inSampleSize = s;
                    final Bitmap bm = BitmapFactory.decodeFile(f.getPath(), o);
                    if (bm == null) return;
                    mem.put(url, bm);
                    mHandler.post(() -> { if (url.equals(iv.getTag())) iv.setImageBitmap(bm); });
                } catch (Exception e) {
                    // no picture: leave the row without one
                }
            });
        }
    }
}
