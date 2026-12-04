package com.example.vpnapp;

import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.ServiceCompat;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;

/** Android TUN → tun2socks → Psiphon SOCKS. Service state is confined to the worker. */
public class VpnTunnelService extends VpnService implements PsiphonController.Listener {
    public static final String ACTION_START = "com.example.vpnapp.action.START";
    public static final String ACTION_STOP = "com.example.vpnapp.action.STOP";
    public static final String ACTION_COUNTRY = "com.example.vpnapp.action.COUNTRY";
    public static final String ACTION_RECONNECT = "com.example.vpnapp.action.RECONNECT";
    /** Изменился список приложений мимо VPN: пересоздать VPN-интерфейс, способ не переподключать. */
    public static final String ACTION_APPS = "com.example.vpnapp.action.APPS";


    private static final String TAG = "VpnTunnelService";
    private static final int CONNECT_TIMEOUT_MS = 55_000;
    private static final int MAX_RESTARTS = 3;
    private static final long NETWORK_SETTLE_MS = 300;
    private static final long DATA_PATH_CHECK_MS = 5_000;

    private Prefs prefs;
    private HandlerThread thread;
    private Handler worker;
    private PsiphonController psiphon;
    private KeyWatch keyWatch;
    private ConnectivityManager connectivity;
    private Network underlyingNetwork;
    private ParcelFileDescriptor tun;
    private boolean active;
    private boolean tunnelRunning;
    private boolean verified;
    private int socksPort;
    private int restartCount;
    private boolean dataPathRetried;
    private int generation;

    private final Runnable dataPathCheck = this::verifyDataPath;
    private final Runnable networkChanged = this::checkUnderlyingNetwork;
    private final Runnable restartPsiphon = this::startPsiphon;
    private final ConnectivityManager.NetworkCallback networkCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { scheduleNetworkCheck(); }
                @Override public void onLost(Network network) { scheduleNetworkCheck(); }
            };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        DiagLog.init(this);
        History.init(this);
        thread = new HandlerThread("oda-vpn");
        thread.start();
        worker = new Handler(thread.getLooper());
        psiphon = new PsiphonController(this, worker);
        keyWatch = new KeyWatch(this, worker, this::lockByKey);
        connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity != null) {
            try {
                NetworkRequest physicalNetwork = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build();
                connectivity.registerNetworkCallback(physicalNetwork, networkCallback);
            } catch (RuntimeException e) {
                Log.w(TAG, "default network callback", e);
                connectivity = null;
            }
        }
        VpnNotification.ensureChannel(this);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            worker.post(this::shutdown);
            return START_NOT_STICKY;
        }
        // Foreground нужно объявить сразу, иначе система остановит сервис
        StatusBus.Status status = StatusBus.current();
        int title = status.state == ConnectionState.ON ? R.string.status_on : R.string.status_connecting;
        if (!goForeground(getString(title), status.detail, status.connectedAt)) {
            StatusBus.post(ConnectionState.ERROR, "", getString(R.string.error_foreground), 0, "");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_COUNTRY.equals(action)) {
            worker.post(this::changeCountry);
        } else if (ACTION_RECONNECT.equals(action)) {
            worker.post(this::reconnect);
        } else if (ACTION_APPS.equals(action)) {
            worker.post(this::applyApps);
        } else {
            // ACTION_START или запуск системой («Постоянная VPN»)
            worker.post(this::connect);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onRevoke() {
        worker.post(this::shutdown);
    }

    @Override
    public void onDestroy() {
        if (connectivity != null) connectivity.unregisterNetworkCallback(networkCallback);
        worker.post(() -> {
            if (active) {
                teardown();
                publish(ConnectionState.OFF, "", "");
            }
            keyWatch.close();
        });
        thread.quitSafely();
        super.onDestroy();
    }

    private void connect() {
        if (active || !keyAllows()) return;
        if (!PsiphonController.isAvailable(this)) {
            fail(R.string.error_psiphon_missing);
            return;
        }
        active = true;
        restartCount = 0;
        underlyingNetwork = findUnderlyingNetwork(connectivity);
        if (!replaceInterface()) return;
        startPsiphon();
    }

    private void startPsiphon() {
        worker.removeCallbacks(restartPsiphon);
        if (!active) return;
        if (connectivity != null && underlyingNetwork == null) {
            publish(ConnectionState.CONNECTING, getString(R.string.psiphon_waiting_network), "");
            return;
        }
        psiphon.start(prefs.getCountry(), networkId(this), networkCountry(), CONNECT_TIMEOUT_MS, this);
    }

    private void reconnect() {
        if (!active) {
            connect();
            return;
        }
        restartCount = 0;
        stopDataPath();
        startPsiphon();
    }

    private void changeCountry() {
        if (!active) return;
        publish(ConnectionState.CONNECTING, getString(R.string.detail_switching), "");
        reconnect();
    }

    private void scheduleNetworkCheck() {
        worker.removeCallbacks(networkChanged);
        worker.postDelayed(networkChanged, NETWORK_SETTLE_MS);
    }

    private void checkUnderlyingNetwork() {
        if (!active || connectivity == null) return;
        Network next = findUnderlyingNetwork(connectivity);
        if (Objects.equals(next, underlyingNetwork)) return;
        underlyingNetwork = next;
        worker.removeCallbacks(restartPsiphon);
        restartCount = 0;
        if (next != null && socksPort > 0) {
            generation++;
            psiphon.recheckNetwork();
            if (verified) refreshExitAddress();
            return;
        }
        psiphon.stop();
        stopDataPath();
        startPsiphon();
    }

    @Override
    public void onPsiphonProgress(String text) {
        if (active && !verified) publish(ConnectionState.CONNECTING, text, "");
    }

    @Override
    public void onPsiphonReady(int port, @Nullable String serverRegion) {
        if (!active) return;
        socksPort = port;
        if (startTunnel()) showConnected();
    }

    @Override
    public void onPsiphonTunnel(boolean up) {
        if (!active) return;
        generation++;
        if (up) {
            socksPort = psiphon.socksPort();
            if (startTunnel()) showConnected();
        } else {
            verified = false;
            stopTunnel();
            publish(ConnectionState.CONNECTING, getString(R.string.psiphon_reconnecting), "");
        }
    }

    @Override
    public void onPsiphonError(String reason) {
        if (!active) return;
        DiagLog.add("Psiphon: " + reason);
        boolean recovering = socksPort > 0 || restartCount > 0;
        stopDataPath();
        if (getString(R.string.psiphon_wrong_country).equals(reason)) {
            fail(R.string.psiphon_wrong_country);
        } else if (recovering && restartCount < MAX_RESTARTS) {
            publish(ConnectionState.CONNECTING, getString(R.string.psiphon_reconnecting), "");
            worker.postDelayed(restartPsiphon, 500L << restartCount++);
        } else {
            if (recovering) {
                fail(R.string.error_psiphon_stopped);
            } else {
                teardown();
                publish(ConnectionState.ERROR, "", reason);
                finish();
            }
        }
    }

    private void showConnected() {
        restartCount = 0;
        verified = true;
        publish(ConnectionState.ON, psiphonDetail(null, null), "");
        refreshExitAddress();
    }

    private void refreshExitAddress() {
        int ticket = ++generation;
        int port = socksPort;
        new Thread(() -> {
            try {
                IpChecker.Exit exit = IpChecker.fetchTrace(port);
                worker.post(() -> {
                    if (active && verified && ticket == generation) {
                        publish(ConnectionState.ON, psiphonDetail(exit.ip, exit.country), "");
                    }
                });
            } catch (IOException e) {
                Log.d(TAG, "exit address unavailable", e);
            }
        }, "oda-exit-address").start();
    }

    private void applyApps() {
        if (!active || !replaceInterface()) return;
        if (verified && startTunnel()) {
            publish(ConnectionState.ON, StatusBus.current().detail, "");
        } else if (active && !verified) {
            publish(ConnectionState.CONNECTING, StatusBus.current().detail, "");
        }
    }

    private boolean replaceInterface() {
        try {
            ParcelFileDescriptor next = establishTun();
            stopTunnel();
            closeInterface();
            tun = next;
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "establish VPN interface", e);
            fail(R.string.error_tun);
            return false;
        }
    }

    private boolean startTunnel() {
        try {
            if (tun != null && socksPort > 0 && Tun2Socks.start(this, tun, socksPort)) {
                tunnelRunning = true;
                worker.postDelayed(dataPathCheck, DATA_PATH_CHECK_MS);
                return true;
            }
        } catch (LinkageError | RuntimeException e) {
            Log.e(TAG, "start tun2socks", e);
        }
        fail(R.string.error_tun2socks);
        return false;
    }

    private void verifyDataPath() {
        if (!active || !tunnelRunning) return;
        if (Tun2Socks.isRunning()) {
            dataPathRetried = false;
            worker.postDelayed(dataPathCheck, DATA_PATH_CHECK_MS);
            return;
        }
        DiagLog.add("Psiphon: обработчик TUN остановился");
        stopTunnel();
        if (dataPathRetried) {
            fail(R.string.error_tun2socks);
        } else {
            dataPathRetried = true;
            startTunnel();
        }
    }

    private void stopDataPath() {
        generation++;
        verified = false;
        socksPort = 0;
        dataPathRetried = false;
        stopTunnel();
    }

    private void stopTunnel() {
        worker.removeCallbacks(dataPathCheck);
        if (tunnelRunning) {
            Tun2Socks.stop();
            tunnelRunning = false;
        }
    }

    private String psiphonDetail(@Nullable String ip, @Nullable String cc) {
        String proto = psiphon.protocol();
        StringBuilder sb = new StringBuilder(getString(R.string.mode_psiphon));
        if (proto != null && !proto.isEmpty()) sb.append(" (").append(proto).append(')');
        String code = cc != null ? cc.toUpperCase(Locale.ROOT) : psiphon.serverRegion();
        sb.append(" · ");
        if (ip == null && code != null && !code.isEmpty()) {
            sb.append(Country.label(this, code));
        } else if (ip == null) {
            sb.append(getString(R.string.detail_ip_unknown));
        } else if (code == null || code.isEmpty()) {
            sb.append(getString(R.string.detail_ip_only, ip));
        } else {
            sb.append(getString(R.string.detail_ip, ip, Country.label(this, code)));
        }
        return sb.toString();
    }

    @Nullable
    private String networkCountry() {
        TelephonyManager tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        if (tm == null) return null;
        String cc = tm.getNetworkCountryIso();
        if (cc == null || cc.isEmpty()) cc = tm.getSimCountryIso();
        return cc == null || cc.isEmpty() ? null : cc;
    }

    @Nullable
    static Network findUnderlyingNetwork(@Nullable ConnectivityManager manager) {
        if (manager == null) return null;
        Network current = manager.getActiveNetwork();
        if (current != null && isPhysicalInternet(manager.getNetworkCapabilities(current))) {
            return current;
        }
        Network fallback = null;
        for (Network candidate : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(candidate);
            if (!isPhysicalInternet(caps)) continue;
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return candidate;
            if (fallback == null) fallback = candidate;
        }
        return fallback;
    }

    private static boolean isPhysicalInternet(@Nullable NetworkCapabilities caps) {
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    }

    static String networkId(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return "UNKNOWN";
        try {
            Network n = findUnderlyingNetwork(cm);
            NetworkCapabilities caps = n != null ? cm.getNetworkCapabilities(n) : null;
            if (caps == null) return "UNKNOWN";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "WIFI";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                TelephonyManager tm = context.getSystemService(TelephonyManager.class);
                String op = tm != null ? tm.getNetworkOperator() : null;
                return op != null && !op.isEmpty() ? "MOBILE-" + op : "MOBILE";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "WIRED";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return "VPN";
        } catch (RuntimeException e) {
            Log.w(TAG, "network type: " + e);
        }
        return "UNKNOWN";
    }

    private ParcelFileDescriptor establishTun() throws IOException {
        Builder builder = new Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(Tun2SocksConfig.MTU)
                .addAddress(Tun2SocksConfig.TUN_IPV4, 32)
                .addRoute("0.0.0.0", 0)
                .addAddress(Tun2SocksConfig.TUN_IPV6, 128)
                .addRoute("::", 0)
                .addDnsServer(Tun2SocksConfig.FAKE_DNS)
                .setConfigureIntent(VpnNotification.openApp(this));
        try {
            builder.addDisallowedApplication(getPackageName());
        } catch (PackageManager.NameNotFoundException e) {
            throw new IOException(e);
        }
        for (String name : prefs.getExcludedApps()) {
            if (name.equals(getPackageName())) continue;
            try {
                builder.addDisallowedApplication(name);
            } catch (PackageManager.NameNotFoundException ignored) {
                // The user may have uninstalled the app since selecting it.
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false);
        ParcelFileDescriptor fd = builder.establish();
        if (fd == null) throw new IOException("VPN not prepared");
        return fd;
    }

    private boolean keyAllows() {
        KeyManager keys = KeyManager.get(this);
        KeyManager.Gate g = keys.gate();
        if (g == KeyManager.Gate.NEED_CHECK) {
            // Давно не было связи с сервером ключей — спросить сейчас, пока VPN не поднят (напрямую)
            keys.check(null, "", 0);
            g = keys.gate();
        }
        if (g == KeyManager.Gate.OK) return true;
        String text = keys.lockText(g);
        DiagLog.add("Ключ: подключение запрещено — " + text);
        publish(ConnectionState.ERROR, "", text);
        finish();
        return false;
    }

    private void lockByKey(String message) {
        DiagLog.add("Ключ: VPN отключён — " + message);
        teardown();
        publish(ConnectionState.ERROR, "", message);
        finish();
    }

    private void fail(int messageRes) {
        teardown();
        publish(ConnectionState.ERROR, "", getString(messageRes));
        finish();
    }

    private void shutdown() {
        teardown();
        publish(ConnectionState.OFF, "", "");
        finish();
    }

    private void teardown() {
        active = false;
        keyWatch.stopped();
        worker.removeCallbacks(networkChanged);
        worker.removeCallbacks(restartPsiphon);
        psiphon.stop();
        stopDataPath();
        closeInterface();
    }

    private void closeInterface() {
        if (tun == null) return;
        try {
            tun.close();
        } catch (IOException ignored) {
            // The system can close an interface on revocation.
        }
        tun = null;
    }

    private void finish() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void publish(ConnectionState state, String detail, String error) {
        boolean on = state == ConnectionState.ON;
        StatusBus.post(state, detail, error, on ? socksPort : 0, on ? StatusBus.ENGINE_PSIPHON : "");
        if (on && active) {
            keyWatch.connected(StatusBus.ENGINE_PSIPHON, socksPort);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                prefs.setKillSwitch(isLockdownEnabled() ? 2 : isAlwaysOn() ? 1 : 0);
            }
        }
        if (active) {
            VpnNotification.update(this, getString(on ? R.string.status_on : R.string.status_connecting),
                    detail, StatusBus.current().connectedAt);
        }
        OdaTileService.refresh(this);
    }

    private boolean goForeground(String title, String detail, long connectedAt) {
        Notification n = VpnNotification.build(this, title, detail, connectedAt);
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED : 0;
        try {
            ServiceCompat.startForeground(this, VpnNotification.ID, n, type);
            return true;
        } catch (RuntimeException e) {
            Log.e(TAG, "startForeground", e);
            return false;
        }
    }
}
