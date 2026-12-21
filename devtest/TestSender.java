import com.cells.deezerairplay.core.RaopClient;

/** Streams a 440/660 Hz stereo tone for 3 s to a RAOP receiver on 127.0.0.1:5000. */
public class TestSender {
    public static void main(String[] a) throws Exception {
        RaopClient c = new RaopClient((s, d) -> System.out.println("state " + s + " " + d));
        c.connect("127.0.0.1", 5000, false);
        long t0 = System.currentTimeMillis();
        int n = 0;
        while (System.currentTimeMillis() - t0 < 3000) {
            byte[] chunk = new byte[4096 * 4];   // like the WebView: 4096 frames every ~93 ms
            for (int i = 0; i < 4096; i++, n++) {
                short l = (short) (Math.sin(2 * Math.PI * 440 * n / 44100.0) * 12000);
                short r = (short) (Math.sin(2 * Math.PI * 660 * n / 44100.0) * 12000);
                chunk[i * 4] = (byte) l; chunk[i * 4 + 1] = (byte) (l >> 8);
                chunk[i * 4 + 2] = (byte) r; chunk[i * 4 + 3] = (byte) (r >> 8);
            }
            c.push(chunk, chunk.length);
            Thread.sleep(93);
        }
        c.setVolume(70);
        c.disconnect();
    }
}
