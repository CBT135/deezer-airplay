import com.cells.deezerairplay.core.MdnsProbe;
public class TestProbe { public static void main(String[] a) {
  System.out.println("resolve: " + MdnsProbe.resolveHost("127.0.0.1", 1500));
}}
