// SPDX-FileCopyrightText: 2025-2026 Lasse Heitgres
// SPDX-License-Identifier: GPL-3.0-or-later
// Additional terms: see NOTICE

package dev.fio.livi;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@SuppressLint("MissingPermission")
final class LiviHotspot {
    private static final String TAG = "livi";
    private static final String PREFIX = "DIRECT-";
    static final int DONE = -1;
    static final int TRIES = 5;
    private static final long CALL_WAIT_S = 10;
    static final long GROUP_WAIT_MS = 10_000;
    private static final long POLL_MS = 250;

    static final String[] PERMISSIONS = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ? new String[] {Manifest.permission.NEARBY_WIFI_DEVICES}
            : new String[] {Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION};

    static WifiP2pManager manager;
    static WifiP2pManager.Channel channel;
    private static volatile String[] granted;
    private static volatile WifiManager.LocalOnlyHotspotReservation localOnlyReservation;

    private LiviHotspot() {}

    private static native void stopped();

    static synchronized String[] start(Activity activity, String name, String passphrase, int frequency) {
        if (granted != null) {
            return granted;
        }
        try {
            if (!LiviVpn.awaited(() -> permitted(activity))) {
                Log.w(TAG, "[ap] no permission for nearby Wi-Fi devices");
                return null;
            }
            WifiManager wifi = activity.getSystemService(WifiManager.class);
            if (wifi == null) {
                Log.w(TAG, "[ap] this device has no Wi-Fi");
                return null;
            }
            if (!enabled(activity, wifi)) {
                Log.w(TAG, "[ap] Wi-Fi stayed off");
                return null;
            }
            String[] p2p;
            try {
                p2p = startP2p(activity, name, passphrase, frequency);
            } catch (Exception e) {
                Log.w(TAG, "[ap] Wi-Fi Direct: " + e);
                p2p = null;
            }
            if (p2p != null) {
                return p2p;
            }
            if (manager != null && channel != null) {
                try {
                    call(done -> manager.removeGroup(channel, done));
                } catch (Exception e) {
                    Log.w(TAG, "[ap] removing the failed Wi-Fi Direct group: " + e);
                }
            }
            return startLocalOnly(activity, wifi);
        } catch (Exception e) {
            Log.w(TAG, "[ap] " + e);
            return null;
        }
    }

    private static String[] startP2p(Activity activity, String name, String passphrase, int frequency)
            throws Exception {
        if (manager == null) {
            manager = activity.getSystemService(WifiP2pManager.class);
            if (manager == null) {
                Log.w(TAG, "[ap] this device has no Wi-Fi Direct");
                return null;
            }
            HandlerThread thread = new HandlerThread("livi-p2p");
            thread.start();
            channel = manager.initialize(activity, thread.getLooper(), LiviHotspot::gone);
            if (channel == null) {
                Log.w(TAG, "[ap] this device has no Wi-Fi Direct channel");
                manager = null;
                return null;
            }
            watch(activity);
        }
        call(done -> manager.removeGroup(channel, done));
        String network = PREFIX + name;
        int refused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? LiviHotspotApi29.create(network, passphrase, frequency)
                : createLegacy();
        if (refused != DONE) {
            Log.w(TAG, "[ap] " + network + " refused with reason " + refused);
            return null;
        }
        WifiP2pGroup group = formed();
        if (group == null) {
            Log.w(TAG, "[ap] " + network + " did not come up");
            return null;
        }
        String iface = group.getInterface();
        String ssid = group.getNetworkName();
        String key = group.getPassphrase();
        if (iface == null || ssid == null || key == null || key.isEmpty()) {
            Log.w(TAG, "[ap] " + network + " has no usable credentials");
            return null;
        }
        int actual = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? LiviHotspotApi29.frequency(group)
                : 0;
        if (actual <= 0) {
            actual = 2412;
        }
        if (!addressed(iface)) {
            Log.w(TAG, "[ap] " + ssid + " is up, but " + iface + " has no address");
            return null;
        }
        Log.i(TAG, "[ap] " + ssid + " is up on " + iface + " at " + actual + " MHz");
        granted = new String[] {iface, ssid, key, Integer.toString(actual)};
        return granted;
    }

    private static int createLegacy() throws Exception {
        int refused = DONE;
        for (int i = 0; i < TRIES; i++) {
            refused = call(done -> manager.createGroup(channel, done));
            if (refused != WifiP2pManager.BUSY) {
                return refused;
            }
            Thread.sleep(GROUP_WAIT_MS / TRIES);
        }
        return refused;
    }

    private static String[] startLocalOnly(Activity activity, WifiManager wifi) throws Exception {
        if (localOnlyReservation != null) {
            localOnlyReservation.close();
            localOnlyReservation = null;
        }
        CompletableFuture<WifiManager.LocalOnlyHotspotReservation> started = new CompletableFuture<>();
        WifiManager.LocalOnlyHotspotCallback callback = new WifiManager.LocalOnlyHotspotCallback() {
            @Override
            public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                started.complete(reservation);
            }

            @Override
            public void onFailed(int reason) {
                started.completeExceptionally(new IOException("LocalOnlyHotspot failed with reason " + reason));
            }

            @Override
            public void onStopped() {
                localOnlyStopped();
            }
        };
        activity.runOnUiThread(() -> {
            try {
                wifi.startLocalOnlyHotspot(callback, new Handler(Looper.getMainLooper()));
            } catch (RuntimeException e) {
                started.completeExceptionally(e);
            }
        });
        WifiManager.LocalOnlyHotspotReservation reservation = started.get(CALL_WAIT_S, TimeUnit.SECONDS);
        if (reservation == null) {
            return null;
        }
        WifiConfiguration config = reservation.getWifiConfiguration();
        String ssid = config == null ? null : unquote(config.SSID);
        String key = config == null ? null : unquote(config.preSharedKey);
        String iface = localOnlyInterface();
        if (ssid == null || key == null || key.isEmpty() || iface == null || !addressed(iface)) {
            reservation.close();
            Log.w(TAG, "[ap] LocalOnlyHotspot has no usable credentials or interface");
            return null;
        }
        localOnlyReservation = reservation;
        granted = new String[] {iface, ssid, key, "2412"};
        Log.i(TAG, "[ap] LocalOnlyHotspot " + ssid + " is up on " + iface);
        return granted;
    }

    private static String localOnlyInterface() throws InterruptedException {
        long deadline = System.currentTimeMillis() + GROUP_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            String name = findLocalOnlyInterface();
            if (name != null) {
                return name;
            }
            Thread.sleep(POLL_MS);
        }
        return null;
    }

    private static String findLocalOnlyInterface() {
        String[] preferred = {"ap0", "swlan0", "wlan1", "wlan2", "wlan0"};
        for (String name : preferred) {
            try {
                NetworkInterface net = NetworkInterface.getByName(name);
                if (net != null && net.isUp() && hasIpv4(net)) {
                    return name;
                }
            } catch (SocketException e) {
                Log.w(TAG, "[ap] " + e);
            }
        }
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface net = all.nextElement();
                if (net.isUp() && !net.isLoopback() && hasIpv4(net)) {
                    return net.getName();
                }
            }
        } catch (SocketException e) {
            Log.w(TAG, "[ap] " + e);
        }
        return null;
    }

    private static boolean hasIpv4(NetworkInterface net) {
        Enumeration<InetAddress> addresses = net.getInetAddresses();
        while (addresses.hasMoreElements()) {
            if (addresses.nextElement() instanceof Inet4Address) {
                return true;
            }
        }
        return false;
    }

    private static String unquote(String value) {
        if (value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static void gone() {
        // A Wi-Fi Direct group change must not tear down a local-only hotspot that took over.
        if (localOnlyReservation != null) {
            return;
        }
        String[] was = granted;
        if (was == null) {
            return;
        }
        granted = null;
        Log.w(TAG, "[ap] " + was[1] + " stopped");
        stopped();
    }

    private static void localOnlyStopped() {
        WifiManager.LocalOnlyHotspotReservation reservation = localOnlyReservation;
        localOnlyReservation = null;
        String[] was = granted;
        granted = null;
        if (reservation != null) {
            reservation.close();
        }
        if (was != null) {
            Log.w(TAG, "[ap] " + was[1] + " stopped");
        }
        stopped();
    }

    private static void watch(Activity activity) {
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                WifiP2pInfo info = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ? intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo.class)
                        : intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO);
                if (info != null && !info.groupFormed) {
                    manager.requestGroupInfo(channel, group -> {
                        if (group == null) {
                            gone();
                        }
                    });
                }
            }
        };
        IntentFilter filter = new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(receiver, filter);
        }
    }

    static int call(Consumer<WifiP2pManager.ActionListener> action) throws Exception {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        action.accept(new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                result.complete(DONE);
            }

            @Override
            public void onFailure(int reason) {
                result.complete(reason);
            }
        });
        return result.get(CALL_WAIT_S, TimeUnit.SECONDS);
    }

    private static WifiP2pGroup formed() throws Exception {
        long deadline = System.currentTimeMillis() + GROUP_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            CompletableFuture<WifiP2pGroup> info = new CompletableFuture<>();
            manager.requestGroupInfo(channel, info::complete);
            WifiP2pGroup group = info.get(CALL_WAIT_S, TimeUnit.SECONDS);
            if (group != null && group.isGroupOwner() && group.getInterface() != null) {
                return group;
            }
            Thread.sleep(POLL_MS);
        }
        return null;
    }

    private static boolean addressed(String iface) throws InterruptedException {
        if (iface == null || iface.isEmpty()) {
            return false;
        }
        long deadline = System.currentTimeMillis() + GROUP_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            try {
                NetworkInterface net = NetworkInterface.getByName(iface);
                if (net != null && net.getInetAddresses().hasMoreElements()) {
                    return true;
                }
            } catch (SocketException e) {
                Log.w(TAG, "[ap] " + e);
            }
            Thread.sleep(POLL_MS);
        }
        return false;
    }

    private static boolean enabled(Activity activity, WifiManager wifi) throws InterruptedException {
        if (wifi.isWifiEnabled()) {
            return true;
        }
        activity.runOnUiThread(
                () -> activity.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        return LiviVpn.awaited(wifi::isWifiEnabled);
    }

    private static boolean permitted(Activity activity) {
        for (String permission : PERMISSIONS) {
            if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }
}
