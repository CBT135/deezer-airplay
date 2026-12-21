package com.cells.deezerairplay.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds AirPlay receivers and their RAOP port with a plain DNS-SD query
 * ("legacy unicast" mDNS), either to one IP or to the whole network.
 * Independent from Android's NsdManager, which is unreliable on some phones.
 */
public final class MdnsProbe {

    public static final class Result {
        public final String name, host;
        public final int port;
        public final boolean requireEncryption;

        Result(String name, String host, int port, boolean requireEncryption) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.requireEncryption = requireEncryption;
        }

        @Override public String toString() { return name + " " + host + ":" + port + (requireEncryption ? " enc" : ""); }
    }

    private static final String SERVICE = "_raop._tcp.local";
    private static final int[] FALLBACK_PORTS = {1024, 5000, 7000, 49152, 49153, 49154, 49155, 49156, 49157, 49158, 49159, 49160};

    private MdnsProbe() {}

    /** Queries the whole local network (224.0.0.251). Blocking for about timeoutMs. */
    public static List<Result> discover(int timeoutMs) {
        return query("224.0.0.251", timeoutMs);
    }

    /**
     * Finds the AirPlay port of one receiver: asks it directly over mDNS, then
     * falls back to trying the ports AirPlay receivers commonly use.
     */
    public static Result resolveHost(String host, int timeoutMs) {
        for (Result r : query(host, timeoutMs)) {
            if (r.host.equals(host)) return r;
        }
        for (Result r : discover(timeoutMs)) {          // some responders only answer multicast queries
            if (r.host.equals(host)) return r;
        }
        log("pas de réponse DNS-SD de " + host + ", essai des ports courants");
        for (int port : FALLBACK_PORTS) {
            if (isRtsp(host, port)) return new Result(host, host, port, false);
        }
        log("ports courants fermés, balayage complet des ports de " + host);
        List<Integer> open = scanOpenPorts(host, 25_000);
        log("ports ouverts sur " + host + " : " + open);
        for (int port : open) {
            if (isRtsp(host, port)) return new Result(host, host, port, false);
        }
        return null;
    }

    /** TCP connect scan of ports 1-65535, 128 in parallel, bounded in time. */
    public static List<Integer> scanOpenPorts(String host, int maxMs) {
        final List<Integer> open = new ArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger(1);
        final long end = System.currentTimeMillis() + maxMs;
        Thread[] workers = new Thread[128];
        for (int w = 0; w < workers.length; w++) {
            workers[w] = new Thread(() -> {
                int port;
                while ((port = next.getAndIncrement()) <= 65535 && System.currentTimeMillis() < end) {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(host, port), 400);
                        synchronized (open) { open.add(port); }
                    } catch (IOException ignored) {
                    }
                }
            });
            workers[w].start();
        }
        for (Thread t : workers) {
            try { t.join(); } catch (InterruptedException ignored) { }
        }
        if (next.get() <= 65535) log("balayage interrompu au port " + next.get() + " (temps écoulé)");
        java.util.Collections.sort(open);
        return open;
    }

    // ------------------------------------------------------------------ query

    private static List<Result> query(String target, int timeoutMs) {
        Map<String, Result> results = new LinkedHashMap<>();
        if (timeoutMs <= 0) return new ArrayList<>(results.values());
        Thread mc = new Thread(() -> listenMulticast(timeoutMs + 300, results), "mdns-multicast");
        mc.start();
        try (DatagramSocket s = new DatagramSocket()) {
            byte[] q = buildQuery();
            InetAddress addr = InetAddress.getByName(target);
            long end = System.currentTimeMillis() + timeoutMs;
            s.send(new DatagramPacket(q, q.length, addr, 5353));
            boolean resent = false;
            byte[] buf = new byte[9000];
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) break;
                if (!resent && left < timeoutMs / 2) {          // second try: UDP may get lost
                    s.send(new DatagramPacket(q, q.length, addr, 5353));
                    resent = true;
                }
                s.setSoTimeout((int) Math.max(1, Math.min(left, timeoutMs / 2)));
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(dp);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                try {
                    List<Result> rs = parse(Arrays.copyOf(buf, dp.getLength()), dp.getAddress().getHostAddress());
                    synchronized (results) {
                        for (Result r : rs) results.put(r.name + "|" + r.host, r);
                    }
                } catch (RuntimeException ignored) {
                    // malformed packet
                }
            }
        } catch (IOException ignored) {
        }
        try {
            mc.join();
        } catch (InterruptedException ignored) {
        }
        synchronized (results) {
            return new ArrayList<>(results.values());
        }
    }

    /** Receives answers multicast on 224.0.0.251:5353 (needs a Wi-Fi MulticastLock on Android). */
    private static void listenMulticast(int timeoutMs, Map<String, Result> results) {
        java.net.MulticastSocket ms = null;
        try {
            ms = new java.net.MulticastSocket(null);
            ms.setReuseAddress(true);
            ms.bind(new InetSocketAddress(5353));
            ms.joinGroup(InetAddress.getByName("224.0.0.251"));
            long end = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[9000];
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) break;
                ms.setSoTimeout((int) left);
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                try {
                    ms.receive(dp);
                } catch (SocketTimeoutException e) {
                    break;
                }
                try {
                    List<Result> rs = parse(Arrays.copyOf(buf, dp.getLength()), dp.getAddress().getHostAddress());
                    synchronized (results) {
                        for (Result r : rs) results.put(r.name + "|" + r.host, r);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        } catch (IOException e) {
            log("écoute multicast impossible : " + e.getMessage());
        } finally {
            if (ms != null) ms.close();
        }
    }

    // ------------------------------------------------------------------ logging

    public interface Logger { void log(String msg); }

    private static volatile Logger logger;

    public static void setLogger(Logger l) { logger = l; }

    private static void log(String msg) {
        Logger l = logger;
        if (l != null) l.log(msg); else System.out.println(msg);
    }

    static byte[] buildQuery() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0); b.write(0);           // id
        b.write(0); b.write(0);           // flags: standard query
        b.write(0); b.write(1);           // 1 question
        for (int i = 0; i < 6; i++) b.write(0);
        for (String label : SERVICE.split("\\.")) {
            byte[] l = label.getBytes(StandardCharsets.UTF_8);
            b.write(l.length);
            b.write(l, 0, l.length);
        }
        b.write(0);
        b.write(0); b.write(12);          // PTR
        b.write(0); b.write(1);           // IN
        return b.toByteArray();
    }

    // ------------------------------------------------------------------ parse

    static List<Result> parse(byte[] p, String sourceIp) {
        int[] pos = {12};
        int qd = u16(p, 4), an = u16(p, 6), ns = u16(p, 8), ar = u16(p, 10);
        for (int i = 0; i < qd; i++) {
            readName(p, pos);
            pos[0] += 4;
        }
        List<String> instances = new ArrayList<>();
        Map<String, int[]> srvPort = new HashMap<>();      // instance -> port
        Map<String, String> srvTarget = new HashMap<>();   // instance -> target host name
        Map<String, String> txtEt = new HashMap<>();       // instance -> "et" value
        Map<String, String> aRecords = new HashMap<>();    // host name -> IPv4
        int total = an + ns + ar;
        for (int i = 0; i < total; i++) {
            String name = readName(p, pos);
            int type = u16(p, pos[0]);
            int len = u16(p, pos[0] + 8);
            int data = pos[0] + 10;
            if (type == 12) {                                         // PTR
                int[] dpos = {data};
                String inst = readName(p, dpos);
                if (name.equalsIgnoreCase(SERVICE)) instances.add(inst);
            } else if (type == 33) {                                  // SRV
                srvPort.put(name.toLowerCase(), new int[]{u16(p, data + 4)});
                int[] dpos = {data + 6};
                srvTarget.put(name.toLowerCase(), readName(p, dpos).toLowerCase());
            } else if (type == 16) {                                  // TXT
                int k = data;
                while (k < data + len) {
                    int l = p[k] & 0xff;
                    String kv = new String(p, k + 1, l, StandardCharsets.UTF_8);
                    if (kv.startsWith("et=")) txtEt.put(name.toLowerCase(), kv.substring(3));
                    k += 1 + l;
                }
            } else if (type == 1 && len == 4) {                       // A
                aRecords.put(name.toLowerCase(), (p[data] & 0xff) + "." + (p[data + 1] & 0xff) + "."
                        + (p[data + 2] & 0xff) + "." + (p[data + 3] & 0xff));
            }
            pos[0] = data + len;
        }
        // Some receivers omit the PTR in their answer: fall back to any SRV of the service type
        for (String k : srvPort.keySet()) {
            boolean known = false;
            for (String inst : instances) if (inst.equalsIgnoreCase(k)) known = true;
            if (!known && k.endsWith(SERVICE.toLowerCase())) instances.add(k);
        }
        List<Result> out = new ArrayList<>();
        for (String inst : instances) {
            int[] port = srvPort.get(inst.toLowerCase());
            if (port == null) continue;
            String targetName = srvTarget.get(inst.toLowerCase());
            String ip = targetName != null && aRecords.containsKey(targetName) ? aRecords.get(targetName) : sourceIp;
            String label = inst.substring(0, Math.max(0, inst.length() - SERVICE.length() - 1));
            if (label.contains("@")) label = label.substring(label.indexOf('@') + 1);
            String et = txtEt.get(inst.toLowerCase());
            boolean enc = et != null && !Arrays.asList(et.split(",")).contains("0");
            out.add(new Result(label, ip, port[0], enc));
        }
        return out;
    }

    private static String readName(byte[] p, int[] pos) {
        StringBuilder sb = new StringBuilder();
        int k = pos[0];
        boolean jumped = false;
        int guard = 0;
        while (guard++ < 128) {
            int l = p[k] & 0xff;
            if (l == 0) {
                k++;
                break;
            }
            if ((l & 0xc0) == 0xc0) {
                int ptr = ((l & 0x3f) << 8) | (p[k + 1] & 0xff);
                if (!jumped) pos[0] = k + 2;
                jumped = true;
                k = ptr;
                continue;
            }
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(p, k + 1, l, StandardCharsets.UTF_8));
            k += 1 + l;
        }
        if (!jumped) pos[0] = k;
        return sb.toString();
    }

    private static int u16(byte[] p, int o) {
        return ((p[o] & 0xff) << 8) | (p[o + 1] & 0xff);
    }

    /** True if an RTSP server answers OPTIONS on this port. */
    static boolean isRtsp(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 700);
            s.setSoTimeout(1500);
            s.getOutputStream().write("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: iTunes/7.6.2\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            byte[] b = new byte[16];
            int n = s.getInputStream().read(b);
            return n > 0 && new String(b, 0, n, StandardCharsets.ISO_8859_1).startsWith("RTSP/1.0");
        } catch (IOException e) {
            return false;
        }
    }
}
