package duoshim.cluster;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The real client against a local JDK HTTP server. Plain HTTP here only because the test has no
 * certificate; the configuration only accepts https peer URLs.
 */
class HttpPeerClientTest {

    private HttpServer server;
    private URI base;
    private final AtomicReference<String> seen = new AtomicReference<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/duoshim/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.set(ex.getRequestMethod() + " " + ex.getRequestURI() + " | " + ex.getRequestHeaders().getFirst("Content-Type")
                    + " | " + ex.getRequestHeaders().getFirst("Cookie") + " | " + ex.getRequestHeaders().getFirst(Cluster.H_FROM)
                    + " | " + body);
            if (ex.getRequestURI().getPath().endsWith("/oauth/auth")) {
                ex.getResponseHeaders().add("Location", "https://api-test.duosecurity.com/oauth/v1/authorize?x=1");
                ex.getResponseHeaders().add("Set-Cookie", "DUOSHIM_TXN=n2.abc; Path=/duoshim");
                ex.sendResponseHeaders(302, -1);
            } else if (ex.getRequestURI().getPath().endsWith("/big")) {
                byte[] big = new byte[HttpPeerClient.MAX_RESPONSE_BYTES + 10];
                ex.sendResponseHeaders(200, big.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(big);
                }
            } else {
                byte[] out = "{\"access_token\":\"n2.t\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
                ex.sendResponseHeaders(200, out.length);
                try (OutputStream o = ex.getResponseBody()) {
                    o.write(out);
                }
            }
            ex.close();
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/duoshim");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static HttpPeerClient client() throws Exception {
        return new HttpPeerClient(ClusterConfig.of("n1", Map.of("n1", URI.create("https://a/duoshim")),
                "secret-secret-secret-secret-secret"));
    }

    @Test
    void postsFormBodyWithHeaders() throws Exception {
        PeerClient.Response r = client().send(base, new PeerClient.Request("POST", "/oauth/token",
                "code=n2.c&grant_type=authorization_code", Map.of(Cluster.H_FROM, "n1", "Authorization", "Basic eA==")));
        assertEquals(200, r.status);
        assertEquals("{\"access_token\":\"n2.t\"}", r.body);
        assertTrue(r.header("Content-Type").get(0).startsWith("application/json"));
        assertEquals("POST /duoshim/oauth/token | application/x-www-form-urlencoded; charset=UTF-8 | null | n1 | "
                + "code=n2.c&grant_type=authorization_code", seen.get());
    }

    @Test
    void getSendsFormAsQueryAndDoesNotFollowRedirects() throws Exception {
        PeerClient.Response r = client().send(base, new PeerClient.Request("GET", "/oauth/auth",
                "parameters=n2.h&state=s", Map.of("Cookie", "DUOSHIM_TXN=n2.old")));
        assertEquals(302, r.status);
        assertEquals("https://api-test.duosecurity.com/oauth/v1/authorize?x=1", r.header("location").get(0));
        assertEquals("DUOSHIM_TXN=n2.abc; Path=/duoshim", r.header("set-cookie").get(0));
        assertTrue(seen.get().startsWith("GET /duoshim/oauth/auth?parameters=n2.h&state=s | null | DUOSHIM_TXN=n2.old"), seen.get());
    }

    @Test
    void oversizedResponseIsRefused() throws Exception {
        assertThrows(IOException.class, () -> client().send(base, new PeerClient.Request("GET", "/big", "", Map.of())));
    }

    @Test
    void unreachableNodeIsAnIOException() throws Exception {
        server.stop(0);
        assertThrows(IOException.class, () -> client().send(base, new PeerClient.Request("GET", "/oauth/auth", "", Map.of())));
    }
}
