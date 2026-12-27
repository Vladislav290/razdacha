package io.github.razdacha.shell;

import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The part that really switches the hotspot. It is not run inside the app but as a short separate process with the rights
 * of the shell, started through Shizuku:  app_process / io.github.razdacha.shell.Hand on|off|state|join|data
 * It answers with one line of JSON after {@link #MARK} and ends. The hotspot itself belongs to the system and stays.
 */
@SuppressLint({"PrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "NewApi"})
public final class Hand {
    public static final String MARK = "#RZ ";
    private static final String SHELL = "com.android.shell";
    private static final int WIFI = 0;
    private static final Executor NOW = Runnable::run;

    public static void main(String[] args) {
        JSONObject out = new JSONObject();
        try {
            if (Process.myUid() == 0) toShell();
            Looper.prepareMainLooper();
            String what = args.length > 0 ? args[0] : "state";
            switch (what) {
                case "on": on(out); break;
                case "off": off(out); break;
                case "join": join(out, args[1], args.length > 2 ? args[2] : "", args.length > 3 ? args[3] : "wpa2"); break;
                case "data": out.put("ok", run("svc", "data", "1".equals(args[1]) ? "enable" : "disable").code == 0); break;
                default: out.put("ok", true);
            }
            if (!what.equals("join") && !what.equals("data")) { state(out); config(out); }
        } catch (Throwable e) {
            try { out.put("ok", false).put("err", "crash").put("why", deepest(e)); } catch (Exception ignored) { }
        }
        System.out.println(MARK + out);
        System.out.flush();
        Runtime.getRuntime().halt(0); // Binder threads would keep the process alive
    }

    /** A Shizuku started by root runs as root; the tethering service wants a caller whose name fits its number. */
    private static void toShell() {
        try {
            Class<?> os = Class.forName("android.system.Os");
            os.getMethod("setgid", int.class).invoke(null, 2000);
            os.getMethod("setuid", int.class).invoke(null, 2000);
        } catch (Throwable ignored) { }
    }

    private static String deepest(Throwable e) {
        while (e.getCause() != null) e = e.getCause();
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    // ---- hotspot ---------------------------------------------------------------------------------------------------

    private static void on(JSONObject out) throws Exception {
        if (watch(700, true).wifi) { out.put("ok", true); return; }
        Object m = tethering();
        Class<?> req = Class.forName("android.net.TetheringManager$TetheringRequest");
        Class<?> build = Class.forName("android.net.TetheringManager$TetheringRequest$Builder");
        Class<?> back = Class.forName("android.net.TetheringManager$StartTetheringCallback");
        Object b = build.getConstructor(int.class).newInstance(WIFI);
        // Nobody stands at that phone to answer a question of the mobile operator, so none is shown
        try { build.getMethod("setShouldShowEntitlementUi", boolean.class).invoke(b, false); } catch (NoSuchMethodException ignored) { }
        CountDownLatch done = new CountDownLatch(1);
        int[] error = {-1};
        Object cb = Proxy.newProxyInstance(Hand.class.getClassLoader(), new Class<?>[]{back}, (p, method, a) -> {
            if (method.getName().equals("onTetheringStarted")) { error[0] = 0; done.countDown(); }
            else if (method.getName().equals("onTetheringFailed")) { error[0] = a != null && a.length > 0 ? (Integer) a[0] : 5; done.countDown(); }
            return plain(p, method, a);
        });
        m.getClass().getMethod("startTethering", req, Executor.class, back).invoke(m, build.getMethod("build").invoke(b), NOW, cb);
        done.await(12, TimeUnit.SECONDS);
        // The callback may come before the access point is up, or not at all: only the network interface itself counts
        boolean up = watch(error[0] > 0 ? 1500 : 9000, true).wifi;
        out.put("ok", up);
        if (!up) out.put("err", error[0] == 14 || error[0] == 11 || error[0] == 13 ? "carrier" : "refused").put("code", error[0]);
    }

    private static void off(JSONObject out) throws Exception {
        Object m = tethering();
        for (int i = 0; i < 3; i++) {
            m.getClass().getMethod("stopTethering", int.class).invoke(m, WIFI);
            if (gone(4000)) { out.put("ok", true); return; }
        }
        out.put("ok", false).put("err", "refused");
    }

    private static boolean gone(long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (!watch(400, false).wifi) return true; Thread.sleep(250); }
        return false;
    }

    private static final class Seen { volatile boolean wifi, told; volatile int clients = -1; volatile Object upstream; }

    /** Listens to the tethering service for at most [ms]; with [wantOn] it returns as soon as the hotspot is seen. */
    private static Seen watch(long ms, boolean wantOn) throws Exception {
        Object m = tethering();
        Class<?> type = Class.forName("android.net.TetheringManager$TetheringEventCallback");
        Seen s = new Seen();
        Object lock = new Object();
        Object cb = Proxy.newProxyInstance(Hand.class.getClassLoader(), new Class<?>[]{type}, (p, method, a) -> {
            synchronized (lock) {
                switch (method.getName()) {
                    case "onTetheredInterfacesChanged": s.wifi = hasWifi((Collection<?>) a[0]); s.told = true; break;
                    case "onClientsChanged": s.clients = wifiClients((Collection<?>) a[0]); break;
                    case "onUpstreamChanged": s.upstream = a[0]; break;
                    default: return plain(p, method, a);
                }
                lock.notifyAll();
            }
            return null;
        });
        m.getClass().getMethod("registerTetheringEventCallback", Executor.class, type).invoke(m, NOW, cb);
        long end = System.currentTimeMillis() + ms;
        try {
            synchronized (lock) {
                while (true) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0 || (wantOn ? s.wifi : s.told)) break;
                    lock.wait(left);
                }
                if (s.wifi) lock.wait(150); // clients and upstream follow in the same breath
            }
        } finally {
            try { m.getClass().getMethod("unregisterTetheringEventCallback", type).invoke(m, cb); } catch (Exception ignored) { }
        }
        return s;
    }

    /** Either names (older) or TetheringInterface objects, which also know their kind. */
    private static boolean hasWifi(Collection<?> all) {
        for (Object o : all) {
            if (o instanceof String) { if (((String) o).matches("(wlan|softap|ap|swlan|ap_br_).*")) return true; continue; }
            try { if ((Integer) o.getClass().getMethod("getType").invoke(o) == WIFI) return true; } catch (Exception ignored) { }
        }
        return false;
    }

    private static int wifiClients(Collection<?> all) {
        int n = 0;
        for (Object o : all) try { if ((Integer) o.getClass().getMethod("getTetheringType").invoke(o) == WIFI) n++; } catch (Exception ignored) { }
        return n;
    }

    private static void state(JSONObject out) throws Exception {
        Seen s = watch(1500, false);
        out.put("on", s.wifi).put("clients", s.clients).put("up", s.upstream != null);
    }

    /** Name and password of the hotspot as they are set in the phone. Nothing is changed. */
    private static void config(JSONObject out) {
        try {
            Object wifi = service("wifi", "android.net.wifi.IWifiManager");
            Object conf = wifi.getClass().getMethod("getSoftApConfiguration").invoke(wifi);
            Class<?> t = conf.getClass();
            String name = null;
            try { Object w = t.getMethod("getWifiSsid").invoke(conf); if (w != null) name = unquote(w.toString()); } catch (NoSuchMethodException ignored) { }
            if (name == null || name.isEmpty()) name = (String) t.getMethod("getSsid").invoke(conf);
            out.put("ssid", name).put("pass", t.getMethod("getPassphrase").invoke(conf)).put("sec", t.getMethod("getSecurityType").invoke(conf));
        } catch (Throwable e) {
            try { out.put("confErr", deepest(e)); } catch (Exception ignored) { }
        }
    }

    /** WifiSsid prints itself as "name" for text and as bare hex digits for anything else. */
    private static String unquote(String s) { return s.length() > 1 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : null; }

    // ---- the other side: joining that network ------------------------------------------------------------------------

    private static void join(JSONObject out, String ssid, String pass, String sec) throws Exception {
        run("cmd", "wifi", "set-wifi-enabled", "enabled");
        Ran r = pass.isEmpty() ? run("cmd", "wifi", "connect-network", ssid, "open") : run("cmd", "wifi", "connect-network", ssid, sec, pass);
        long end = System.currentTimeMillis() + 20_000;
        boolean in = false;
        while (!in && System.currentTimeMillis() < end) {
            Thread.sleep(700);
            in = run("cmd", "wifi", "status").text.contains("Wifi is connected to \"" + ssid + "\"");
        }
        out.put("ok", in);
        if (!in) out.put("err", "join").put("why", r.text.length() > 200 ? r.text.substring(0, 200) : r.text);
    }

    private static final class Ran { int code; String text; }

    /** Arguments go to the program one by one and are never put together into a line for a shell. */
    private static Ran run(String... cmd) throws Exception {
        java.lang.Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        InputStream in = p.getInputStream();
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        Ran r = new Ran();
        r.code = p.waitFor();
        r.text = new String(b.toByteArray(), StandardCharsets.UTF_8).trim();
        return r;
    }

    // ---- reaching the system -----------------------------------------------------------------------------------------

    private static Object plain(Object proxy, Method m, Object[] a) {
        switch (m.getName()) {
            case "hashCode": return System.identityHashCode(proxy);
            case "equals": return proxy == a[0];
            case "toString": return "Hand";
            default: return null;
        }
    }

    private static IBinder binder(String name) throws Exception {
        return (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
    }

    private static Object service(String name, String type) throws Exception {
        return Class.forName(type + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder(name));
    }

    private static Object manager;

    private static Object tethering() throws Exception {
        if (manager != null) return manager;
        IBinder b = binder("tethering");
        if (b == null) throw new IllegalStateException("no tethering service");
        Constructor<?> make = Class.forName("android.net.TetheringManager").getDeclaredConstructor(Context.class, Supplier.class);
        make.setAccessible(true);
        return manager = make.newInstance(new ShellContext(system()), (Supplier<IBinder>) () -> b);
    }

    /** A context without an app: the same way the well-known screen mirroring tools make theirs. */
    private static Context system() throws Exception {
        Class<?> type = Class.forName("android.app.ActivityThread");
        Constructor<?> make = type.getDeclaredConstructor();
        make.setAccessible(true);
        Object thread = make.newInstance();
        Field cur = type.getDeclaredField("sCurrentActivityThread");
        cur.setAccessible(true);
        cur.set(null, thread);
        try { Field sys = type.getDeclaredField("mSystemThread"); sys.setAccessible(true); sys.setBoolean(thread, true); } catch (NoSuchFieldException ignored) { }
        return (Context) type.getDeclaredMethod("getSystemContext").invoke(thread);
    }

    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return SHELL; }
        @Override public String getOpPackageName() { return SHELL; }
        @Override public String getAttributionTag() { return null; }
        @Override public Context getApplicationContext() { return this; }
        @Override public AttributionSource getAttributionSource() {
            return Build.VERSION.SDK_INT >= 31 ? new AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build() : null;
        }
    }

    private Hand() { }
}
