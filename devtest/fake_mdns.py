# Answers a legacy-unicast DNS-SD query like a Yamaha would (PTR + SRV + TXT + A, with name compression).
import socket
from dnslib import DNSRecord, RR, QTYPE, PTR, SRV, TXT, A
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("127.0.0.1", 5353))
data, addr = s.recvfrom(2000)
q = DNSRecord.parse(data)
r = q.reply()
inst = "00A0DEAABBCC@R-N301 Salon._raop._tcp.local"
r.add_answer(RR("_raop._tcp.local", QTYPE.PTR, rdata=PTR(inst), ttl=120))
r.add_ar(RR(inst, QTYPE.SRV, rdata=SRV(0, 0, 49152, "RN301.local"), ttl=120))
r.add_ar(RR(inst, QTYPE.TXT, rdata=TXT([b"txtvers=1", b"ch=2", b"cn=0,1", b"et=0,1", b"am=R-N301"]), ttl=120))
r.add_ar(RR("RN301.local", QTYPE.A, rdata=A("127.0.0.1"), ttl=120))
s.sendto(r.pack(), addr)
