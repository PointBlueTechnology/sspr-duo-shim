package duoshim.cluster;

import duoshim.config.ConfigException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Forwards requests to other nodes over HTTPS with the JDK HTTP client. Certificates and host
 * names are verified, against {@code cluster.trustStore} when set or the JVM's default trust
 * store otherwise. Redirects are never followed: they are relayed to the browser.
 *
 * <p>The JDK client may resend a GET once if a pooled connection closes before any response.
 * If the owner had already accepted the first copy, the second is refused as a replay and the
 * user starts again; it is never processed twice.
 */
public final class HttpPeerClient implements PeerClient {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    /** Largest response accepted from a peer; the shim's own responses are a few kilobytes. */
    static final int MAX_RESPONSE_BYTES = 256 * 1024;

    private final HttpClient client;
    private final Duration timeout;

    public HttpPeerClient(ClusterConfig config) throws ConfigException {
        HttpClient.Builder b = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT);
        if (config.trustStore() != null) {
            b.sslContext(sslContext(config));
        }
        this.client = b.build();
        this.timeout = config.timeout();
    }

    private static SSLContext sslContext(ClusterConfig config) throws ConfigException {
        char[] password = config.trustStorePassword() == null ? null : config.trustStorePassword().toCharArray();
        try {
            KeyStore ks = KeyStore.getInstance(config.trustStore().toFile(), password);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (IOException | GeneralSecurityException e) {
            throw new ConfigException("cannot load cluster.trustStore " + config.trustStore() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public Response send(URI base, Request request) throws IOException {
        boolean post = "POST".equals(request.method);
        String target = base.toString() + request.path
                + (!post && request.form != null && !request.form.isEmpty() ? "?" + request.form : "");
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(target)).timeout(timeout);
        request.headers.forEach(rb::header);
        if (post) {
            rb.header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            rb.POST(HttpRequest.BodyPublishers.ofString(request.form == null ? "" : request.form, StandardCharsets.UTF_8));
        } else {
            rb.GET();
        }
        HttpResponse<InputStream> resp;
        try {
            resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (ConnectException | HttpConnectTimeoutException e) {
            // Refused, unreachable or not connected in time: nothing was sent.
            throw new UnreachableException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while forwarding", e);
        }
        byte[] body;
        try (InputStream in = resp.body()) {
            body = in.readNBytes(MAX_RESPONSE_BYTES + 1);
        }
        if (body.length > MAX_RESPONSE_BYTES) {
            throw new IOException("peer response too large");
        }
        Map<String, List<String>> headers = new LinkedHashMap<>();
        resp.headers().map().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), List.copyOf(v)));
        return new Response(resp.statusCode(), headers, new String(body, StandardCharsets.UTF_8));
    }
}
