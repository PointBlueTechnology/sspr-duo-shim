package duoshim.servlet;

import duoshim.cluster.PeerClient;
import duoshim.testsupport.FakeDuo;
import duoshim.testsupport.FakeHttp.Req;
import duoshim.testsupport.FakeHttp.Resp;
import duoshim.testsupport.TestShim;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Two (or more) shim nodes in one JVM. Each node runs the real routing filter in front of the
 * real servlets; forwarded requests travel through {@link LoopbackPeers} instead of HTTPS.
 * The nodes share one fake Duo (Duo is a single external service) and one clock.
 */
final class TestCluster {

    static final String SECRET = "cluster-secret-for-tests-only-0123456789";

    final FakeDuo duo = new FakeDuo();
    final TestShim.MutableClock clock = new TestShim.MutableClock();
    final LoopbackPeers peers = new LoopbackPeers();
    final Map<String, Node> nodes = new LinkedHashMap<>();

    TestCluster(String... ids) {
        StringBuilder list = new StringBuilder();
        for (String id : ids) {
            if (list.length() > 0) {
                list.append(", ");
            }
            list.append(id).append('=').append(base(id));
        }
        for (String id : ids) {
            Properties p = TestShim.baseProperties();
            p.setProperty("cluster.nodeId", id);
            p.setProperty("cluster.peers", list.toString());
            p.setProperty("cluster.secret", SECRET);
            Node n = new Node(id, new TestShim(p, duo, clock, peers));
            nodes.put(id, n);
            peers.byBase.put(base(id), n);
        }
    }

    /** A well-formed key owned by {@code node} that no store holds. */
    static String fakeKey(String node) {
        return node + ".AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    }

    static URI base(String id) {
        return URI.create("https://" + id + ".example.test/duoshim");
    }

    Node node(String id) {
        return nodes.get(id);
    }

    /** The node that is not {@code id} (two-node clusters). */
    Node other(String id) {
        return nodes.values().stream().filter(n -> !n.id.equals(id)).findFirst().orElseThrow();
    }

    /** The home node for a username's /oauth/sign. */
    String homeOf(String username) {
        return nodes.values().iterator().next().shim.ctx.cluster().homeOf(ShimServlet.userKey(username));
    }

    /** One node: routing filter plus servlets, dispatched by servlet path. */
    static final class Node {
        final String id;
        final TestShim shim;
        final ClusterRoutingFilter filter;
        final Map<String, HttpServlet> servlets = new HashMap<>();

        Node(String id, TestShim shim) {
            this.id = id;
            this.shim = shim;
            this.filter = new ClusterRoutingFilter(shim.ctx);
            GrantServlet grant = new GrantServlet(shim.ctx);
            servlets.put("/oauth/sign", new SignServlet(shim.ctx));
            servlets.put("/oauth/grant", grant);
            servlets.put("/oauth/auth", grant);
            servlets.put("/duo/callback", new DuoCallbackServlet(shim.ctx));
            servlets.put("/oauth/startover", new StartOverServlet(shim.ctx));
            servlets.put("/oauth/token", new TokenServlet(shim.ctx));
            servlets.put("/oauth/userinfo", new UserInfoServlet(shim.ctx));
            servlets.put("/health", new HealthServlet(shim.ctx));
        }

        Resp handle(Req req) throws Exception {
            Resp r = new Resp();
            filter.doFilter(req.build(), r.response, (q, s) -> {
                HttpServlet servlet = servlets.get(((HttpServletRequest) q).getServletPath());
                servlet.service(q, s);
            });
            return r;
        }
    }

    /** Delivers forwarded requests straight to the target node's filter. */
    static final class LoopbackPeers implements PeerClient {
        final Map<URI, Node> byBase = new HashMap<>();
        final Set<String> down = ConcurrentHashMap.newKeySet();
        /** Nodes that handle the request, then time out before the answer arrives. */
        final Set<String> timeOutAfterHandling = ConcurrentHashMap.newKeySet();
        final List<String> forwarded = new ArrayList<>();
        final List<String> forms = new ArrayList<>();
        /** The address the receiving node sees for a forwarded request (the sending node). */
        static final String PEER_ADDRESS = "10.9.9.9";

        @Override
        public Response send(URI base, Request request) throws IOException {
            Node target = byBase.get(base);
            if (target == null || down.contains(target.id)) {
                throw new UnreachableException(new ConnectException("node down"));
            }
            forwarded.add(request.path + "->" + target.id);
            forms.add(request.form);
            Req req = new Req().method(request.method).path(request.path).ip(PEER_ADDRESS);
            for (String pair : request.form.isEmpty() ? new String[0] : request.form.split("&")) {
                int eq = pair.indexOf('=');
                req.param(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
            request.headers.forEach((k, v) -> {
                if (k.equalsIgnoreCase("Cookie")) {
                    int eq = v.indexOf('=');
                    req.cookie(v.substring(0, eq), v.substring(eq + 1));
                } else {
                    req.header(k, v);
                }
            });
            Resp r;
            try {
                r = target.handle(req);
            } catch (Exception e) {
                throw new IOException(e);
            }
            if (timeOutAfterHandling.contains(target.id)) {
                throw new HttpTimeoutException("request timed out");
            }
            Map<String, List<String>> headers = new LinkedHashMap<>(r.headers);
            if (r.redirect != null) {
                headers.put("location", List.of(r.redirect));
            }
            if (r.contentType != null) {
                headers.put("content-type", List.of(r.contentType));
            }
            return new Response(r.status, headers, r.body());
        }
    }
}
