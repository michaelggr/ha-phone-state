package com.wb.haphonestate;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;

/**
 * 模块设置页：显示当前版本；从 GitHub Releases 检查更新并下载匹配本变体（Phone/Pad）的 APK 调起安装。
 * LSPosed 模块页的「打开」按钮会进入这里。
 */
public class SettingsActivity extends Activity {

    private static final String REPO = "michaelggr/ha-phone-state";
    private static final String API_LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String RELEASES_PAGE = "https://github.com/" + REPO + "/releases/latest";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private Button checkBtn;
    private Button installBtn;
    private Button webBtn;

    private String latestTag = "";
    private String assetUrl = "";
    private String assetName = "";
    private boolean downloading = false;

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(24));
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("HA Phone State");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView ver = new TextView(this);
        ver.setText("当前版本：" + currentVersion() + "\n作用域：仅需在 LSPosed 中勾选「系统界面」（com.android.systemui）");
        ver.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        ver.setPadding(0, dp(8), 0, dp(4));
        root.addView(ver);

        TextView desc = new TextView(this);
        desc.setText("零待机耗电：模块只在系统广播屏幕/电量变化时上报状态到 Home Assistant；本页面用于检查 GitHub 上的新版本并一键下载安装。");
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        desc.setPadding(0, dp(4), 0, dp(16));
        root.addView(desc);

        checkBtn = new Button(this);
        checkBtn.setText("检查更新");
        checkBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { checkUpdate(); }
        });
        root.addView(checkBtn);

        statusView = new TextView(this);
        statusView.setText("点击「检查更新」查询 GitHub 最新 Release");
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusView.setTextIsSelectable(true);
        statusView.setPadding(0, dp(14), 0, dp(10));
        root.addView(statusView);

        installBtn = new Button(this);
        installBtn.setText("下载并安装");
        installBtn.setVisibility(View.GONE);
        installBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { downloadAndInstall(); }
        });
        root.addView(installBtn);

        webBtn = new Button(this);
        webBtn.setText("打开发布页面");
        webBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE)));
                } catch (Throwable t) {
                    Toast.makeText(SettingsActivity.this, "无法打开浏览器：" + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        });
        root.addView(webBtn);

        setContentView(sv);
        checkUpdate();
    }

    private String currentVersion() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName == null ? "?" : pi.versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "HAPhoneState-Updater");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        return c;
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private void checkUpdate() {
        if (downloading) return;
        checkBtn.setEnabled(false);
        installBtn.setVisibility(View.GONE);
        statusView.setText("正在检查更新…");
        new Thread(new Runnable() {
            public void run() {
                try {
                    HttpURLConnection c = open(API_LATEST);
                    int code = c.getResponseCode();
                    InputStream in = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
                    String body = readAll(in);
                    c.disconnect();
                    if (code != 200) throw new IllegalStateException("HTTP " + code);
                    JSONObject rel = new JSONObject(body);
                    final String tag = rel.optString("tag_name", "").trim();
                    String notes = rel.optString("body", "").trim();
                    JSONArray assets = rel.optJSONArray("assets");
                    String want = getPackageName().endsWith(".pad") ? "Pad" : "Phone";
                    String url = "";
                    String name = "";
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.getJSONObject(i);
                            String n = a.optString("name", "");
                            String lower = n.toLowerCase();
                            if (lower.endsWith(".apk") && lower.contains(want.toLowerCase())) {
                                url = a.optString("browser_download_url", "");
                                name = n;
                                break;
                            }
                        }
                    }
                    final String fUrl = url;
                    final String fName = name;
                    final String fTag = tag;
                    final String fNotes = notes;
                    final String cur = currentVersion();
                    final boolean newer = compareVersion(fTag, cur) > 0;
                    ui.post(new Runnable() {
                        public void run() {
                            checkBtn.setEnabled(true);
                            latestTag = fTag;
                            assetUrl = fUrl;
                            assetName = fName;
                            if (fTag.isEmpty()) {
                                statusView.setText("未找到发布版本（仓库还没有 Release）");
                                return;
                            }
                            if (newer) {
                                StringBuilder sb = new StringBuilder();
                                sb.append("发现新版本 ").append(fTag).append("（当前 ").append(cur).append("）");
                                if (!fNotes.isEmpty()) {
                                    sb.append("\n\n更新说明：\n").append(fNotes.length() > 800 ? fNotes.substring(0, 800) + "…" : fNotes);
                                }
                                statusView.setText(sb.toString());
                                if (!fUrl.isEmpty()) {
                                    installBtn.setText("下载并安装 " + fName);
                                    installBtn.setVisibility(View.VISIBLE);
                                    installBtn.setEnabled(true);
                                } else {
                                    statusView.append("\n\n该 Release 中没有匹配本设备的 APK，请到发布页手动下载。");
                                }
                            } else {
                                statusView.setText("已是最新版本（" + cur + "）");
                            }
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        public void run() {
                            checkBtn.setEnabled(true);
                            String msg = t.getMessage();
                            if (msg == null) msg = t.getClass().getSimpleName();
                            statusView.setText("检查更新失败：" + msg + "\n请检查网络后重试，或点下方「打开发布页面」查看。");
                        }
                    });
                }
            }
        }).start();
    }

    private void downloadAndInstall() {
        if (downloading || assetUrl.isEmpty()) return;
        downloading = true;
        installBtn.setEnabled(false);
        checkBtn.setEnabled(false);
        statusView.setText("正在下载 " + assetName + " …");
        new Thread(new Runnable() {
            public void run() {
                HttpURLConnection c = null;
                try {
                    File out = new File(getCacheDir(), "update.apk");
                    if (out.exists() && !out.delete()) throw new IllegalStateException("无法清理旧安装包");
                    c = open(assetUrl);
                    c.setReadTimeout(30000);
                    int code = c.getResponseCode();
                    if (code != 200) throw new IllegalStateException("下载失败 HTTP " + code);
                    int total = c.getContentLength();
                    InputStream in = c.getInputStream();
                    FileOutputStream fos = new FileOutputStream(out);
                    byte[] buf = new byte[8192];
                    int n;
                    long got = 0;
                    int lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        got += n;
                        if (total > 0) {
                            final int pct = (int) (got * 100 / total);
                            if (pct / 10 != lastPct / 10) {
                                lastPct = pct;
                                final int fp = pct;
                                ui.post(new Runnable() {
                                    public void run() { statusView.setText("正在下载 " + assetName + " … " + fp + "%"); }
                                });
                            }
                        }
                    }
                    fos.close();
                    in.close();
                    c.disconnect();
                    if (out.length() < 1000) throw new IllegalStateException("下载的文件异常（" + out.length() + " 字节）");
                    ui.post(new Runnable() {
                        public void run() {
                            downloading = false;
                            checkBtn.setEnabled(true);
                            installBtn.setEnabled(true);
                            installApk();
                        }
                    });
                } catch (final Throwable t) {
                    if (c != null) c.disconnect();
                    ui.post(new Runnable() {
                        public void run() {
                            downloading = false;
                            checkBtn.setEnabled(true);
                            installBtn.setEnabled(true);
                            String msg = t.getMessage();
                            if (msg == null) msg = t.getClass().getSimpleName();
                            statusView.setText("下载失败：" + msg + "\n可点「打开发布页面」手动下载。");
                        }
                    });
                }
            }
        }).start();
    }

    private void installApk() {
        statusView.setText("下载完成，正在调起系统安装…（若弹出「安装未知应用」，请允许本应用）");
        try {
            Uri uri = Uri.parse("content://" + getPackageName() + ".apkprovider/update.apk");
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.setClipData(ClipData.newRawUri("update.apk", uri));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            statusView.setText("调起安装失败：" + t.getMessage() + "\n请确认已允许本应用「安装未知应用」，或到发布页手动下载。");
        }
    }

    static int compareVersion(String a, String b) {
        int[] x = parseVersion(a);
        int[] y = parseVersion(b);
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xi = i < x.length ? x[i] : 0;
            int yi = i < y.length ? y[i] : 0;
            if (xi != yi) return xi > yi ? 1 : -1;
        }
        return 0;
    }

    static int[] parseVersion(String s) {
        ArrayList<Integer> list = new ArrayList<Integer>();
        if (s != null) {
            StringBuilder cur = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch >= '0' && ch <= '9') {
                    cur.append(ch);
                } else if (cur.length() > 0) {
                    try { list.add(Integer.parseInt(cur.toString())); } catch (Throwable ignore) { }
                    cur.setLength(0);
                }
            }
            if (cur.length() > 0) {
                try { list.add(Integer.parseInt(cur.toString())); } catch (Throwable ignore) { }
            }
        }
        int[] r = new int[list.size()];
        for (int i = 0; i < r.length; i++) r[i] = list.get(i);
        return r;
    }
}

/** 仅用于把已下载的 APK 以 content:// 方式授权给系统安装器读取（避免 file:// 暴露异常）。 */
class ApkProvider extends ContentProvider {

    private File apkFile() {
        return new File(getContext().getCacheDir(), "update.apk");
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws java.io.FileNotFoundException {
        if (!"update.apk".equals(uri.getLastPathSegment())) throw new java.io.FileNotFoundException("not found");
        File f = apkFile();
        if (!f.exists()) throw new java.io.FileNotFoundException("apk missing");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File f = apkFile();
        String[] cols = projection != null ? projection : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor mc = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            String col = cols[i];
            if (OpenableColumns.DISPLAY_NAME.equals(col)) row[i] = "HA-Phone-State-update.apk";
            else if (OpenableColumns.SIZE.equals(col)) row[i] = f.length();
            else row[i] = null;
        }
        mc.addRow(row);
        return mc;
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
