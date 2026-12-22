/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.touchhle.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.chip.Chip;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.imageview.ShapeableImageView;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pure Material 3 launcher for touchHLE.
 *
 * Runs in the default process without loading SDL or touchHLE native libraries.
 * Starting an app starts EmulatorActivity (extends SDLActivity) in the separate
 * ":emulator" process with args [bundlePath, quickOptionFlags...].
 */
public class MainActivity extends AppCompatActivity {
    private static final int REQ_IMPORT_IPA = 4101;
    private static final int REQ_PICK_WALLPAPER = 4102;
    private static final long MAX_PLIST_BYTES = 8L * 1024L * 1024L;
    private static final long MAX_ICON_BYTES = 32L * 1024L * 1024L;
    private static final long MAX_OPTIONS_READ_BYTES = 2L * 1024L * 1024L;
    private static final long MAX_LOG_TAIL_BYTES = 512L * 1024L;
    private static final String PREFS_QUICK = "quick_options";

    private File baseDir;
    private File appsDir;

    private ImageView wallpaperView;
    private View wallpaperScrim;
    private RecyclerView appsRecyclerView;
    private TextView emptyText;
    private TextView dataPathText;
    private LinearProgressIndicator importProgress;
    private MaterialButton importButton;

    private AppsAdapter adapter;
    private final List<AppItem> appsList = new ArrayList<>();
    private final Map<String, Bitmap> iconCache = new HashMap<>();
    private int appsGeneration = 0;
    private int wallpaperGeneration = 0;

    /** A single .ipa or .app bundle shown on the launcher grid. */
    private static final class AppItem {
        final File file;
        final boolean isIpa;
        String title;
        String bundleId;
        String bundleDirName;
        String subtitle;

        AppItem(File file, boolean isIpa) {
            this.file = file;
            this.isIpa = isIpa;
            this.title = file.getName();
            this.bundleId = file.getName();
            this.subtitle = "";
        }

        String cacheKey() {
            return file.getAbsolutePath() + ":" + file.lastModified() + ":" + file.length();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        File ext = getExternalFilesDir(null);
        baseDir = ext != null ? ext : getFilesDir();
        appsDir = new File(baseDir, "touchHLE_apps");
        if (!appsDir.exists()) {
            appsDir.mkdirs();
        }

        wallpaperView = findViewById(R.id.wallpaperView);
        wallpaperScrim = findViewById(R.id.wallpaperScrim);
        appsRecyclerView = findViewById(R.id.appsRecyclerView);
        emptyText = findViewById(R.id.emptyText);
        dataPathText = findViewById(R.id.dataPathText);
        importProgress = findViewById(R.id.importProgress);
        importButton = findViewById(R.id.importButton);

        if (dataPathText != null) {
            dataPathText.setText(appsDir.getAbsolutePath());
        }

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setTitle(BuildConfig.APP_NAME);
        toolbar.setSubtitle(versionLabel());
        toolbar.inflateMenu(R.menu.launcher_menu);
        toolbar.setOnMenuItemClickListener(new Toolbar.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                int id = item.getItemId();
                if (id == R.id.action_refresh) {
                    refreshAll();
                    return true;
                } else if (id == R.id.action_set_wallpaper) {
                    startWallpaperPicker();
                    return true;
                } else if (id == R.id.action_clear_wallpaper) {
                    clearWallpaperImage();
                    return true;
                } else if (id == R.id.action_copyright) {
                    showLicensesDialog();
                    return true;
                } else if (id == R.id.action_website) {
                    openWebsite();
                    return true;
                } else if (id == R.id.action_about) {
                    showAboutDialog();
                    return true;
                }
                return false;
            }
        });

        appsRecyclerView.setLayoutManager(new GridLayoutManager(this, computeSpanCount()));
        appsRecyclerView.setClipToPadding(false);
        adapter = new AppsAdapter();
        appsRecyclerView.setAdapter(adapter);

        importButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startImportIpa();
            }
        });
        findViewById(R.id.fileManagerButton).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFileManager();
            }
        });
        findViewById(R.id.optionsButton).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showGlobalOptionsEditor();
            }
        });
        findViewById(R.id.logButton).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLogViewer();
            }
        });
        findViewById(R.id.refreshButton).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshAll();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (appsRecyclerView != null) {
            appsRecyclerView.setLayoutManager(new GridLayoutManager(this, computeSpanCount()));
        }
        loadAppsAsync();
        loadWallpaperAsync();
    }

    private void refreshAll() {
        loadAppsAsync();
        loadWallpaperAsync();
        toast(getString(R.string.refreshed));
    }

    private int computeSpanCount() {
        float density = getResources().getDisplayMetrics().density;
        int widthDp = (int) (getResources().getDisplayMetrics().widthPixels / density);
        return Math.max(3, widthDp / 110);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private String versionLabel() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return BuildConfig.APP_NAME + "  " + (pi.versionName != null ? pi.versionName : "");
        } catch (Exception e) {
            return BuildConfig.APP_NAME;
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void copyText(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            toast(getString(R.string.copied));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null) {
            return;
        }
        if (requestCode == REQ_IMPORT_IPA) {
            final List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) {
                        uris.add(u);
                    }
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty()) {
                importIpasAsync(uris);
            }
        } else if (requestCode == REQ_PICK_WALLPAPER) {
            Uri uri = data.getData();
            if (uri != null) {
                setWallpaperFromUriAsync(uri);
            }
        }
    }

    // ================= App grid & bundle metadata =================

    private java.util.concurrent.ExecutorService iconExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor();

    @Override
    protected void onDestroy() {
        iconExecutor.shutdownNow();
        super.onDestroy();
    }

    private void loadAppsAsync() {
        final int gen = ++appsGeneration;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final List<AppItem> result = new ArrayList<>();
                try {
                    if (!appsDir.exists()) {
                        appsDir.mkdirs();
                    }
                    File[] files = appsDir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            if (f.isFile() && f.getName().endsWith(".ipa")) {
                                result.add(loadIpaMetadata(f));
                            } else if (f.isDirectory() && f.getName().endsWith(".app")) {
                                result.add(loadAppDirMetadata(f));
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Return whatever items we could read.
                }
                Collections.sort(result, new Comparator<AppItem>() {
                    @Override
                    public int compare(AppItem a, AppItem b) {
                        return a.title.compareToIgnoreCase(b.title);
                    }
                });
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != appsGeneration || isFinishing()) {
                            return;
                        }
                        synchronized (appsList) {
                            appsList.clear();
                            appsList.addAll(result);
                        }
                        adapter.notifyDataSetChanged();
                        boolean empty = result.isEmpty();
                        emptyText.setVisibility(empty ? View.VISIBLE : View.GONE);
                        emptyText.setText(getString(R.string.empty_apps_message) + "\n" + appsDir.getAbsolutePath());
                    }
                });
            }
        }, "touchHLE-scan-apps");
        t.start();
    }

    private AppItem loadIpaMetadata(File ipaFile) {
        AppItem item = new AppItem(ipaFile, true);
        item.bundleId = ipaFile.getName();
        String baseName = ipaFile.getName().substring(0, ipaFile.getName().length() - 4);
        item.title = baseName;
        item.subtitle = getString(R.string.label_ipa);

        ZipFile zip = null;
        try {
            zip = new ZipFile(ipaFile);
            String prefix = null;
            String appDirName = null;
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (!name.startsWith("Payload/")) {
                    continue;
                }
                String rest = name.substring("Payload/".length());
                int slash = rest.indexOf('/');
                String firstSeg = slash >= 0 ? rest.substring(0, slash) : rest;
                if (firstSeg.endsWith(".app") && firstSeg.length() > 4) {
                    prefix = "Payload/" + firstSeg + "/";
                    appDirName = firstSeg.substring(0, firstSeg.length() - 4);
                    break;
                }
            }
            if (prefix == null) {
                return item;
            }
            if (appDirName != null && appDirName.length() > 0) {
                item.title = appDirName;
            }
            Map<String, Object> plist = readZipPlist(zip, prefix + "Info.plist");
            fillFromPlist(plist, item);

            Map<String, String> pngIndex = new HashMap<>();
            java.util.Enumeration<? extends ZipEntry> e2 = zip.entries();
            while (e2.hasMoreElements()) {
                ZipEntry ze = e2.nextElement();
                String n = ze.getName();
                if (!ze.isDirectory() && n.startsWith(prefix) && n.toLowerCase(Locale.ROOT).endsWith(".png")) {
                    pngIndex.put(n.toLowerCase(Locale.ROOT), n);
                }
            }
            List<String> iconPaths = iconCandidates(plist);
            for (String rel : iconPaths) {
                String actual = pngIndex.get((prefix + rel).toLowerCase(Locale.ROOT));
                if (actual != null) {
                    ZipEntry ze = zip.getEntry(actual);
                    byte[] bytes = ze != null ? readZipEntryCapped(zip, ze, MAX_ICON_BYTES) : null;
                    if (bytes != null) {
                        Bitmap bm = AppIconDecoder.decodeIcon(bytes, 192);
                        if (bm != null) {
                            synchronized (iconCache) {
                                iconCache.put(item.cacheKey(), bm);
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Show item with title from file name and default icon.
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                }
            }
        }
        return item;
    }

    private AppItem loadAppDirMetadata(File appDir) {
        AppItem item = new AppItem(appDir, false);
        String dirName = appDir.getName();
        item.bundleDirName = dirName.endsWith(".app") ? dirName.substring(0, dirName.length() - 4) : dirName;
        item.title = item.bundleDirName;
        item.bundleId = dirName;
        item.subtitle = getString(R.string.label_app_bundle);
        try {
            Map<String, Object> plist = readFilePlist(new File(appDir, "Info.plist"));
            fillFromPlist(plist, item);
            for (String rel : iconCandidates(plist)) {
                File iconFile = safeChildFile(appDir, rel);
                if (iconFile != null && iconFile.isFile()) {
                    byte[] bytes = readFileCapped(iconFile, MAX_ICON_BYTES);
                    if (bytes != null) {
                        Bitmap bm = AppIconDecoder.decodeIcon(bytes, 192);
                        if (bm != null) {
                            synchronized (iconCache) {
                                iconCache.put(item.cacheKey(), bm);
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return item;
    }

    private void fillFromPlist(Map<String, Object> plist, AppItem item) {
        if (plist == null || plist.isEmpty()) {
            return;
        }
        String display = strVal(plist.get("CFBundleDisplayName"));
        String name = strVal(plist.get("CFBundleName"));
        String bid = strVal(plist.get("CFBundleIdentifier"));
        if (display != null && display.length() > 0) {
            item.title = display;
        } else if (name != null && name.length() > 0) {
            item.title = name;
        }
        if (bid != null && bid.length() > 0) {
            item.bundleId = bid;
        }
    }

    private static String strVal(Object o) {
        return o instanceof String ? (String) o : null;
    }

    private Map<String, Object> readZipPlist(ZipFile zip, String entryName) {
        byte[] bytes = readZipEntryCapped(zip, zip.getEntry(entryName), MAX_PLIST_BYTES);
        return bytes != null ? PlistParser.parse(bytes) : null;
    }

    private Map<String, Object> readFilePlist(File f) {
        byte[] bytes = readFileCapped(f, MAX_PLIST_BYTES);
        return bytes != null ? PlistParser.parse(bytes) : null;
    }

    private byte[] readZipEntryCapped(ZipFile zip, ZipEntry ze, long cap) {
        if (ze == null || (ze.getSize() >= 0 && ze.getSize() > cap)) {
            return null;
        }
        InputStream in = null;
        try {
            in = zip.getInputStream(ze);
            return readStreamCapped(in, cap);
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private byte[] readFileCapped(File f, long cap) {
        if (f == null || !f.isFile() || f.length() > cap) {
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            return readStreamCapped(in, cap);
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private byte[] readStreamCapped(InputStream in, long cap) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > cap) {
                return null;
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static File safeChildFile(File parent, String rel) {
        if (rel == null || rel.indexOf("..") >= 0 || rel.indexOf('\\') >= 0) {
            return null;
        }
        String clean = rel;
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        if (clean.length() == 0) {
            return null;
        }
        File direct = new File(parent, clean);
        if (direct.isFile()) {
            return direct;
        }
        // Case-insensitive fallback on the basename.
        String base = clean;
        int slash = clean.lastIndexOf('/');
        if (slash >= 0) {
            File sub = new File(parent, clean.substring(0, slash));
            if (sub.isDirectory()) {
                File[] kids = sub.listFiles();
                if (kids != null) {
                    for (File k : kids) {
                        if (k.getName().equalsIgnoreCase(clean.substring(slash + 1))) {
                            return k;
                        }
                    }
                }
            }
        } else {
            File[] kids = parent.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (k.getName().equalsIgnoreCase(base)) {
                        return k;
                    }
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<String> iconCandidates(Map<String, Object> plist) {
        List<String> ordered = new ArrayList<>();
        if (plist != null) {
            List<String> iconFileList = collectIconNames(plist.get("CFBundleIconFiles"));
            List<String> iconFiles = iconFileList.isEmpty() ? new ArrayList<String>() : iconFileList;
            String iconFile = strVal(plist.get("CFBundleIconFile"));
            if (iconFile != null) {
                addIfMissing(iconFiles, iconFile);
            }
            Object iconsObj = plist.get("CFBundleIcons");
            if (iconsObj instanceof Map) {
                Object prim = ((Map<String, Object>) iconsObj).get("CFBundlePrimaryIcon");
                if (prim instanceof Map) {
                    List<String> fromDict = collectIconNames(((Map<String, Object>) prim).get("CFBundleIconFiles"));
                    for (int i = fromDict.size() - 1; i >= 0; i--) {
                        addFront(iconFiles, fromDict.get(i));
                    }
                }
            }
            // Prefer Icon.png / Icon-72 style names first if listed, keeping order otherwise.
            for (String s : iconFiles) {
                addIconVariants(ordered, s);
            }
        }
        addIconVariants(ordered, "Icon.png");
        addIconVariants(ordered, "icon.png");
        addIconVariants(ordered, "Icon@2x.png");
        addIconVariants(ordered, "AppIcon60x60@2x.png");
        addIconVariants(ordered, "AppIcon60x60.png");
        return ordered;
    }

    private List<String> collectIconNames(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof String) {
            out.add((String) v);
        } else if (v instanceof List) {
            List<?> list = (List<?>) v;
            for (Object o : list) {
                if (o instanceof String) {
                    out.add((String) o);
                }
            }
        }
        return out;
    }

    private void addIfMissing(List<String> list, String s) {
        if (!list.contains(s)) {
            list.add(s);
        }
    }

    private void addFront(List<String> list, String s) {
        if (!list.contains(s)) {
            list.add(0, s);
        }
    }

    private void addIconVariants(List<String> out, String name) {
        if (name == null) {
            return;
        }
        String clean = name.trim();
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        if (clean.length() == 0 || clean.indexOf("..") >= 0) {
            return;
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        String base = clean;
        if (lower.endsWith(".png")) {
            base = clean.substring(0, clean.length() - 4);
        }
        addIfMissing(out, base + ".png");
        if (base.indexOf('@') < 0) {
            addIfMissing(out, base + "@2x.png");
            addIfMissing(out, base + "@3x.png");
        }
        if (lower.endsWith(".png")) {
            addIfMissing(out, clean);
        }
    }

    // ================= RecyclerView adapter =================

    private final class AppsAdapter extends RecyclerView.Adapter<AppsAdapter.Holder> {
        final class Holder extends RecyclerView.ViewHolder {
            final MaterialCardView card;
            final ShapeableImageView icon;
            final TextView name;
            final TextView subtitle;
            final MaterialButton optionsButton;

            Holder(View v) {
                super(v);
                card = (MaterialCardView) v;
                icon = (ShapeableImageView) v.findViewById(R.id.appIcon);
                name = (TextView) v.findViewById(R.id.appName);
                subtitle = (TextView) v.findViewById(R.id.appSubtitle);
                optionsButton = (MaterialButton) v.findViewById(R.id.appOptionsButton);
            }
        }

        @Override
        public Holder onCreateViewHolder(ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_app, parent, false);
            return new Holder(v);
        }

        @Override
        public void onBindViewHolder(Holder h, int position) {
            final AppItem item;
            synchronized (appsList) {
                item = appsList.get(position);
            }
            h.name.setText(item.title);
            h.subtitle.setText(item.subtitle);
            h.icon.setTag(item.cacheKey());
            Bitmap cached;
            synchronized (iconCache) {
                cached = iconCache.get(item.cacheKey());
            }
            if (cached != null && !cached.isRecycled()) {
                h.icon.setImageBitmap(cached);
            } else {
                h.icon.setImageResource(BuildConfig.APP_ICON);
            }
            h.card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    launchApp(item);
                }
            });
            h.card.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showQuickOptionsBottomSheet(item);
                    return true;
                }
            });
            h.optionsButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showQuickOptionsBottomSheet(item);
                }
            });
        }

        @Override
        public int getItemCount() {
            synchronized (appsList) {
                return appsList.size();
            }
        }
    }

    // ================= Launching in :emulator process =================

    private String quickPrefix(String bundleId) {
        return "app_" + Uri.encode(bundleId != null ? bundleId : "") + "_";
    }

    private ArrayList<String> buildLaunchArgs(AppItem item) {
        ArrayList<String> args = new ArrayList<>();
        args.add(item.file.getAbsolutePath());
        SharedPreferences p = getSharedPreferences(PREFS_QUICK, MODE_PRIVATE);
        String prefix = quickPrefix(item.bundleId);
        String scale = p.getString(prefix + "scale", "");
        if (scale != null && scale.length() > 0) {
            args.add("--scale-hack=" + scale);
        }
        String orient = p.getString(prefix + "orient", "");
        if ("left".equals(orient)) {
            args.add("--landscape-left");
        } else if ("right".equals(orient)) {
            args.add("--landscape-right");
        } else if ("updown".equals(orient)) {
            args.add("--upside-down");
        }
        if (p.getBoolean(prefix + "network", false)) {
            args.add("--allow-network-access");
        }
        if (!p.getBoolean(prefix + "tilt", true)) {
            args.add("--disable-analog-stick-tilt-controls");
        }
        return args;
    }

    private void launchApp(AppItem item) {
        if (!item.file.exists()) {
            toast(getString(R.string.app_missing));
            loadAppsAsync();
            return;
        }
        ArrayList<String> argsList = buildLaunchArgs(item);
        String[] args = argsList.toArray(new String[argsList.size()]);
        try {
            Intent intent = new Intent(this, EmulatorActivity.class);
            intent.putExtra(EmulatorActivity.EXTRA_ARGS, args);
            startActivity(intent);
        } catch (Exception e) {
            toast(getString(R.string.could_not_launch) + ": " + e.getMessage());
        }
    }

    // ================= Per-app Quick Options bottom sheet =================

    private void showQuickOptionsBottomSheet(final AppItem item) {
        final BottomSheetDialog sheet = new BottomSheetDialog(this);
        final SharedPreferences prefs = getSharedPreferences(PREFS_QUICK, MODE_PRIVATE);
        final String prefix = quickPrefix(item.bundleId);

        int screenH = getResources().getDisplayMetrics().heightPixels;
        int sheetH = Math.min((int) (screenH * 0.86f), dp(660));

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, sheetH));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        int hpad = dp(22);
        header.setPadding(hpad, dp(16), hpad, dp(4));
        container.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView titleTv = new TextView(this);
        titleTv.setText(item.title);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(titleTv);

        TextView subTv = new TextView(this);
        subTv.setText(item.bundleId);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        header.addView(subTv);

        TextView pathTv = new TextView(this);
        pathTv.setText(item.file.getAbsolutePath());
        pathTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        pathTv.setMaxLines(2);
        pathTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        pathTv.setTypeface(Typeface.MONOSPACE);
        header.addView(pathTv);

        View content = getLayoutInflater().inflate(R.layout.dialog_quick_options, container, false);
        container.addView(content, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final Chip cScaleDefault = (Chip) content.findViewById(R.id.scaleDefault);
        final Chip cScale1 = (Chip) content.findViewById(R.id.scale1);
        final Chip cScale2 = (Chip) content.findViewById(R.id.scale2);
        final Chip cScale3 = (Chip) content.findViewById(R.id.scale3);
        final Chip cScale4 = (Chip) content.findViewById(R.id.scale4);
        final Chip cOrientDefault = (Chip) content.findViewById(R.id.orientDefault);
        final Chip cOrientLeft = (Chip) content.findViewById(R.id.orientLeft);
        final Chip cOrientRight = (Chip) content.findViewById(R.id.orientRight);
        final Chip cOrientUpDown = (Chip) content.findViewById(R.id.orientUpsideDown);
        final MaterialSwitch swNetwork = (MaterialSwitch) content.findViewById(R.id.networkSwitch);
        final MaterialSwitch swTilt = (MaterialSwitch) content.findViewById(R.id.tiltSwitch);

        Runnable loadIntoUi = new Runnable() {
            @Override
            public void run() {
                String scale = prefs.getString(prefix + "scale", "");
                cScaleDefault.setChecked(scale == null || scale.length() == 0);
                cScale1.setChecked("1".equals(scale));
                cScale2.setChecked("2".equals(scale));
                cScale3.setChecked("3".equals(scale));
                cScale4.setChecked("4".equals(scale));
                String orient = prefs.getString(prefix + "orient", "");
                cOrientDefault.setChecked(orient == null || orient.length() == 0);
                cOrientLeft.setChecked("left".equals(orient));
                cOrientRight.setChecked("right".equals(orient));
                cOrientUpDown.setChecked("updown".equals(orient));
                swNetwork.setChecked(prefs.getBoolean(prefix + "network", false));
                swTilt.setChecked(prefs.getBoolean(prefix + "tilt", true));
            }
        };
        loadIntoUi.run();

        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        buttonRow.setPadding(hpad, dp(4), hpad, dp(16));
        container.addView(buttonRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final MaterialButton btnReset = new MaterialButton(this);
        btnReset.setText("Reset");
        MaterialButton btnSave = new MaterialButton(this);
        btnSave.setText(R.string.save);
        MaterialButton btnLaunch = new MaterialButton(this);
        btnLaunch.setText(R.string.launch);

        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.setMargins(dp(4), 0, dp(4), 0);
        buttonRow.addView(btnReset, bp);
        buttonRow.addView(btnSave, bp);
        buttonRow.addView(btnLaunch, bp);

        btnReset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.edit()
                    .remove(prefix + "scale")
                    .remove(prefix + "orient")
                    .remove(prefix + "network")
                    .remove(prefix + "tilt")
                    .apply();
                loadIntoUi.run();
            }
        });
        btnSave.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveQuickOptionsFromUi(prefs, prefix, cScaleDefault, cScale1, cScale2, cScale3, cScale4,
                    cOrientDefault, cOrientLeft, cOrientRight, cOrientUpDown, swNetwork, swTilt);
                toast(getString(R.string.quick_options_saved));
                sheet.dismiss();
            }
        });
        btnLaunch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveQuickOptionsFromUi(prefs, prefix, cScaleDefault, cScale1, cScale2, cScale3, cScale4,
                    cOrientDefault, cOrientLeft, cOrientRight, cOrientUpDown, swNetwork, swTilt);
                sheet.dismiss();
                launchApp(item);
            }
        });

        sheet.setContentView(container);
        sheet.show();
    }

    private void saveQuickOptionsFromUi(SharedPreferences prefs, String prefix,
        Chip cScaleDefault, Chip cScale1, Chip cScale2, Chip cScale3, Chip cScale4,
        Chip cOrientDefault, Chip cOrientLeft, Chip cOrientRight, Chip cOrientUpDown,
        MaterialSwitch swNetwork, MaterialSwitch swTilt) {
        String scale = "";
        if (cScale1.isChecked()) {
            scale = "1";
        } else if (cScale2.isChecked()) {
            scale = "2";
        } else if (cScale3.isChecked()) {
            scale = "3";
        } else if (cScale4.isChecked()) {
            scale = "4";
        } else if (!cScaleDefault.isChecked()) {
            scale = "";
        }
        String orient = "";
        if (cOrientLeft.isChecked()) {
            orient = "left";
        } else if (cOrientRight.isChecked()) {
            orient = "right";
        } else if (cOrientUpDown.isChecked()) {
            orient = "updown";
        } else if (!cOrientDefault.isChecked()) {
            orient = "";
        }
        prefs.edit()
            .putString(prefix + "scale", scale)
            .putString(prefix + "orient", orient)
            .putBoolean(prefix + "network", swNetwork.isChecked())
            .putBoolean(prefix + "tilt", swTilt.isChecked())
            .apply();
    }

    // ================= SAF .ipa import =================

    private void startImportIpa() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(intent, REQ_IMPORT_IPA);
        } catch (Exception e) {
            toast(getString(R.string.no_file_picker));
            showFileManagerFallback();
        }
    }

    private void importIpasAsync(final List<Uri> uris) {
        importProgress.setVisibility(View.VISIBLE);
        importButton.setEnabled(false);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                int okCount = 0;
                int failCount = 0;
                for (Uri uri : uris) {
                    boolean ok = false;
                    try {
                        String rawName = queryDisplayName(uri);
                        String baseName = sanitizeBaseName(rawName);
                        File partFile = new File(appsDir, baseName + ".ipa.part");
                        if (partFile.exists()) {
                            partFile.delete();
                        }
                        copyUriToFile(uri, partFile);
                        if (isValidIpa(partFile)) {
                            File target = chooseUniqueFile(appsDir, baseName, ".ipa");
                            if (!partFile.renameTo(target)) {
                                copyFile(partFile, target);
                                partFile.delete();
                            }
                            ok = target.isFile();
                        } else {
                            partFile.delete();
                        }
                    } catch (Exception e) {
                        ok = false;
                    }
                    // Clean any leftover .part files for this base name.

                    if (ok) {
                        okCount++;
                    } else {
                        failCount++;
                    }
                }
                final int fOk = okCount;
                final int fFail = failCount;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) {
                            return;
                        }
                        importProgress.setVisibility(View.GONE);
                        importButton.setEnabled(true);
                        if (fFail == 0) {
                            toast(getString(R.string.import_done) + " (" + fOk + ")");
                        } else {
                            toast(getString(R.string.import_done) + ": " + fOk + ", " + getString(R.string.import_failed) + ": " + fFail);
                        }
                        loadAppsAsync();
                    }
                });
            }
        }, "touchHLE-import-ipa");
        t.start();
    }

    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && name.length() > 0) {
                    return name;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return "app.ipa";
    }

    private String sanitizeBaseName(String raw) {
        String s = raw != null ? raw.trim() : "";
        // Strip path components if a provider returned a path-like display name.
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < s.length()) {
            s = s.substring(slash + 1);
        }
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
                continue;
            }
            clean.append(c);
        }
        s = clean.toString().trim();
        if (s.toLowerCase(Locale.ROOT).endsWith(".ipa")) {
            s = s.substring(0, s.length() - 4).trim();
        }
        if (s.length() == 0 || ".".equals(s)) {
            s = "app";
        }
        // Reserve room for " (999).ipa" on external storage.
        if (s.length() > 100) {
            s = s.substring(0, 100);
        }
        return s;
    }

    private File chooseUniqueFile(File dir, String baseName, String ext) {
        File candidate = new File(dir, baseName + ext);
        int n = 1;
        while (candidate.exists()) {
            candidate = new File(dir, baseName + " (" + (n++) + ")" + ext);
        }
        return candidate;
    }

    private void copyUriToFile(Uri uri, File dest) throws IOException {
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in == null) {
                throw new IOException("Could not open input stream");
            }
            out = new FileOutputStream(dest);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void copyFile(File src, File dest) throws IOException {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dest);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private boolean isValidIpa(File f) {
        if (f == null || !f.isFile() || f.length() == 0) {
            return false;
        }
        ZipFile zip = null;
        try {
            zip = new ZipFile(f);
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry ze = entries.nextElement();
                String name = ze.getName();
                if (name.startsWith("Payload/")) {
                    String rest = name.substring("Payload/".length());
                    int slash = rest.indexOf('/');
                    String firstSeg = slash >= 0 ? rest.substring(0, slash) : rest;
                    if (firstSeg.endsWith(".app") && firstSeg.length() > 4) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ================= File manager & fallback =================

    private void openFileManager() {
        if (!appsDir.exists()) {
            appsDir.mkdirs();
        }
        String authority = BuildConfig.APPLICATION_ID + ".provider";
        String docId = "root/touchHLE_apps";
        Uri docUri = DocumentsContract.buildDocumentUri(authority, docId);

        // 1) Try opening the touchHLE_apps folder document in a file manager.
        try {
            Intent view = new Intent(Intent.ACTION_VIEW, docUri);
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            startActivity(view);
            return;
        } catch (Exception ignored) {
        }

        // 2) Try SAF DocumentsUI tree browser rooted at touchHLE_apps.
        try {
            Intent tree = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            tree.putExtra("android.provider.extra.INITIAL_URI", docUri);
            startActivity(tree);
            return;
        } catch (Exception ignored) {
        }

        // 3) Always-available fallback dialog with path + Import button.
        showFileManagerFallback();
    }

    private void showFileManagerFallback() {
        String msg = getString(R.string.file_manager_fallback_message)
            + "\n\n" + appsDir.getAbsolutePath()
            + "\n\n" + getString(R.string.label_data_folder) + ":\n" + baseDir.getAbsolutePath();
        new MaterialAlertDialogBuilder(this)
            .setTitle(R.string.file_manager_title)
            .setMessage(msg)
            .setPositiveButton(R.string.import_ipa, new android.content.DialogInterface.OnClickListener() {
                @Override
                public void onClick(android.content.DialogInterface dialog, int which) {
                    startImportIpa();
                }
            })
            .setNeutralButton(R.string.copy_path, new android.content.DialogInterface.OnClickListener() {
                @Override
                public void onClick(android.content.DialogInterface dialog, int which) {
                    copyText("touchHLE path", appsDir.getAbsolutePath());
                }
            })
            .setNegativeButton(R.string.close, null)
            .show();
    }

    // ================= Global touchHLE_options.txt editor =================

    private void showGlobalOptionsEditor() {
        final File optFile = new File(baseDir, "touchHLE_options.txt");
        View view = getLayoutInflater().inflate(R.layout.dialog_options_editor, null);
        final TextInputEditText edit = (TextInputEditText) view.findViewById(R.id.optionsEditText);
        TextView hint = (TextView) view.findViewById(R.id.optionsHintText);
        hint.setText(getString(R.string.options_editor_hint) + "\n" + optFile.getAbsolutePath());

        // Only READ the user's file here; never write template/example content into it.
        String current = "";
        byte[] bytes = readFileCapped(optFile, MAX_OPTIONS_READ_BYTES);
        if (bytes != null) {
            current = new String(bytes, StandardCharsets.UTF_8);
        }
        edit.setText(current);
        edit.setSelection(edit.getText() != null ? edit.getText().length() : 0);

        final AlertDialog dialog = new MaterialAlertDialogBuilder(this)
            .setTitle(R.string.options_editor_title)
            .setView(view)
            .setPositiveButton(R.string.save, null)
            .setNeutralButton(R.string.options_help, null)
            .setNegativeButton(R.string.close, null)
            .create();

        dialog.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        String text = edit.getText() != null ? edit.getText().toString() : "";
                        if (writeFileText(optFile, text)) {
                            toast(getString(R.string.options_saved));
                            dialog.dismiss();
                        } else {
                            toast(getString(R.string.save_failed));
                        }
                    }
                });
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showOptionsHelpViewer();
                    }
                });
            }
        });
        dialog.show();
    }

    private void showOptionsHelpViewer() {
        String help = readAssetText("OPTIONS_HELP.txt");
        if (help != null && help.trim().length() > 0) {
            showTextViewer(getString(R.string.options_help), help);
            return;
        }
        // Also show touchHLE_default_options.txt as a read-only reference if needed.
        String defOpts = readAssetText("touchHLE_default_options.txt");
        if (defOpts != null && defOpts.trim().length() > 0) {
            showTextViewer("touchHLE_default_options.txt", defOpts);
            return;
        }
        File helpOnDisk = new File(baseDir, "OPTIONS_HELP.txt");
        byte[] b = readFileCapped(helpOnDisk, MAX_PLIST_BYTES);
        if (b != null) {
            showTextViewer(getString(R.string.options_help), new String(b, StandardCharsets.UTF_8));
        } else {
            toast(getString(R.string.options_help_missing));
        }
    }

    private boolean writeFileText(File file, String text) {
        FileOutputStream fos = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            fos = new FileOutputStream(file, false);
            fos.write(text.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.getFD().sync();
            fos.close();
            fos = null;
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ================= Log viewer & text viewer =================

    private void showLogViewer() {
        final File logFile = new File(baseDir, "touchHLE_log.txt");
        View view = getLayoutInflater().inflate(R.layout.dialog_text_viewer, null);
        final TextView tv = (TextView) view.findViewById(R.id.viewerText);
        final TextView[] holder = new TextView[]{tv};

        final AlertDialog dialog = new MaterialAlertDialogBuilder(this)
            .setTitle("touchHLE_log.txt")
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.menu_refresh, null)
            .create();

        final Runnable reload = new Runnable() {
            @Override
            public void run() {
                holder[0].setText(R.string.menu_refresh + "...");
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final String content = readLogTail(logFile);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing() && holder[0] != null) {
                                    holder[0].setText(content);
                                }
                            }
                        });
                    }
                }, "touchHLE-read-log");
                t.start();
            }
        };
        reload.run();

        dialog.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        reload.run();
                    }
                });
            }
        });
        dialog.show();
    }

    private String readLogTail(File logFile) {
        if (!logFile.isFile() || logFile.length() == 0) {
            return getString(R.string.no_log_yet) + "\n" + logFile.getAbsolutePath();
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(logFile, "r");
            long len = raf.length();
            long start = len > MAX_LOG_TAIL_BYTES ? (len - MAX_LOG_TAIL_BYTES) : 0L;
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = s.indexOf('\n');
                if (nl >= 0 && nl < 2048) {
                    s = s.substring(nl + 1);
                }
                s = "(...) \n" + s;
            }
            return s;
        } catch (Exception e) {
            return logFile.getAbsolutePath() + "\n" + e.getMessage();
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private String readAssetText(String name) {
        InputStream in = null;
        try {
            in = getAssets().open(name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > 8 * 1024 * 1024) {
                    break;
                }
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void showTextViewer(String title, String body) {
        View view = getLayoutInflater().inflate(R.layout.dialog_text_viewer, null);
        TextView tv = (TextView) view.findViewById(R.id.viewerText);
        tv.setText(body != null ? body : "");
        final TextView[] ref = new TextView[]{tv};
        final AlertDialog dialog = new MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.copy, null)
            .create();
        dialog.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        copyText("text", ref[0].getText().toString());
                    }
                });
            }
        });
        dialog.show();
    }

    // ================= Copyright / licenses & About =================

    private void showLicensesDialog() {
        View view = getLayoutInflater().inflate(R.layout.dialog_text_viewer, null);
        final TextView tv = (TextView) view.findViewById(R.id.viewerText);
        tv.setText(R.string.menu_refresh);
        final AlertDialog dialog = new MaterialAlertDialogBuilder(this)
            .setTitle(R.string.copyright_info)
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.copy, null)
            .create();
        dialog.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        copyText("licenses", tv.getText().toString());
                    }
                });
            }
        });
        dialog.show();

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String text;
                try {
                    text = Licenses.getText(getApplicationContext());
                } catch (Throwable err) {
                    text = "Failed to load license text: " + err.getMessage();
                }
                final String fText = text;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing()) {
                            try {
                                tv.setText(fText);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                });
            }
        }, "touchHLE-licenses");
        t.start();
    }

    private void showAboutDialog() {
        StringBuilder sb = new StringBuilder();
        sb.append(BuildConfig.APP_NAME).append("\n");
        sb.append("Version: ").append(versionLabel()).append("\n\n");
        sb.append("Material 3 launcher for touchHLE.\n\n");
        sb.append(getString(R.string.label_data_folder)).append(":\n").append(baseDir.getAbsolutePath()).append("\n\n");
        sb.append(getString(R.string.file_manager_title)).append(":\n").append(appsDir.getAbsolutePath()).append("\n\n");
        sb.append(getString(R.string.about_wallpaper_hint));

        new MaterialAlertDialogBuilder(this)
            .setTitle(R.string.about_title)
            .setMessage(sb.toString())
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.website_label, new android.content.DialogInterface.OnClickListener() {
                @Override
                public void onClick(android.content.DialogInterface dialog, int which) {
                    openWebsite();
                }
            })
            .show();
    }

    private void openWebsite() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://touchhle.org/")));
        } catch (Exception e) {
            toast("https://touchhle.org/");
        }
    }

    // ================= Wallpaper =================

    private File findWallpaperFile() {
        String[] names = new String[]{"touchHLE_wallpaper.png", "touchHLE_wallpaper.jpg", "touchHLE_wallpaper.jpeg"};
        for (String n : names) {
            File f = new File(baseDir, n);
            if (f.isFile() && f.length() > 0) {
                return f;
            }
        }
        return null;
    }

    private void loadWallpaperAsync() {
        final int gen = ++wallpaperGeneration;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                File wp = findWallpaperFile();
                Bitmap decoded = null;
                if (wp != null) {
                    decoded = decodeSampledBitmap(wp.getAbsolutePath(),
                        Math.max(480, getResources().getDisplayMetrics().widthPixels),
                        Math.max(800, getResources().getDisplayMetrics().heightPixels));
                }
                final Bitmap fBmp = decoded;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != wallpaperGeneration || isFinishing()) {
                            return;
                        }
                        if (fBmp != null) {
                            wallpaperView.setImageBitmap(fBmp);
                            wallpaperView.setVisibility(View.VISIBLE);
                            wallpaperScrim.setVisibility(View.VISIBLE);
                            wallpaperScrim.setAlpha(0.84f);
                        } else {
                            wallpaperView.setImageDrawable(null);
                            wallpaperView.setVisibility(View.GONE);
                            wallpaperScrim.setVisibility(View.GONE);
                        }
                    }
                });
            }
        }, "touchHLE-wallpaper");
        t.start();
    }

    private Bitmap decodeSampledBitmap(String path, int reqWidth, int reqHeight) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, opts);
            int sample = 1;
            int w = opts.outWidth;
            int h = opts.outHeight;
            if (w <= 0 || h <= 0) {
                return null;
            }
            while ((w / 2 >= reqWidth / 2) && (h / 2 >= reqHeight / 2)) {
                w /= 2;
                h /= 2;
                sample *= 2;
            }
            BitmapFactory.Options out = new BitmapFactory.Options();
            out.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, out);
        } catch (Exception e) {
            return null;
        }
    }

    private void startWallpaperPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            startActivityForResult(intent, REQ_PICK_WALLPAPER);
        } catch (Exception e) {
            toast(getString(R.string.wallpaper_failed));
        }
    }

    private void setWallpaperFromUriAsync(final Uri uri) {
        importProgress.setVisibility(View.VISIBLE);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                File tmp = new File(baseDir, "touchHLE_wallpaper.tmp");
                try {
                    if (tmp.exists()) {
                        tmp.delete();
                    }
                    copyUriToFile(uri, tmp);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(tmp.getAbsolutePath(), opts);
                    if (opts.outWidth > 0 && opts.outHeight > 0) {
                        File target = new File(baseDir, "touchHLE_wallpaper.jpg");
                        String[] oldNames = new String[]{"touchHLE_wallpaper.png", "touchHLE_wallpaper.jpg", "touchHLE_wallpaper.jpeg"};
                        for (String n : oldNames) {
                            File old = new File(baseDir, n);
                            if (old.exists()) {
                                old.delete();
                            }
                        }
                        if (!tmp.renameTo(target)) {
                            copyFile(tmp, target);
                        }
                        ok = target.isFile();
                    }
                } catch (Exception ignored) {
                } finally {
                    if (tmp.exists()) {
                        tmp.delete();
                    }
                }
                final boolean fOk = ok;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) {
                            return;
                        }
                        importProgress.setVisibility(View.GONE);
                        if (fOk) {
                            loadWallpaperAsync();
                            toast(getString(R.string.wallpaper_updated));
                        } else {
                            toast(getString(R.string.wallpaper_failed));
                        }
                    }
                });
            }
        }, "touchHLE-set-wallpaper");
        t.start();
    }

    private void clearWallpaperImage() {
        String[] names = new String[]{"touchHLE_wallpaper.png", "touchHLE_wallpaper.jpg", "touchHLE_wallpaper.jpeg"};
        for (String n : names) {
            File f = new File(baseDir, n);
            if (f.exists()) {
                f.delete();
            }
        }
        loadWallpaperAsync();
        toast(getString(R.string.wallpaper_cleared));
    }
}
