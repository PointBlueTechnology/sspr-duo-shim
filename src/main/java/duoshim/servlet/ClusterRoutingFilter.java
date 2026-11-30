package duoshim.servlet;

import duoshim.ShimContext;
import duoshim.cluster.Cluster;
import duoshim.cluster.PeerClient;
import duoshim.web.RedirectUris;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import static duoshim.web.Responses.errorPage;
import static duoshim.web.Responses.oauthError;

/**
 * Cluster mode only (a pass-through on a single node). Sends each request to the node that owns
 * its state, so any node can take any request from the load balancer:
 *
 * <ul>
 *   <li>/oauth/sign: the username's home node ({@link Cluster#homeOf}), so per-username limits
 *       are counted in one place. If the home node is down, this node handles it.</li>
 *   <li>/oauth/grant, /oauth/auth: the node that issued the handle.</li>
 *   <li>/duo/callback, /oauth/startover: the node that issued the transaction cookie.</li>
 *   <li>/oauth/token: the node that issued the code. /oauth/userinfo: the node that issued the token.</li>
 * </ul>
 *
 * A forwarded request carries an HMAC signature; the owner checks it, takes the client address
 * from it, and never forwards it again. If the owner can't be reached the request fails closed.
 * Requests that would fail anyway (bad client credentials, unknown client or return address,
 * values that aren't the shim's keys) are rejected here without forwarding, and only the
 * parameters the target endpoint reads are sent.
 */
public final class ClusterRoutingFilter implements Filter {

    private static final Logger LOG = Logger.getLogger("duoshim");

    private ShimContext ctx;

    public ClusterRoutingFilter() {
    }

    ClusterRoutingFilter(ShimContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public void init(FilterConfig filterConfig) {
        if (ctx == null) {
            ctx = ShimContext.from(filterConfig.getServletContext());
        }
    }

    /** Where a request goes and how to fail if that node is unreachable. */
    private static final class Route {
        final String event;
        final String node;
        final String username;
        final boolean browser;
        final boolean fallBackToLocal;

        Route(String event, String node, String username, boolean browser, boolean fallBackToLocal) {
            this.event = event;
            this.node = node;
            this.username = username;
            this.browser = browser;
            this.fallBackToLocal = fallBackToLocal;
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        Cluster cluster = ctx.cluster();
        if (cluster == null || !(request instanceof HttpServletRequest)) {
            chain.doFilter(request, response);
            return;
        }
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;

        if (req.getHeader(Cluster.H_FROM) != null || req.getHeader(Cluster.H_SIGNATURE) != null) {
            acceptForwarded(cluster, req, resp, chain);
            return;
        }
        String method = req.getMethod();
        if (!"GET".equals(method) && !"POST".equals(method)) {
            chain.doFilter(request, response);
            return;
        }
        Route route = route(cluster, req);
        if (route == null || route.node == null || cluster.isSelf(route.node)) {
            chain.doFilter(request, response);
            return;
        }
        forward(cluster, route, req, resp, chain);
    }

    private void acceptForwarded(Cluster cluster, HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws IOException, ServletException {
        String clientIp = req.getHeader(Cluster.H_CLIENT);
        String problem = cluster.verify(req.getHeader(Cluster.H_FROM), req.getHeader(Cluster.H_TO),
                req.getHeader(Cluster.H_TIME), req.getHeader(Cluster.H_NONCE), clientIp, req.getHeader(Cluster.H_SIGNATURE),
                req.getMethod(), req.getServletPath(), req.getParameterMap(),
                req.getHeader("Authorization"), GrantServlet.readTxnCookie(req));
        if (problem != null) {
            ctx.audit().record("cluster", null, problem, req.getRemoteAddr());
            oauthError(resp, HttpServletResponse.SC_FORBIDDEN, "access_denied", null);
            return;
        }
        chain.doFilter(new ForwardedRequest(req, clientIp), resp);
    }

    /**
     * Where the request goes, or null to handle it here. Cheap local checks run first, so a request
     * that is going to fail anyway (wrong client credentials, unknown client_id, wrong return
     * address, a value that isn't one of the shim's keys) is rejected here and never forwarded.
     */
    private Route route(Cluster cluster, HttpServletRequest req) {
        String path = req.getServletPath();
        if (path == null) {
            return null;
        }
        switch (path) {
            case "/oauth/sign": {
                // Unauthenticated: handled here, where SignServlet counts the failure for this IP.
                if (!clientAuthenticated(req)) {
                    return null;
                }
                String username = SignServlet.parseUsername(req.getParameter("data"));
                return username == null ? null
                        : new Route("sign", cluster.homeOf(ShimServlet.userKey(username)), username, false, true);
            }
            case "/oauth/grant":
            case "/oauth/auth":
                if (!ctx.clientAuthenticator().isClientId(req.getParameter("client_id"))
                        || !RedirectUris.exactMatch(ctx.config().ssprRedirectUri(), req.getParameter("redirect_uri"))) {
                    return null;
                }
                return new Route("grant", cluster.ownerOf(req.getParameter("parameters")), null, true, false);
            case "/duo/callback":
                return new Route("duo_callback", cluster.ownerOf(GrantServlet.readTxnCookie(req)), null, true, false);
            case "/oauth/startover":
                return new Route("startover", cluster.ownerOf(GrantServlet.readTxnCookie(req)), null, true, false);
            case "/oauth/token":
                if (!clientAuthenticated(req)) {
                    return null;
                }
                return new Route("token", cluster.ownerOf(req.getParameter("code")), null, false, false);
            case "/oauth/userinfo": {
                String token = UserInfoServlet.bearer(req.getHeader("Authorization"));
                if (token == null && "POST".equals(req.getMethod())) {
                    token = req.getParameter("access_token");
                }
                return new Route("userinfo", cluster.ownerOf(token), null, false, false);
            }
            default:
                return null;
        }
    }

    private boolean clientAuthenticated(HttpServletRequest req) {
        return ctx.clientAuthenticator().authenticate(req.getHeader("Authorization"),
                req.getParameter("client_id"), req.getParameter("client_secret"));
    }

    /** The parameters each endpoint reads. Nothing else is forwarded. */
    static final Map<String, Set<String>> FORWARDED_PARAMS = Map.of(
            "/oauth/sign", Set.of("data", "client_id", "client_secret"),
            "/oauth/grant", Set.of("client_id", "redirect_uri", "response_type", "state", "parameters"),
            "/oauth/auth", Set.of("client_id", "redirect_uri", "response_type", "state", "parameters"),
            "/duo/callback", Set.of("state", "duo_code", "error"),
            "/oauth/startover", Set.of("t"),
            "/oauth/token", Set.of("code", "grant_type", "redirect_uri", "client_id", "client_secret"),
            "/oauth/userinfo", Set.of("access_token"));

    /** Largest parameter set forwarded; anything bigger is handled (and rejected) here. */
    static final int MAX_FORWARD_FORM = 32 * 1024;

    private void forward(Cluster cluster, Route route, HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws IOException, ServletException {
        String method = req.getMethod();
        String path = req.getServletPath();
        String authorization = req.getHeader("Authorization");
        String txn = GrantServlet.readTxnCookie(req);
        String ip = req.getRemoteAddr();

        if (!headerValueSafe(authorization) || !headerValueSafe(txn)) {
            ctx.audit().record(route.event, null, "invalid_header", ip);
            if (route.browser) {
                errorPage(resp, HttpServletResponse.SC_BAD_REQUEST, "The request was not valid.", ctx.config().ssprReturnUrl());
            } else {
                oauthError(resp, HttpServletResponse.SC_BAD_REQUEST, "invalid_request", null);
            }
            return;
        }
        Map<String, String[]> params = new LinkedHashMap<>();
        Set<String> wanted = FORWARDED_PARAMS.getOrDefault(path, Set.of());
        req.getParameterMap().forEach((k, v) -> {
            if (wanted.contains(k)) {
                params.put(k, v);
            }
        });
        String form = Cluster.formEncode(params);
        if (form.length() > MAX_FORWARD_FORM) {
            chain.doFilter(req, resp);
            return;
        }

        // Only what the owner's servlets read is sent, and all of it is covered by the signature.
        Map<String, String> headers = new LinkedHashMap<>(
                cluster.signedHeaders(route.node, method, path, params, authorization, txn, ip));
        if (authorization != null) {
            headers.put("Authorization", authorization);
        }
        if (txn != null) {
            headers.put("Cookie", GrantServlet.TXN_COOKIE + "=" + txn);
        }
        PeerClient.Response answer;
        try {
            answer = ctx.peers().send(cluster.baseUri(route.node), new PeerClient.Request(method, path, form, headers));
        } catch (PeerClient.UnreachableException e) {
            // No connection was made, so the home node never saw this /sign: safe to handle here.
            LOG.warning("duoshim: node " + route.node + " unreachable for " + path + ": " + e.getMessage());
            if (route.fallBackToLocal) {
                ctx.audit().record(route.event, route.username, "home_node_unavailable", ip);
                chain.doFilter(req, resp);
                return;
            }
            ownerUnavailable(route, ip, resp);
            return;
        } catch (IOException | RuntimeException e) {
            // The owner may have handled it (for example a timeout after sending), so never retry
            // or fall back. Only the exception type is logged: messages can quote header values.
            LOG.warning("duoshim: forwarding " + path + " to node " + route.node + " failed: " + e.getClass().getSimpleName());
            ownerUnavailable(route, ip, resp);
            return;
        }
        LOG.fine(() -> "duoshim: forwarded " + path + " to node " + route.node + ": " + answer.status);
        relay(answer, resp);
    }

    private void ownerUnavailable(Route route, String ip, HttpServletResponse resp) throws IOException {
        ctx.audit().record(route.event, route.username, "owner_node_unavailable", ip);
        if (route.browser) {
            errorPage(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "The verification service is temporarily unavailable. Start the password reset again.",
                    ctx.config().ssprReturnUrl());
        } else {
            oauthError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "temporarily_unavailable", null);
        }
    }

    /** Visible ASCII, space and tab only: anything else could not be sent on as a header. */
    static boolean headerValueSafe(String v) {
        if (v == null) {
            return true;
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c != '\t' && (c < 0x20 || c > 0x7e)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Copies the owner's answer. Only the headers the shim's servlets set are copied; this node's
     * security headers are already on the response.
     */
    static void relay(PeerClient.Response answer, HttpServletResponse resp) throws IOException {
        for (String cookie : answer.header("set-cookie")) {
            resp.addHeader("Set-Cookie", cookie);
        }
        for (String name : List.of("WWW-Authenticate", "Retry-After")) {
            List<String> v = answer.header(name);
            if (!v.isEmpty()) {
                resp.setHeader(name, v.get(0));
            }
        }
        List<String> location = answer.header("location");
        if (answer.status == HttpServletResponse.SC_FOUND && !location.isEmpty()) {
            resp.sendRedirect(location.get(0));
            return;
        }
        resp.setStatus(answer.status);
        if (!location.isEmpty()) {
            resp.setHeader("Location", location.get(0));
        }
        List<String> contentType = answer.header("content-type");
        if (!contentType.isEmpty()) {
            resp.setContentType(contentType.get(0));
        }
        if (answer.body != null && !answer.body.isEmpty()) {
            if (contentType.isEmpty()) {
                resp.setContentType("text/plain;charset=UTF-8");
            }
            resp.getWriter().write(answer.body);
        }
    }

    /** A verified forwarded request: the client address is the one the forwarding node saw. */
    static final class ForwardedRequest extends HttpServletRequestWrapper {
        private final String clientIp;

        ForwardedRequest(HttpServletRequest req, String clientIp) {
            super(req);
            this.clientIp = clientIp;
        }

        @Override
        public String getRemoteAddr() {
            return clientIp;
        }

        @Override
        public String getRemoteHost() {
            return clientIp;
        }
    }
}
