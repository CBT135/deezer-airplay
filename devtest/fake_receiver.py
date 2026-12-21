"""Fake AirPlay (RAOP) receiver used to test RaopClient locally.
Answers RTSP, sends a timing request, asks for one retransmission, receives and
decrypts the audio packets and writes the raw ALAC frames to a file."""
import socket, struct, sys, threading, time
from Crypto.Cipher import AES

KEY = bytes([0x14,0x49,0x7d,0xcc,0x98,0xe1,0x37,0xa8,0x55,0xc1,0x45,0x5a,0x6b,0xc0,0xc9,0x79])
IV = bytes([0x78,0xf4,0x41,0x2c,0x8d,0x17,0x37,0x90,0x2b,0x15,0xa6,0xb3,0xee,0x77,0x0d,0x67])
ENCRYPT = sys.argv[1] == "enc"
OUT = sys.argv[2]

audio = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); audio.bind(("127.0.0.1", 6000))
ctrl = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); ctrl.bind(("127.0.0.1", 6001))
timing = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); timing.bind(("127.0.0.1", 6002))
log = []
packets = {}
syncs = []
client_ports = {}

def rtsp_server():
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 5000)); srv.listen(1)
    c, _ = srv.accept(); f = c.makefile("rb")
    while True:
        line = f.readline()
        if not line: break
        req = line.decode().strip()
        if not req: continue
        hdr = {}
        while True:
            l = f.readline().decode().strip()
            if not l: break
            k, v = l.split(":", 1); hdr[k.strip().lower()] = v.strip()
        body = f.read(int(hdr.get("content-length", 0))) if "content-length" in hdr else b""
        method = req.split()[0]
        log.append((method, hdr, body.decode(errors="replace")))
        extra = ""
        if method == "OPTIONS" and ENCRYPT: extra = "Apple-Response: xyz\r\n"
        if method == "SETUP":
            t = hdr["transport"]
            for p in t.split(";"):
                if "=" in p and p.split("=")[1].isdigit():
                    k, v = p.split("="); client_ports[k] = int(v)
            extra = "Session: 1;timeout=60\r\nTransport: RTP/AVP/UDP;unicast;mode=record;server_port=6000;control_port=6001;timing_port=6002\r\n"
            threading.Thread(target=timing_probe, daemon=True).start()
        c.sendall(f"RTSP/1.0 200 OK\r\nCSeq: {hdr['cseq']}\r\n{extra}\r\n".encode())
        if method == "TEARDOWN": break

def timing_probe():
    time.sleep(0.05)
    req = struct.pack(">BBHI", 0x80, 0xd2, 7, 0) + b"\0" * 16 + struct.pack(">II", 1234, 5678)
    timing.sendto(req, ("127.0.0.1", client_ports["timing_port"]))
    timing.settimeout(2)
    rep, _ = timing.recvfrom(64)
    log.append(("TIMING_REPLY", rep.hex(), ""))

def audio_rx():
    audio.settimeout(1.5)
    try:
        while True:
            d, _ = audio.recvfrom(2000)
            seq = struct.unpack(">H", d[2:4])[0]
            packets[seq] = d
    except socket.timeout:
        pass

def ctrl_rx():
    ctrl.settimeout(1.5)
    asked = False
    try:
        while True:
            d, addr = ctrl.recvfrom(2000)
            if d[1] == 0xd4: syncs.append(d)
            elif d[1] == 0xd6: log.append(("RETRANSMIT", struct.unpack(">H", d[2:4])[0], len(d)))
            if not asked and len(packets) > 20:
                asked = True
                ctrl.sendto(struct.pack(">BBHHH", 0x80, 0xd5, 1, 5, 2), addr)
    except socket.timeout:
        pass

ts = [threading.Thread(target=f) for f in (rtsp_server, audio_rx, ctrl_rx)]
[t.start() for t in ts]; [t.join() for t in ts]

for m, h, b in log:
    print(m, h if m != "ANNOUNCE" else "", str(b).replace("\r\n", " | ")[:300])
print("sync packets:", len(syncs), syncs[0].hex() if syncs else None)
seqs = sorted(packets)
print("audio packets:", len(seqs), "first", seqs[0], "last", seqs[-1], "missing", (seqs[-1]-seqs[0]+1)-len(seqs))
first = packets[seqs[0]]
print("first header", first[:12].hex(), "ts", struct.unpack(">I", first[4:8])[0])
with open(OUT, "wb") as f:
    for s in seqs:
        payload = packets[s][12:]
        if ENCRYPT:
            n = len(payload) // 16 * 16
            payload = AES.new(KEY, AES.MODE_CBC, IV).decrypt(payload[:n]) + payload[n:]
        f.write(struct.pack(">I", len(payload)) + payload)
