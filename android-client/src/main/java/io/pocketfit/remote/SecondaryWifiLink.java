package io.pocketfit.remote;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.util.Log;

import java.util.function.Consumer;

final class SecondaryWifiLink implements AutoCloseable {
    private static final String TAG = "PocketFitDualWifi";
    static final int PERMISSION_REQUEST_CODE = 17;

    private final ConnectivityManager connectivity;
    private final Object lock = new Object();
    private ConnectivityManager.NetworkCallback callback;
    private boolean closed;

    SecondaryWifiLink(Context context) {
        this.connectivity = context.getSystemService(ConnectivityManager.class);
    }

    static boolean isSupported(Context context) {
        if (Build.VERSION.SDK_INT < 31 || context == null) return false;
        var wifi = context.getSystemService(WifiManager.class);
        return wifi != null && wifi.isStaConcurrencyForLocalOnlyConnectionsSupported();
    }

    private static String requiredPermission() {
        return Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    static boolean hasPermission(Context context) {
        if (Build.VERSION.SDK_INT < 31 || context == null) return false;
        return context.checkSelfPermission(requiredPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    static void requestPermissionIfNeeded(Activity activity) {
        if (Build.VERSION.SDK_INT < 31 || activity == null || hasPermission(activity)) return;
        activity.requestPermissions(new String[] { requiredPermission() }, PERMISSION_REQUEST_CODE);
    }

    void start(String ssid, String passphrase, boolean wpa3, Consumer<Network> onReady, Runnable onLost, Runnable onFinished) {
        if (Build.VERSION.SDK_INT < 31 || connectivity == null || ssid == null || ssid.isEmpty()) {
            onFinished.run();
            return;
        }
        Network home = connectivity.getActiveNetwork();
        NetworkCapabilities caps = home == null ? null : connectivity.getNetworkCapabilities(home);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            Log.i(TAG, "Primary network is not Wi-Fi; skipping secondary hotspot link.");
            onFinished.run();
            return;
        }
        try {
            var builder = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (passphrase != null && !passphrase.isEmpty()) {
                if (wpa3) builder.setWpa3Passphrase(passphrase);
                else builder.setWpa2Passphrase(passphrase);
            }
            var request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(builder.build())
                    .build();

            var cb = new ConnectivityManager.NetworkCallback() {
                private boolean attached;
                private boolean finishedNotified;

                private void notifyFinished() {
                    synchronized (lock) {
                        if (finishedNotified) return;
                        finishedNotified = true;
                    }
                    onFinished.run();
                }

                @Override public void onAvailable(Network network) {
                    synchronized (lock) {
                        if (closed || callback != this || attached) return;
                        if (home.equals(network) || connectivity.getNetworkCapabilities(home) == null) {
                            Log.w(TAG, "Secondary Wi-Fi did not establish concurrently with home Wi-Fi.");
                            notifyFinished();
                            return;
                        }
                        attached = true;
                    }
                    Log.i(TAG, "Secondary hotspot Wi-Fi connected concurrently: " + ssid);
                    onReady.accept(network);
                    notifyFinished();
                }

                @Override public void onUnavailable() {
                    Log.w(TAG, "Secondary hotspot Wi-Fi unavailable: " + ssid);
                    notifyFinished();
                }

                @Override public void onLost(Network network) {
                    boolean wasAttached;
                    synchronized (lock) {
                        wasAttached = attached;
                        attached = false;
                    }
                    notifyFinished();
                    if (wasAttached) {
                        Log.i(TAG, "Secondary hotspot Wi-Fi lost; continuing on primary.");
                        onLost.run();
                    }
                }
            };

            synchronized (lock) {
                if (closed) {
                    onFinished.run();
                    return;
                }
                callback = cb;
            }
            connectivity.requestNetwork(request, cb, 25_000);
        } catch (IllegalArgumentException | SecurityException error) {
            Log.w(TAG, "Failed to request secondary hotspot Wi-Fi", error);
            onFinished.run();
        }
    }

    @Override public void close() {
        ConnectivityManager.NetworkCallback cb;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            cb = callback;
            callback = null;
        }
        if (cb != null && connectivity != null) {
            try { connectivity.unregisterNetworkCallback(cb); }
            catch (IllegalArgumentException ignored) { }
        }
    }
}
