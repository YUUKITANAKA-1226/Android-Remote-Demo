package io.pocketfit.remote;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class WifiProbeActivity extends Activity {
    private static final String TAG = "PocketFitWifiProbe";
    private static final int PORT = 47993;
    private static final int PACKETS = 200;
    private static final int PERMISSION_REQUEST = 1;
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback callback;
    private EditText routerIp, hotspotIp, hotspotSsid, hotspotPassword;
    private Button start;
    private TextView status;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        connectivity = getSystemService(ConnectivityManager.class);
        var scroll = new ScrollView(this);
        var form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, padding);
        scroll.addView(form);
        setContentView(scroll);
        routerIp = field(form, "PC の自宅 LAN 側 IPv4", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        hotspotIp = field(form, "PC のホットスポット側 IPv4", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        hotspotSsid = field(form, "ホットスポットの SSID", InputType.TYPE_CLASS_TEXT);
        hotspotPassword = field(form, "ホットスポットの WPA2 パスワード",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        start = new Button(this);
        start.setText("2経路の受信を測定");
        start.setOnClickListener(view -> requestPermissionOrStart());
        form.addView(start);
        status = new TextView(this);
        status.setText("自宅の Wi-Fi に接続し、PC の両方の IPv4 で送信ツールを起動してください。");
        form.addView(status);
    }

    private EditText field(LinearLayout form, String hint, int type) {
        var field = new EditText(this);
        field.setHint(hint);
        field.setInputType(type);
        field.setSingleLine();
        form.addView(field);
        return field;
    }

    private void requestPermissionOrStart() {
        if (Build.VERSION.SDK_INT < 31 || !getSystemService(WifiManager.class)
                .isStaConcurrencyForLocalOnlyConnectionsSupported()) {
            status.setText("この端末は、アプリから自宅 Wi-Fi とローカル Wi-Fi を同時に使う機能に対応していません。");
            return;
        }
        String permission = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) startProbe();
        else requestPermissions(new String[] {permission}, PERMISSION_REQUEST);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != PERMISSION_REQUEST) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startProbe();
        else status.setText("ホットスポットへの接続に必要な権限が許可されていません。");
    }

    private void startProbe() {
        Network home = connectivity.getActiveNetwork();
        NetworkCapabilities caps = home == null ? null : connectivity.getNetworkCapabilities(home);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            status.setText("先に Android の設定で自宅 Wi-Fi に接続してください。");
            return;
        }
        String homeAddress = routerIp.getText().toString().trim();
        String hotspotAddress = hotspotIp.getText().toString().trim();
        if (!Wire.validIp(homeAddress) || !Wire.validIp(hotspotAddress) || homeAddress.equals(hotspotAddress)) {
            status.setText("PC の異なる2つの IPv4 アドレスを入力してください。");
            return;
        }
        try {
            var specifier = new WifiNetworkSpecifier.Builder()
                    .setSsid(hotspotSsid.getText().toString())
                    .setWpa2Passphrase(hotspotPassword.getText().toString()).build();
            var request = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier).build();
            callback = new ProbeCallback(home, homeAddress, hotspotAddress);
            start.setEnabled(false);
            status.setText("ホットスポットへの接続を承認してください。");
            connectivity.requestNetwork(request, callback, 30_000);
        } catch (IllegalArgumentException | SecurityException error) {
            finishProbe("ホットスポットに接続できません。" + error.getMessage());
        }
    }

    private final class ProbeCallback extends ConnectivityManager.NetworkCallback {
        private final Network home;
        private final String homeAddress, hotspotAddress;
        private boolean measuring;
        private int finished;

        ProbeCallback(Network home, String homeAddress, String hotspotAddress) {
            this.home = home;
            this.homeAddress = homeAddress;
            this.hotspotAddress = hotspotAddress;
        }

        @Override public void onAvailable(Network hotspot) {
            runOnUiThread(() -> {
                if (callback != this || measuring) return;
                if (home.equals(hotspot) || connectivity.getNetworkCapabilities(home) == null) {
                    finishProbe("2つの Wi-Fi 接続を同時に使用できませんでした。");
                    return;
                }
                measuring = true;
                status.setText("約20秒間、2経路を測定します。");
                measure("router", home, homeAddress);
                measure("hotspot", hotspot, hotspotAddress);
            });
        }

        @Override public void onUnavailable() {
            runOnUiThread(() -> {
                if (callback == this) finishProbe("ホットスポットの接続を確立できませんでした。");
            });
        }

        @Override public void onLost(Network network) {
            runOnUiThread(() -> {
                if (callback == this) status.append("\n測定中にホットスポットとの接続が切れました。");
            });
        }

        private void measure(String route, Network network, String address) {
            workers.execute(() -> {
                String result;
                try { result = receiveProbe(route, network, address); }
                catch (IOException error) { result = route + " 受信エラー: " + error.getMessage(); }
                String report = result;
                runOnUiThread(() -> {
                    if (callback != this) return;
                    status.append("\n" + report);
                    if (++finished == 2) finishProbe(null);
                });
            });
        }
    }

    private static String receiveProbe(String route, Network network, String address) throws IOException {
        String nonce = UUID.randomUUID().toString().replace("-", "");
        byte[] request = ("PFRPROBE1 " + nonce).getBytes(StandardCharsets.US_ASCII);
        var received = new BitSet(PACKETS);
        long lastArrival = 0, maxGap = 0;
        try (var socket = new DatagramSocket()) {
            network.bindSocket(socket);
            socket.connect(InetAddress.getByName(address), PORT);
            socket.setSoTimeout(250);
            socket.send(new DatagramPacket(request, request.length));
            byte[] buffer = new byte[80];
            var packet = new DatagramPacket(buffer, buffer.length);
            long until = SystemClock.elapsedRealtime() + 23_000;
            while (SystemClock.elapsedRealtime() < until && received.cardinality() < PACKETS && !Thread.currentThread().isInterrupted()) {
                packet.setLength(buffer.length);
                try { socket.receive(packet); }
                catch (SocketTimeoutException timeout) { continue; }
                String line = new String(buffer, 0, packet.getLength(), StandardCharsets.US_ASCII);
                if (!line.startsWith(nonce + " ")) continue;
                int sequence;
                try { sequence = Integer.parseInt(line.substring(nonce.length() + 1)); }
                catch (NumberFormatException error) { continue; }
                if (sequence < 0 || sequence >= PACKETS || received.get(sequence)) continue;
                received.set(sequence);
                long now = SystemClock.elapsedRealtime();
                if (lastArrival != 0) maxGap = Math.max(maxGap, now - lastArrival);
                lastArrival = now;
                Log.i(TAG, route + "," + sequence + "," + now);
            }
        }
        return route + " 受信 " + received.cardinality() + "/" + PACKETS + "、最大受信間隔 " + maxGap + " ms";
    }

    private void finishProbe(String text) {
        var current = callback;
        callback = null;
        if (current != null) {
            try { connectivity.unregisterNetworkCallback(current); }
            catch (IllegalArgumentException ignored) { }
        }
        start.setEnabled(true);
        if (text != null) status.setText(text);
    }

    @Override protected void onDestroy() {
        finishProbe(null);
        workers.shutdownNow();
        super.onDestroy();
    }
}
