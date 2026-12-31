package com.wb.haphonestate;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.Location;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.io.File;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 零常驻/零轮询：只挂 system_server 的全局广播与屏幕状态回调，
 * 仅在屏幕开关、充电变化、电量变化(5%)时拼一条 JSON 经 Cloudflare 隧道上报 HA。
 * 后台单线程合并发送，空闲不持有 WakeLock、不启动服务、不装定时器。
 */
public class HookMain implements IXposedHookLoadPackage {

    private static final String TAG = "HAPhoneState";
    private static final String ENDPOINT = "https://ha.ggrmm.top/api/services/input_text/set_value";
    // 主动查询：HA 通过 adb（或 HOME ASSISTANT APP）发送此广播，模块收到后立即上报一次
    private static final String QUERY_ACTION = "com.wb.haphonestate.QUERY";
    private static final String LOC_ENDPOINT = "https://ha.ggrmm.top/api/webhook/3078956f23808f943323a981ab63889dd5bc705a78768080f57ed80fefcc7e7d";
    // 家庭 HA 长期令牌（仅本机自用；如需更换，改这里重新编译）
    private static final String HA_TOKEN = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJlOGJkNWUwZmEzNmY0OTJlYTE2YzliZWI4OTNhMTE5MiIsImlhdCI6MTc5Mzg5NjQwNSwiZXhwIjoyMTA5MjU2NDA1fQ.IGiu3jVXuRQkLkny4Tl_sP2uTFrIDvkNLij_NooM4P0";

    private final BroadcastReceiver queryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            try {
                refreshSnapshot();
                maybeReport(true);
                // 强制上报后清零节流时间，避免真正的屏幕/充电事件在 1.5s 内被误合并丢弃
                lastReportMs = 0;
                Log.i(TAG, "query report triggered by " + i.getAction());
            } catch (Throwable t) {
                Log.w(TAG, "query event", t);
            }
        }
    };

    // 纯事件驱动：不设心跳定时器、不持有 WakeLock、不启动服务
    private static final int MIN_INTERVAL_MS = 1500;      // 合并突发广播
    private static final int BATTERY_STEP = 5;            // 每 5% 上报一次

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ha-state-scheduler");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private final ExecutorService poster = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ha-state-poster");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private volatile Context sysContext;
    private volatile boolean screenOn = true;
    private volatile boolean charging = false;
    private volatile int battery = -1;
    private volatile double powerW = 0;
    private volatile double currentMa = 0;
    private volatile int voltageMv = 0;
    private volatile int remainingMin = -1;
    private volatile long lastReportMs = 0;
    private static final String QUERY_FILE = "/data/user_de/0/com.android.systemui/shared_prefs/ha_state_query.xml";
    private volatile String lastQueryContent = null;
    private volatile long lastLocPostMs = 0;
    private volatile int lastReportedBattery = -1;
    private volatile Boolean lastReportedScreen = null;
    private volatile Boolean lastReportedCharging = null;
    private volatile Boolean lastReportedWifiHome = null;
    private volatile boolean wifiHome = false;
    private volatile boolean pending = false;
    private final AtomicBoolean queryCheckScheduled = new AtomicBoolean(false);
    private ScheduledFuture<?> reportFuture;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        // 兼容 AOSP(android)、OPPO/一加(system) 的 system_server 以及 SystemUI
        if (!"android".equals(lpparam.packageName) && !"system".equals(lpparam.packageName)
                && !"com.android.systemui".equals(lpparam.packageName)) return;
        Log.i(TAG, "handleLoadPackage pkg=" + lpparam.packageName
                + " process=" + lpparam.processName);

        // SystemUI 作用域：正常 App 进程，LSPosed 注入稳定，且常驻、无需额外唤醒
        if ("com.android.systemui".equals(lpparam.packageName)) {
            try {
                XposedHelpers.findAndHookMethod("com.android.systemui.SystemUIApplication",
                        lpparam.classLoader, "onCreate", new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                init((Context) param.thisObject);
                            }
                        });
            } catch (Throwable t) {
                Log.w(TAG, "hook SystemUIApplication failed", t);
                try {
                    XposedHelpers.findAndHookMethod("android.app.Application",
                            lpparam.classLoader, "onCreate", new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    init((Context) param.thisObject);
                                }
                            });
                } catch (Throwable t2) {
                    Log.e(TAG, "hook Application failed", t2);
                }
            }
            return;
        }

        // 不依赖 systemMain 的调用时机：直接延时从 ActivityThread 取 system context
        try {
            scheduler.schedule(() -> {
                try {
                    Class<?> atClass = Class.forName("android.app.ActivityThread");
                    Object at = atClass.getMethod("currentActivityThread").invoke(null);
                    if (at != null) {
                        Context ctx = (Context) XposedHelpers.callMethod(at, "getSystemContext");
                        if (ctx != null) {
                            Log.i(TAG, "init via currentActivityThread");
                            init(ctx);
                            return;
                        }
                    }
                    Log.w(TAG, "currentActivityThread context unavailable");
                } catch (Throwable t) {
                    Log.w(TAG, "init via currentActivityThread failed", t);
                }
            }, 2000, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "schedule init failed", t);
        }

        XposedHelpers.findAndHookMethod(
                "android.app.ActivityThread", lpparam.classLoader,
                "systemMain",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (sysContext != null) return;
                        try {
                            final Object at = param.getResult();
                            if (at == null) return;
                            final Context ctx = (Context) XposedHelpers.callMethod(at, "getSystemContext");
                            if (ctx == null) {
                                Log.w(TAG, "system context unavailable");
                                return;
                            }
                            scheduler.schedule(() -> init(ctx), 2000, TimeUnit.MILLISECONDS);
                        } catch (Throwable t) {
                            Log.e(TAG, "init failed", t);
                        }
                    }
                });
    }

    private void init(Context ctx) {
        if (sysContext != null) return;
        sysContext = ctx;
        screenOn = isScreenOn(ctx);

        IntentFilter batteryFilter = new IntentFilter();
        batteryFilter.addAction(Intent.ACTION_BATTERY_CHANGED);
        batteryFilter.addAction(Intent.ACTION_POWER_CONNECTED);
        batteryFilter.addAction(Intent.ACTION_POWER_DISCONNECTED);

        ctx.registerReceiver(new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                try {
                    onBatteryEvent(i);
                } catch (Throwable t) {
                    Log.w(TAG, "battery event", t);
                }
            }
        }, batteryFilter);

        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_USER_PRESENT);
        ctx.registerReceiver(new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                try {
                    String a = i.getAction();
                    if (Intent.ACTION_SCREEN_ON.equals(a) || Intent.ACTION_USER_PRESENT.equals(a)) {
                        screenOn = true;
                    } else if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                        screenOn = false;
                    }
                    scheduleReport(false);
                } catch (Throwable t) {
                    Log.w(TAG, "screen event", t);
                }
            }
        }, screenFilter);

        IntentFilter connFilter = new IntentFilter();
        connFilter.addAction("android.net.conn.CONNECTIVITY_CHANGE");
        ctx.registerReceiver(new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                try {
                    wifiHome = isWifiHome();
                    scheduleReport(false);
                } catch (Throwable t) {
                    Log.w(TAG, "connectivity event", t);
                }
            }
        }, connFilter);

        // 主动查询（广播通道）：HA 发来 broadcast "com.wb.haphonestate.QUERY" 时，
        // 立即读一次当前状态并强制上报，不依赖屏幕/电量事件。
        try {
            registerReceiverCompat(ctx, queryReceiver, new IntentFilter(QUERY_ACTION));
        } catch (Throwable t) {
            Log.w(TAG, "query receiver setup failed", t);
        }

        // 主动查询（文件通道）：HA 侧 adb 把 SystemUI 私有 prefs 目录下的小文件
        // ha_state_query.xml 的属主改为 SystemUI uid 并写入新内容；这里在每次系统广播时
        // （屏幕/充电/电量变化）顺带检查一次，命中就立即上报。不额外轮询、不常驻服务。
        try {
            File qf = new File(QUERY_FILE);
            if (qf.exists()) {
                String c = readQueryFile(qf);
                if (c != null) lastQueryContent = c;
            }
        } catch (Throwable ignore) {
        }

        // 启动时取一次系统 sticky 广播快照，之后完全事件驱动
        refreshSnapshot();
        maybeReport(true);
        Log.i(TAG, "initialized, screenOn=" + screenOn);
    }

    /** Android 13+ 必须带 RECEIVER_EXPORTED 才能接收其他应用（HA/ADB shell）发的广播；Android 14 起不带会抛异常。 */
    private static void registerReceiverCompat(Context ctx, BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            ctx.registerReceiver(receiver, filter);
        }
    }

    private void onBatteryEvent(Intent intent) {
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) battery = Math.round(level * 100f / scale);
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL
                || Intent.ACTION_POWER_CONNECTED.equals(intent.getAction());
        if (Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction())) charging = false;
        readChargingDetails(intent);
        scheduleReport(false);
        scheduleQueryCheck();
    }

    /**
     * 文件通道的触发时机：onBatteryEvent / 屏幕 / 网络回调里调用，延迟 ~2.5s 再读文件，
     * 这样 HA/ADB 侧「先 touch 文件再发 enable 广播」顺序下也能读到最新 mtime。
     */
    private void scheduleQueryCheck() {
        if (queryCheckScheduled.compareAndSet(false, true)) {
            scheduler.schedule(() -> {
                queryCheckScheduled.set(false);
                checkQueryFile();
            }, 2500, TimeUnit.MILLISECONDS);
        }
    }

    private static String readQueryFile(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[64];
            int n = in.read(buf);
            if (n <= 0) return null;
            return new String(buf, 0, n, StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignore) { }
        }
    }

    /** 文件通道主动查询：检测到查询文件内容变化后强制上报一次并写回 ack。 */
    private void checkQueryFile() {
        try {
            File qf = new File(QUERY_FILE);
            if (!qf.exists()) return;
            String c = readQueryFile(qf);
            if (c == null || c.isEmpty()) return;
            if (c.equals(lastQueryContent)) return;
            lastQueryContent = c;
            refreshSnapshot();
            maybeReport(true);
            lastReportMs = 0;
            appendQueryAck(qf);
            Log.i(TAG, "query report triggered by file content=" + c);
        } catch (Throwable t) {
            Log.w(TAG, "query file check failed", t);
        }
    }

    private static void appendQueryAck(File qf) {
        java.io.FileOutputStream out = null;
        try {
            out = new java.io.FileOutputStream(qf, true);
            out.write((" ack:" + (System.currentTimeMillis() / 1000L)).getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignore) {
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignore) { }
        }
    }

    /** 读取充电功率与剩余充满时间：只用系统 BatteryManager 属性，无轮询、无 WakeLock。 */
    private void readChargingDetails(Intent intent) {
        Context ctx = sysContext;
        if (ctx == null) return;
        if (!charging) {
            powerW = 0;
            currentMa = 0;
            voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
            remainingMin = -1;
            return;
        }
        voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
        long currentUa = 0;
        long avgCurrentUa = 0;
        long chargeCounterUah = 0;
        if (bm != null) {
            currentUa = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            avgCurrentUa = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
            chargeCounterUah = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
        }
        if (voltageMv <= 0) voltageMv = 4000;
        Log.i(TAG, "battery detail raw=" + currentUa + " avg=" + avgCurrentUa + " cc=" + chargeCounterUah + " bat=" + battery + " status=" + status + " v=" + voltageMv);
        // 单位兼容：Android 文档写 BATTERY_PROPERTY_CURRENT_NOW 是 μA，但部分 ColorOS/一加/OPPO
        // 机型（实测 OPPO Pad OPD2101）直接返回 mA 数值（几百），按 μA 换算会缩小 1000 倍变成 0~1mA。
        double absRaw = Math.abs((double) currentUa);
        double maNow = absRaw < 20000d ? absRaw : absRaw / 1000d;
        double maAvg = 0;
        if (avgCurrentUa != Long.MIN_VALUE && avgCurrentUa != 0) {
            double a = Math.abs((double) avgCurrentUa);
            maAvg = a < 20000d ? a : a / 1000d;
        }
        currentMa = Math.round(maNow);
        powerW = Math.round((voltageMv / 1000d) * (maNow / 1000d) * 10d) / 10d;
        if (battery >= 100 || status == BatteryManager.BATTERY_STATUS_FULL) {
            remainingMin = 0;
            return;
        }
        // 优先用平板/内核自带的充满时间（bms/time_to_full_now，单位秒）。
        // OPPO Pad 的 sysfs 是 vendor_sysfs_battery_supply + SELinux enforcing，
        // SystemUI 进程可能读不到；读不到就记日志并回退到下面的电流估算。
        int sysTtfSec = readSysTimeToFullSec();
        Log.i(TAG, "sys ttf sec=" + sysTtfSec);
        if (sysTtfSec >= 30 && sysTtfSec <= 86400 * 6) {
            remainingMin = (int) Math.min(600, Math.max(1, Math.round(sysTtfSec / 60d)));
            return;
        }
        // 刚插上还没真正充起来（电流 < 20mA），系统给不出可信估算：
        // 报 -1「未估算」，不要报 0（否则下游模板会误判为「接近充满」）。
        if (maNow < 20d) {
            remainingMin = -1;
            return;
        }
        // 剩余时间只用系统自带的平均电流/电量计数推算，无额外采样或估算开销
        double maEst = maAvg >= 20d ? maAvg : maNow;
        // 由 charge_counter 反推电池总容量，缺省按一加13 6000mAh
        double capacityUah = 6000000d;
        if (chargeCounterUah > 0 && battery >= 15) {
            double est = chargeCounterUah * 100d / battery;
            if (est > 2000000d && est < 12000000d) capacityUah = est;
        }
        double minutes = (capacityUah * (100d - battery) / 100d) / (maEst * 1000d) * 60d;
        remainingMin = (int) Math.min(600, Math.max(0, Math.round(minutes)));
    }

    /** 读取内核/厂商电量计的充满剩余秒数（bms/time_to_full_now 等），读不到返回 -1。 */
    private static int readSysTimeToFullSec() {
        String[] paths = {
            "/sys/class/power_supply/bms/time_to_full_now",
            "/sys/class/power_supply/bms/time_to_full_avg",
            "/sys/class/power_supply/battery/time_to_full_now"
        };
        for (String p : paths) {
            java.io.FileInputStream in = null;
            try {
                in = new java.io.FileInputStream(p);
                byte[] buf = new byte[32];
                int n = in.read(buf);
                if (n <= 0) continue;
                String s = new String(buf, 0, n).trim();
                int v = Integer.parseInt(s);
                if (v > 0) return v;
            } catch (Throwable t) {
                Log.i(TAG, "sys ttf read fail " + p + " : " + t);
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignore) { }
            }
        }
        return -1;
    }

    private static boolean isScreenOn(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return true;
        if (Build.VERSION.SDK_INT >= 20) return pm.isInteractive();
        return pm.isScreenOn();
    }

    /** 是否连着家里 WiFi：wlan 网卡拿到家庭网段(192.168.0.x)的内网 IP 即视为在家。零权限、不轮询。 */
    private static boolean isWifiHome() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName();
                if (!name.startsWith("wlan")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    String ip = a == null ? null : a.getHostAddress();
                    if (ip != null && ip.startsWith("192.168.0.")) return true;
                }
            }
        } catch (Throwable ignore) { }
        return false;
    }

    private void refreshSnapshot() {
        Context ctx = sysContext;
        if (ctx == null) return;
        screenOn = isScreenOn(ctx);
        wifiHome = isWifiHome();
        Intent bat = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (bat != null) {
            int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level >= 0 && scale > 0) battery = Math.round(level * 100f / scale);
            int status = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            readChargingDetails(bat);
        }
    }

    private volatile double lastReportedPowerW = -1;

    private void scheduleReport(boolean force) {
        boolean changed = !Boolean.valueOf(screenOn).equals(lastReportedScreen)
                || !Boolean.valueOf(charging).equals(lastReportedCharging)
                || !Boolean.valueOf(wifiHome).equals(lastReportedWifiHome)
                || (charging && Math.abs(powerW - lastReportedPowerW) >= 2)
                || (battery >= 0 && Math.abs(battery - lastReportedBattery) >= BATTERY_STEP);
        if (!force && !changed) {
            pending = false;
            return;
        }
        pending = true;
        // 电量变化用较长合并窗口，屏幕开关立即发送
        long delay = (!Boolean.valueOf(screenOn).equals(lastReportedScreen)
                || !Boolean.valueOf(charging).equals(lastReportedCharging)) ? 150 : MIN_INTERVAL_MS;
        if (reportFuture != null) reportFuture.cancel(false);
        reportFuture = scheduler.schedule(reportTask, delay, TimeUnit.MILLISECONDS);
    }

    private final Runnable reportTask = new Runnable() {
        @Override
        public void run() {
            if (!pending) return;
            try {
                refreshSnapshot();
                maybeReport(false);
            } catch (Throwable t) {
                Log.w(TAG, "report", t);
            }
        }
    };

    private void maybeReport(boolean force) {
        long now = System.currentTimeMillis();
        boolean changed = !Boolean.valueOf(screenOn).equals(lastReportedScreen)
                || !Boolean.valueOf(charging).equals(lastReportedCharging)
                || !Boolean.valueOf(wifiHome).equals(lastReportedWifiHome)
                || (charging && Math.abs(powerW - lastReportedPowerW) >= 2)
                || (battery >= 0 && Math.abs(battery - lastReportedBattery) >= BATTERY_STEP);
        if (!force && !changed) return;
        if (!force && now - lastReportMs < MIN_INTERVAL_MS) return;

        pending = false;
        lastReportMs = now;
        lastReportedScreen = screenOn;
        lastReportedCharging = charging;
        lastReportedWifiHome = wifiHome;
        lastReportedPowerW = powerW;
        if (battery >= 0) lastReportedBattery = battery;

        String value = "{\"screen\":\"" + (screenOn ? "on" : "off")
                + "\",\"charging\":" + charging
                + ",\"wifi_home\":" + wifiHome
                + ",\"battery\":" + battery
                + ",\"power_w\":" + powerW
                + ",\"current_ma\":" + currentMa
                + ",\"voltage_mv\":" + voltageMv
                + ",\"remaining_min\":" + remainingMin
                + ",\"ts\":" + (now / 1000) + "}";
        String escaped = value.replace("\\", "\\\\").replace("\"", "\\\"");
        String body = "{\"entity_id\":\"input_text.phone_state_debug\",\"value\":\"" + escaped + "\"}";
        post(body);
        if (now - lastLocPostMs >= 60000) {
            lastLocPostMs = now;
            postLastKnownLocation();
        }
    }

    /** 零耗电补位：仅读系统最近一次定位缓存，同步给 HA mobile_app 定位实体（不主动请求 GPS）。 */
    private void postLastKnownLocation() {
        Context ctx = sysContext;
        if (ctx == null) return;
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            Location best = null;
            String[] providers = { LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused" };
            for (String p : providers) {
                Location l;
                try { l = lm.getLastKnownLocation(p); } catch (Throwable ignore) { continue; }
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            if (best == null) return;
            double lat = best.getLatitude();
            double lon = best.getLongitude();
            if (lat < -90 || lat > 90 || lon < -180 || lon > 180 || (lat == 0 && lon == 0)) return;
            float acc = best.hasAccuracy() ? Math.max(5f, best.getAccuracy()) : 50f;
            String body = "{\"type\":\"update_location\",\"data\":{\"gps\":[" + lat + "," + lon
                    + "],\"gps_accuracy\":" + Math.round(acc) + ",\"battery\":" + Math.max(0, battery) + "}}";
            postTo(LOC_ENDPOINT, body);
        } catch (Throwable t) {
            Log.w(TAG, "location post", t);
        }
    }

    private void post(final String body) {
        postTo(ENDPOINT, body);
    }

    private void postTo(final String urlStr, final String body) {
        poster.execute(() -> {

            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer " + HA_TOKEN);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 15; PJZ110) AppleWebKit/537.36 "
                                + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
                int code = conn.getResponseCode();
                if (code >= 300) Log.w(TAG, "HTTP " + code);
            } catch (Throwable t) {
                Log.w(TAG, "post failed", t);
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }
}
