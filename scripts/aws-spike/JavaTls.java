import java.net.URI;
import java.net.http.*;
public class JavaTls {
  public static void main(String[] a) throws Exception {
    HttpClient c = HttpClient.newHttpClient();
    HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(a[0])).build(), HttpResponse.BodyHandlers.ofString());
    System.out.println("HTTP " + r.statusCode() + " body=" + r.body());
  }
}
