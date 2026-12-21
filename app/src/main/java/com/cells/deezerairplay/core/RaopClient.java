package com.cells.deezerairplay.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Minimal AirPlay 1 (RAOP) audio sender: RTSP handshake, ALAC over RTP/UDP,
 * optional AES encryption, NTP timing replies, sync packets and retransmissions.
 * Protocol details follow the open-source airtunes2 / shairport implementations.
 */
public final class RaopClient {

    public enum State { DISCONNECTED, CONNECTING, STREAMING, ERROR }

    public interface Listener {
        void onState(State state, String detail);
    }

    public static final int RATE = 44100;
    public static final int FRAMES = 352;
    private static final int LATENCY = 2 * RATE;          // 2 s receiver latency
    private static final int SYNC_EVERY = 126;            // packets (~1 s)
    private static final int PRIME_FRAMES = RATE * 3 / 4; // 750 ms cushion against WebView hiccups
    private static final int MAX_FRAMES = RATE * 3;       // above 3 s backlog (clock drift)...
    private static final int TRIM_FRAMES = RATE;          // ...trim back to 1 s
    private static final String USER_AGENT = "iTunes/7.6.2 (Windows; N;)";

    // Fixed AES key/IV and the same key already RSA-encrypted with the AirPort public key (from airtunes2).
    private static final byte[] AES_KEY = {0x14, 0x49, 0x7d, (byte) 0xcc, (byte) 0x98, (byte) 0xe1, 0x37, (byte) 0xa8,
            0x55, (byte) 0xc1, 0x45, 0x5a, 0x6b, (byte) 0xc0, (byte) 0xc9, 0x79};
    private static final byte[] AES_IV = {0x78, (byte) 0xf4, 0x41, 0x2c, (byte) 0x8d, 0x17, 0x37, (byte) 0x90,
            0x2b, 0x15, (byte) 0xa6, (byte) 0xb3, (byte) 0xee, 0x77, 0x0d, 0x67};
    private static final String RSA_AES_KEY_B64 = "VjVbxWcmYgbBbhwBNlCh3K0CMNtWoB844BuiHGUJT51zQS7SDpMnlbBIobsKbfEJ3SCgWHRXjYWf7VQWRYtEcfx7ejA8xDIk5PSBYTvXP5dU2QoGrSBv0leDS6uxlEWuxBq3lIxCxpWO2YswHYKJBt06Uz9P2Fq2hDUwl3qOQ8oXb0OateTKtfXEwHJMprkhsJsGDrIc5W5NJFMAo6zCiM9bGSDeH2nvTlyW6bfI/Q0v0cDGUNeY3ut6fsoafRkfpCwYId+bg3diJh+uzw5htHDyZ2sN+BFYHzEfo8iv4KDxzeya9llqg6fRNQ8d5YjpvTnoeEQ9ye9ivjkBjcAfVw";
    private static final String AES_IV_B64 = "ePRBLI0XN5ArFaaz7ncNZw";

    private final PcmBuffer buffer = new PcmBuffer(RATE * 6);
    private final SecureRandom random = new SecureRandom();
    private final Listener listener;

    private volatile boolean running;
    private volatile State state = State.DISCONNECTED;
    private volatile float volumePercent = 50f;

    private Socket rtsp;
    private InputStream in;
    private OutputStream out;
    private int cseq;
    private String session;
    private String uri;
    private String dacpId;
    private String activeRemote;

    private InetAddress device;
    private int serverPort, deviceControlPort;
    private DatagramSocket audioSock, controlSock, timingSock;
    private boolean encrypt;
    private Cipher cipher;
    private int ssrc;

    private final byte[][] history = new byte[512][];
    private final int[] historySeq = new int[512];

    public RaopClient(Listener listener) {
        this.listener = listener;
    }

    public State getState() { return state; }

    public boolean isStreaming() { return state == State.STREAMING; }

    /** Feed 16-bit little-endian stereo PCM at 44.1 kHz. */
    public void push(byte[] pcm, int len) {
        if (running) buffer.write(pcm, 0, len);
    }

    /**
     * Blocking: connects and starts streaming. Call from a background thread.
     * @param requireEncryption true when the mDNS "et" field does not offer unencrypted audio
     */
    public synchronized void connect(String host, int port, boolean requireEncryption) throws IOException {
        disconnectQuietly();
        setState(State.CONNECTING, host + ":" + port);
        try {
            device = InetAddress.getByName(host);
            rtsp = new Socket();
            rtsp.connect(new InetSocketAddress(device, port), 5000);
            rtsp.setSoTimeout(5000);
            rtsp.setTcpNoDelay(true);
            in = rtsp.getInputStream();
            out = rtsp.getOutputStream();
            cseq = 0;
            session = null;
            dacpId = String.format(Locale.US, "%016X", random.nextLong());
            activeRemote = Long.toString(random.nextInt() & 0xffffffffL);
            String sessionId = Long.toString(random.nextInt() & 0x7fffffff);
            String localIp = rtsp.getLocalAddress().getHostAddress();
            uri = "rtsp://" + localIp + "/" + sessionId;
            ssrc = random.nextInt();

            // OPTIONS: a receiver that answers the Apple-Challenge expects encrypted audio
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Apple-Challenge", "SdX9kFJVxgKVMFof/Znj4Q");
            Response r = request("OPTIONS", "*", h, null, null);
            check(r, "OPTIONS");
            encrypt = requireEncryption || r.header("Apple-Response") != null;

            // ANNOUNCE
            StringBuilder sdp = new StringBuilder()
                    .append("v=0\r\n")
                    .append("o=iTunes ").append(sessionId).append(" 0 IN IP4 ").append(localIp).append("\r\n")
                    .append("s=iTunes\r\n")
                    .append("c=IN IP4 ").append(device.getHostAddress()).append("\r\n")
                    .append("t=0 0\r\n")
                    .append("m=audio 0 RTP/AVP 96\r\n")
                    .append("a=rtpmap:96 AppleLossless\r\n")
                    .append("a=fmtp:96 352 0 16 40 10 14 2 255 0 0 44100\r\n");
            if (encrypt) {
                sdp.append("a=rsaaeskey:").append(RSA_AES_KEY_B64).append("\r\n")
                   .append("a=aesiv:").append(AES_IV_B64).append("\r\n");
                cipher = Cipher.getInstance("AES/CBC/NoPadding");
            }
            r = request("ANNOUNCE", uri, new LinkedHashMap<String, String>(), "application/sdp",
                    sdp.toString().getBytes(StandardCharsets.ISO_8859_1));
            check(r, "ANNOUNCE");

            // local UDP ports (timing must answer as soon as SETUP is done)
            audioSock = new DatagramSocket();
            controlSock = new DatagramSocket();
            timingSock = new DatagramSocket();
            running = true;
            startThread("raop-timing", this::timingLoop);
            startThread("raop-control", this::controlLoop);

            // SETUP
            h = new LinkedHashMap<>();
            h.put("Transport", "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port="
                    + controlSock.getLocalPort() + ";timing_port=" + timingSock.getLocalPort());
            r = request("SETUP", uri, h, null, null);
            check(r, "SETUP");
            session = r.header("Session");
            if (session != null && session.contains(";")) session = session.substring(0, session.indexOf(';'));
            String transport = r.header("Transport");
            serverPort = transportPort(transport, "server_port", 6000);
            deviceControlPort = transportPort(transport, "control_port", 6001);

            // RECORD
            h = new LinkedHashMap<>();
            h.put("Range", "npt=0-");
            h.put("RTP-Info", "seq=0;rtptime=" + LATENCY);
            r = request("RECORD", uri, h, null, null);
            check(r, "RECORD");

            buffer.clear();
            setState(State.STREAMING, device.getHostAddress());
            startThread("raop-audio", this::audioLoop);
            startThread("raop-keepalive", this::keepAliveLoop);
            sendVolume();
        } catch (IOException | GeneralSecurityException e) {
            disconnectQuietly();
            setState(State.ERROR, e.getMessage());
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
    }

    /** Volume in percent (0 = mute, 100 = max). Blocking network call. */
    public void setVolume(float percent) {
        volumePercent = Math.max(0f, Math.min(100f, percent));
        if (isStreaming()) {
            try {
                sendVolume();
            } catch (IOException e) {
                fail(e);
            }
        }
    }

    public synchronized void disconnect() {
        if (running && rtsp != null) {
            try {
                request("TEARDOWN", uri, new LinkedHashMap<String, String>(), null, null);
            } catch (IOException ignored) {
            }
        }
        disconnectQuietly();
        setState(State.DISCONNECTED, null);
    }

    // ------------------------------------------------------------------ threads

    private void audioLoop() {
        byte[] pcm = new byte[FRAMES * 4];
        byte[] silence = new byte[FRAMES * 4];
        boolean primed = false;
        long seq = 0;
        long t0 = System.nanoTime();
        try {
            while (running) {
                long due = (System.nanoTime() - t0) / 1000L * RATE / 1_000_000L / FRAMES;
                while (running && seq <= due) {
                    int avail = buffer.frames();
                    if (avail > MAX_FRAMES) buffer.trimTo(TRIM_FRAMES);
                    if (!primed && avail >= PRIME_FRAMES) primed = true;
                    byte[] src = silence;
                    if (primed) {
                        if (buffer.read(pcm)) src = pcm;
                        else primed = false;   // underrun: rebuild a small cushion
                    }
                    if (seq % SYNC_EVERY == 0) sendSync(seq, seq == 0);
                    sendAudio((int) seq, src);
                    seq++;
                }
                Thread.sleep(3);
            }
        } catch (InterruptedException ignored) {
        } catch (IOException | GeneralSecurityException e) {
            fail(e);
        }
    }

    private void sendAudio(int seq, byte[] pcm) throws IOException, GeneralSecurityException {
        byte[] alac = AlacEncoder.encode(pcm, FRAMES);
        if (encrypt) {
            int n = alac.length / 16 * 16;
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(AES_KEY, "AES"), new IvParameterSpec(AES_IV));
            cipher.doFinal(alac, 0, n, alac, 0);
        }
        byte[] pkt = new byte[12 + alac.length];
        pkt[0] = (byte) 0x80;
        pkt[1] = (byte) (seq == 0 ? 0xe0 : 0x60);
        putU16(pkt, 2, seq);
        putU32(pkt, 4, (long) seq * FRAMES + LATENCY);
        putU32(pkt, 8, ssrc);
        System.arraycopy(alac, 0, pkt, 12, alac.length);
        int slot = seq & 511;
        history[slot] = pkt;
        historySeq[slot] = seq & 0xffff;
        audioSock.send(new DatagramPacket(pkt, pkt.length, device, serverPort));
    }

    private void sendSync(long seq, boolean first) throws IOException {
        byte[] p = new byte[20];
        p[0] = (byte) (first ? 0x90 : 0x80);
        p[1] = (byte) 0xd4;
        p[2] = 0x00;
        p[3] = 0x07;
        long rtp = seq * FRAMES;
        putU32(p, 4, rtp);
        putNtp(p, 8);
        putU32(p, 16, rtp + LATENCY);
        controlSock.send(new DatagramPacket(p, p.length, device, deviceControlPort));
    }

    private void controlLoop() {
        byte[] buf = new byte[1500];
        try {
            while (running) {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                controlSock.receive(dp);
                if (dp.getLength() >= 8 && (buf[1] & 0x7f) == 0x55) {   // retransmit request
                    int first = getU16(buf, 4);
                    int count = getU16(buf, 6);
                    for (int i = 0; i < count && i < 512; i++) {
                        int s = (first + i) & 0xffff;
                        byte[] pkt = history[s & 511];
                        if (pkt == null || historySeq[s & 511] != s) continue;
                        byte[] re = new byte[4 + pkt.length];
                        re[0] = (byte) 0x80;
                        re[1] = (byte) 0xd6;
                        putU16(re, 2, s);
                        System.arraycopy(pkt, 0, re, 4, pkt.length);
                        controlSock.send(new DatagramPacket(re, re.length, dp.getAddress(), dp.getPort()));
                    }
                }
            }
        } catch (IOException e) {
            if (running) fail(e);
        }
    }

    private void timingLoop() {
        byte[] buf = new byte[128];
        try {
            while (running) {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                timingSock.receive(dp);
                if (dp.getLength() < 32) continue;
                byte[] reply = new byte[32];
                reply[0] = (byte) 0x80;
                reply[1] = (byte) 0xd3;
                reply[2] = 0x00;
                reply[3] = 0x07;
                System.arraycopy(buf, 24, reply, 8, 8);   // their send time = our reference
                putNtp(reply, 16);                         // receive time
                putNtp(reply, 24);                         // send time
                timingSock.send(new DatagramPacket(reply, reply.length, dp.getAddress(), dp.getPort()));
            }
        } catch (IOException e) {
            if (running) fail(e);
        }
    }

    private void keepAliveLoop() {
        try {
            while (running) {
                Thread.sleep(30_000);
                if (!running) break;
                synchronized (this) {
                    if (running) check(request("OPTIONS", "*", new LinkedHashMap<String, String>(), null, null), "OPTIONS");
                }
            }
        } catch (InterruptedException ignored) {
        } catch (IOException e) {
            fail(e);
        }
    }

    // ------------------------------------------------------------------ RTSP

    private void sendVolume() throws IOException {
        float v = volumePercent;
        float db = v <= 0f ? -144f : -30f * (100f - v) / 100f;
        byte[] body = String.format(Locale.US, "volume: %.6f\r\n", db).getBytes(StandardCharsets.ISO_8859_1);
        synchronized (this) {
            if (!running) return;
            check(request("SET_PARAMETER", uri, new LinkedHashMap<String, String>(), "text/parameters", body),
                    "SET_PARAMETER");
        }
    }

    private synchronized Response request(String method, String target, Map<String, String> headers,
                                          String contentType, byte[] body) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(target).append(" RTSP/1.0\r\n");
        sb.append("CSeq: ").append(++cseq).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        sb.append("Client-Instance: ").append(dacpId).append("\r\n");
        sb.append("DACP-ID: ").append(dacpId).append("\r\n");
        sb.append("Active-Remote: ").append(activeRemote).append("\r\n");
        if (session != null) sb.append("Session: ").append(session).append("\r\n");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        if (body != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n");
            sb.append("Content-Length: ").append(body.length).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null) out.write(body);
        out.flush();
        return readResponse();
    }

    private Response readResponse() throws IOException {
        String status = readLine();
        while (status.isEmpty()) status = readLine();
        Response r = new Response();
        String[] parts = status.split(" ", 3);
        if (parts.length < 2) throw new IOException("Réponse RTSP invalide : " + status);
        try {
            r.code = Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            throw new IOException("Réponse RTSP invalide : " + status);
        }
        r.status = status;
        String line;
        while (!(line = readLine()).isEmpty()) {
            int c = line.indexOf(':');
            if (c > 0) r.headers.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
        }
        String len = r.header("Content-Length");
        if (len != null) {
            int n = Integer.parseInt(len.trim());
            byte[] skip = new byte[n];
            int got = 0;
            while (got < n) {
                int k = in.read(skip, got, n - got);
                if (k < 0) break;
                got += k;
            }
        }
        return r;
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c < 0 && b.size() == 0) throw new IOException("Connexion fermée par l'ampli");
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void check(Response r, String what) throws IOException {
        if (r.code == 200) return;
        if (r.code == 401) throw new IOException("L'ampli demande un mot de passe AirPlay (non géré)");
        if (r.code == 453) throw new IOException("L'ampli est déjà occupé par une autre source AirPlay");
        throw new IOException(what + " refusé : " + r.status);
    }

    private static int transportPort(String transport, String name, int def) {
        if (transport == null) return def;
        for (String part : transport.split(";")) {
            String p = part.trim();
            if (p.startsWith(name + "=")) {
                try {
                    return Integer.parseInt(p.substring(name.length() + 1).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return def;
    }

    private static final class Response {
        int code;
        String status;
        final Map<String, String> headers = new LinkedHashMap<>();

        String header(String name) { return headers.get(name.toLowerCase(Locale.US)); }
    }

    // ------------------------------------------------------------------ helpers

    private void startThread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        if (name.equals("raop-audio")) t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    private void fail(Exception e) {
        if (!running) return;
        disconnectQuietly();
        setState(State.ERROR, e.getMessage());
    }

    private void disconnectQuietly() {
        running = false;
        closeQuietly(rtsp);
        if (audioSock != null) audioSock.close();
        if (controlSock != null) controlSock.close();
        if (timingSock != null) timingSock.close();
        rtsp = null;
        audioSock = controlSock = timingSock = null;
        Arrays.fill(history, null);
        buffer.clear();
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private void setState(State s, String detail) {
        state = s;
        if (listener != null) listener.onState(s, detail);
    }

    private static void putU16(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 8);
        b[o + 1] = (byte) v;
    }

    private static void putU32(byte[] b, int o, long v) {
        b[o] = (byte) (v >> 24);
        b[o + 1] = (byte) (v >> 16);
        b[o + 2] = (byte) (v >> 8);
        b[o + 3] = (byte) v;
    }

    private static int getU16(byte[] b, int o) {
        return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff);
    }

    private static void putNtp(byte[] b, int o) {
        long ms = System.currentTimeMillis();
        long secs = ms / 1000 + 2208988800L;
        long frac = ((ms % 1000) << 32) / 1000;
        putU32(b, o, secs);
        putU32(b, o + 4, frac);
    }
}
