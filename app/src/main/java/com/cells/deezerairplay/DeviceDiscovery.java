package com.cells.deezerairplay;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.cells.deezerairplay.core.MdnsProbe;

import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Finds AirPlay audio receivers (_raop._tcp) on the local network. */
public final class DeviceDiscovery {

    public static final class Device {
        public final String name, host;
        public final int port;
        public final boolean requireEncryption;

        public Device(String name, String host, int port, boolean requireEncryption) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.requireEncryption = requireEncryption;
        }

        @Override
        public String toString() { return name + "  (" + host + ")"; }
    }

    public interface Callback {
        void onDevices(List<Device> devices);
    }

    private static final String TAG = "DeezerAirPlay";
    private static final String TYPE = "_raop._tcp.";

    private final NsdManager nsd;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Device> found = new LinkedHashMap<>();
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private boolean resolving;
    private NsdManager.DiscoveryListener listener;

    public DeviceDiscovery(Context ctx, Callback callback) {
        this.nsd = (NsdManager) ctx.getApplicationContext().getSystemService(Context.NSD_SERVICE);
        this.callback = callback;
    }

    /** Our own DNS-SD query, in addition to NsdManager (unreliable on some Huawei/EMUI builds). */
    public void refresh() {
        new Thread(() -> {
            android.net.wifi.WifiManager.MulticastLock lock = AirPlayManager.get().multicastLock();
            List<MdnsProbe.Result> res;
            try {
                res = MdnsProbe.discover(2500);
            } finally {
                if (lock != null) lock.release();
            }
            Log.i(TAG, "probe discovery: " + res);
            main.post(() -> {
                for (MdnsProbe.Result r : res) {
                    boolean dup = false;
                    for (Device d : found.values()) if (d.host.equals(r.host) && d.port == r.port) dup = true;
                    if (!dup) found.put("probe:" + r.name + "@" + r.host, new Device(r.name, r.host, r.port, r.requireEncryption));
                }
                if (!res.isEmpty()) publish();
            });
        }, "raop-discovery").start();
    }

    public void start() {
        refresh();
        if (listener != null) return;
        listener = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "discovery failed " + e); listener = null; }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                main.post(() -> {
                    toResolve.add(info);
                    resolveNext();
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
                main.post(() -> {
                    if (found.remove(info.getServiceName()) != null) publish();
                });
            }
        };
        nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
    }

    public void stop() {
        if (listener == null) return;
        try {
            nsd.stopServiceDiscovery(listener);
        } catch (IllegalArgumentException ignored) {
        }
        listener = null;
    }

    private void resolveNext() {
        if (resolving || toResolve.isEmpty()) return;
        resolving = true;
        NsdServiceInfo info = toResolve.poll();
        nsd.resolveService(info, new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo i, int err) {
                main.post(() -> {
                    resolving = false;
                    if (err == NsdManager.FAILURE_ALREADY_ACTIVE) toResolve.add(i);
                    resolveNext();
                });
            }

            @Override
            public void onServiceResolved(NsdServiceInfo i) {
                main.post(() -> {
                    resolving = false;
                    if (i.getHost() != null) {
                        String raw = i.getServiceName();
                        String name = raw.contains("@") ? raw.substring(raw.indexOf('@') + 1) : raw;
                        boolean enc = false;
                        byte[] et = i.getAttributes() != null ? i.getAttributes().get("et") : null;
                        if (et != null) {
                            List<String> types = Arrays.asList(new String(et, StandardCharsets.UTF_8).split(","));
                            enc = !types.contains("0");
                        }
                        String host = i.getHost().getHostAddress();
                        if (!(i.getHost() instanceof Inet4Address) && host.contains("%")) host = host.substring(0, host.indexOf('%'));
                        found.put(raw, new Device(name, host, i.getPort(), enc));
                        found.remove("probe:" + name + "@" + host);
                        publish();
                    }
                    resolveNext();
                });
            }
        });
    }

    private void publish() {
        callback.onDevices(new ArrayList<>(found.values()));
    }
}
