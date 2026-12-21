package com.cells.deezerairplay;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import com.cells.deezerairplay.core.MdnsProbe;
import com.cells.deezerairplay.core.RaopClient;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Process-wide owner of the AirPlay connection. */
public final class AirPlayManager implements RaopClient.Listener {

    public interface StateListener {
        void onState(RaopClient.State state, String detail);

        /** The receiver's real AirPlay port (or name) was found: remember it. */
        void onDeviceResolved(DeviceDiscovery.Device device);
    }

    private static final String TAG = "DeezerAirPlay";
    private static AirPlayManager instance;

    public static synchronized AirPlayManager get() {
        if (instance == null) instance = new AirPlayManager();
        return instance;
    }

    private final RaopClient client = new RaopClient(this);
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<StateListener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean volumePending = new AtomicBoolean();
    private final Resampler resampler = new Resampler();

    private volatile float volume = 50f;
    private volatile String deviceName;
    private volatile RaopClient.State state = RaopClient.State.DISCONNECTED;
    private volatile String detail;
    private volatile long lastPcmMs, lastSoundMs;
    private volatile boolean hooked;
    private volatile boolean quiet;   // hides the first failure while we look for the right port

    private volatile String lastProbeLog;
    private android.net.wifi.WifiManager wifi;

    private AirPlayManager() {
        MdnsProbe.setLogger(msg -> {
            Log.i(TAG, "probe: " + msg);
            lastProbeLog = msg;
        });
    }

    public void init(android.content.Context ctx) {
        wifi = (android.net.wifi.WifiManager) ctx.getApplicationContext()
                .getSystemService(android.content.Context.WIFI_SERVICE);
    }

    /** Lets this app receive mDNS multicast answers while running (Android drops them otherwise). */
    android.net.wifi.WifiManager.MulticastLock multicastLock() {
        if (wifi == null) return null;
        android.net.wifi.WifiManager.MulticastLock l = wifi.createMulticastLock("DeezerAirPlay:mdns");
        l.setReferenceCounted(false);
        l.acquire();
        return l;
    }

    public void addListener(StateListener l) { listeners.add(l); }

    public void removeListener(StateListener l) { listeners.remove(l); }

    public RaopClient.State getState() { return state; }

    public String getDetail() { return detail; }

    public String getDeviceName() { return deviceName; }

    public boolean isStreaming() { return client.isStreaming(); }

    public long getLastPcmMs() { return lastPcmMs; }

    public long getLastSoundMs() { return lastSoundMs; }

    public boolean isHooked() { return hooked; }

    public void setHooked() { hooked = true; }

    public void connect(final DeviceDiscovery.Device d, float initialVolume) {
        deviceName = d.name;
        volume = initialVolume;
        client.setVolume(initialVolume); // stored only, not sent while disconnected
        exec.execute(() -> {
            quiet = true;
            try {
                client.connect(d.host, d.port, d.requireEncryption);
                quiet = false;
                return;
            } catch (IOException e) {
                Log.w(TAG, "connect to " + d.host + ":" + d.port + " failed: " + e.getMessage());
            }
            // Wrong or changed port: ask the receiver which port its AirPlay service uses
            onState(RaopClient.State.CONNECTING, "recherche du port AirPlay de " + d.host);
            lastProbeLog = null;
            android.net.wifi.WifiManager.MulticastLock lock = multicastLock();
            MdnsProbe.Result r;
            try {
                r = MdnsProbe.resolveHost(d.host, 2500);
            } finally {
                if (lock != null) lock.release();
            }
            quiet = false;
            if (r == null) {
                onState(RaopClient.State.ERROR, "aucun service AirPlay trouvé sur " + d.host
                        + (lastProbeLog != null ? " (" + lastProbeLog + ")" : "")
                        + ". Vérifie l'adresse IP de l'ampli et qu'il est allumé.");
                return;
            }
            Log.i(TAG, "resolved " + r);
            String name = d.name.equals(d.host) ? r.name : d.name;
            final DeviceDiscovery.Device fixed = new DeviceDiscovery.Device(name, d.host, r.port,
                    r.requireEncryption || d.requireEncryption);
            deviceName = name;
            main.post(() -> {
                for (StateListener l : listeners) l.onDeviceResolved(fixed);
            });
            try {
                client.connect(fixed.host, fixed.port, fixed.requireEncryption);
            } catch (IOException e) {
                Log.w(TAG, "connect failed", e);
            }
        });
    }

    public void disconnect() {
        exec.execute(client::disconnect);
    }

    /** Coalesces rapid slider moves into one request. */
    public void setVolume(float percent) {
        volume = percent;
        if (volumePending.compareAndSet(false, true)) {
            exec.execute(() -> {
                volumePending.set(false);
                client.setVolume(volume);
            });
        }
    }

    /** Called from the WebView JavaScript bridge thread. */
    public void pushBase64(String b64, int rate) {
        if (!client.isStreaming()) return;
        byte[] pcm = Base64.decode(b64, Base64.NO_WRAP);
        long now = System.currentTimeMillis();
        lastPcmMs = now;
        for (int i = 0; i < pcm.length; i += 64) {
            if (pcm[i] != 0 || pcm[i + 1] != 0) { lastSoundMs = now; break; }
        }
        if (rate != RaopClient.RATE) pcm = resampler.process(pcm, rate);
        client.push(pcm, pcm.length);
    }

    @Override
    public void onState(final RaopClient.State s, final String d) {
        if (quiet && s == RaopClient.State.ERROR) return;
        state = s;
        detail = d;
        Log.i(TAG, "state " + s + " " + d);
        main.post(() -> {
            for (StateListener l : listeners) l.onState(s, d);
        });
    }

    /** Linear resampler to 44.1 kHz, for WebViews that refuse a 44.1 kHz AudioContext. */
    private static final class Resampler {
        private double pos;
        private short lastL, lastR;

        synchronized byte[] process(byte[] in, int inRate) {
            int n = in.length / 4;
            double step = inRate / (double) RaopClient.RATE;
            byte[] out = new byte[(int) ((n + 2) / step + 2) * 4];
            int o = 0;
            while (pos < n - 1 && o + 4 <= out.length) {
                int i = (int) Math.floor(pos);
                double f = pos - i;
                short l0 = i < 0 ? lastL : sample(in, i, 0), r0 = i < 0 ? lastR : sample(in, i, 1);
                short l1 = sample(in, i + 1, 0), r1 = sample(in, i + 1, 1);
                short l = (short) Math.round(l0 + (l1 - l0) * f);
                short r = (short) Math.round(r0 + (r1 - r0) * f);
                out[o] = (byte) l; out[o + 1] = (byte) (l >> 8);
                out[o + 2] = (byte) r; out[o + 3] = (byte) (r >> 8);
                o += 4;
                pos += step;
            }
            pos -= n;
            if (n > 0) { lastL = sample(in, n - 1, 0); lastR = sample(in, n - 1, 1); }
            byte[] res = new byte[o];
            System.arraycopy(out, 0, res, 0, o);
            return res;
        }

        private static short sample(byte[] b, int frame, int ch) {
            int k = frame * 4 + ch * 2;
            return (short) ((b[k] & 0xff) | (b[k + 1] << 8));
        }
    }
}
