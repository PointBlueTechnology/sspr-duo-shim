package duoshim.servlet;

import duoshim.cluster.Cluster;
import duoshim.servlet.TestCluster.Node;
import duoshim.testsupport.FakeHttp.Req;
import duoshim.testsupport.FakeHttp.Resp;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static duoshim.servlet.Flow.JSON;
import static duoshim.testsupport.TestShim.SSPR_CLIENT_ID;
import static duoshim.testsupport.TestShim.SSPR_REDIRECT;
import static duoshim.testsupport.TestShim.SSPR_SECRET;
import static org.junit.jupiter.api.Assertions.*;

/** Active-active: any node can take any request; state stays on the node that owns it. */
class ClusterRoutingTest {

    private static final String BROWSER_IP = "198.51.100.7";
    private static final String SSPR_IP = "10.0.0.5";

    private final TestCluster cluster = new TestCluster("n1", "n2");

    private Req signReq(String username) {
        return new Req().post("/oauth/sign").ip(SSPR_IP).basic(SSPR_CLIENT_ID, SSPR_SECRET)
                .param("data", Flow.data(username));
    }

    private String handleVia(Node node, String username) throws Exception {
        Resp r = node.handle(signReq(username));
        assertEquals(200, r.status, r.body());
        return JSON.readTree(r.body()).get("data").asText();
    }

    private static Req grantReq(String handle) {
        Req r = Flow.grantRequest(handle, "sspr-state-1").get("/oauth/auth").ip(BROWSER_IP);
        return r;
    }

    private static String txnCookie(Resp grant) {
        String c = grant.headerValues("Set-Cookie").get(0);
        return c.substring((GrantServlet.TXN_COOKIE + "=").length(), c.indexOf(';'));
    }

    private static String duoState(String duoUrl) {
        return duoUrl.substring(duoUrl.indexOf("request=fake-") + "request=fake-".length());
    }

    private static Req tokenReq(String code) {
        return Flow.tokenRequest(code).post("/oauth/token");
    }

    @Test
    void everyStepOnTheWrongNodeStillSucceeds() throws Exception {
        String home = cluster.homeOf("alice");
        Node notHome = cluster.other(home);

        // SSPR's /sign lands on the other node and is forwarded to alice's home node.
        String handle = handleVia(notHome, "alice");
        assertTrue(handle.startsWith(home + "."), "handle is issued by the home node: " + handle);

        // The browser's /oauth/auth also lands on the other node.
        Resp grant = notHome.handle(grantReq(handle));
        assertEquals(302, grant.status, grant.body());
        String txn = txnCookie(grant);
        assertTrue(txn.startsWith(home + "."));
        assertTrue(grant.headerValues("Set-Cookie").get(0).contains("Path=/duoshim"));

        // Duo's callback, the token call and the userinfo call: all on the other node.
        Resp cb = notHome.handle(Flow.callbackRequest(txn, duoState(grant.redirect), cluster.duo.completePrompt("alice"))
                .get("/duo/callback").ip(BROWSER_IP));
        assertEquals(302, cb.status, cb.body());
        assertTrue(cb.redirect.startsWith(SSPR_REDIRECT + "?code=" + home + "."), cb.redirect);
        String code = Flow.query(cb.redirect).get("code");

        Resp token = notHome.handle(tokenReq(code));
        assertEquals(200, token.status, token.body());
        String access = JSON.readTree(token.body()).get("access_token").asText();
        assertTrue(access.startsWith(home + "."));

        Resp info = notHome.handle(new Req().post("/oauth/userinfo").ip(SSPR_IP).bearer(access));
        assertEquals(200, info.status, info.body());
        assertEquals("alice", JSON.readTree(info.body()).get("username").asText());

        // Every step ran on the home node; the other node only forwarded.
        assertEquals(5, cluster.peers.forwarded.size(), cluster.peers.forwarded.toString());
        assertTrue(cluster.node(home).shim.audited("userinfo", "ok"));
        assertFalse(notHome.shim.audited("userinfo", "ok"));
    }

    @Test
    void requestsOnTheOwningNodeAreNotForwarded() throws Exception {
        String home = cluster.homeOf("bob");
        Node h = cluster.node(home);
        String handle = handleVia(h, "bob");
        Resp grant = h.handle(grantReq(handle));
        assertEquals(302, grant.status);
        assertTrue(cluster.peers.forwarded.isEmpty());
    }

    @Test
    void ownerSeesTheBrowsersAddressNotThePeers() throws Exception {
        String home = cluster.homeOf("carol");
        Node notHome = cluster.other(home);
        String handle = handleVia(notHome, "carol");
        notHome.handle(grantReq(handle));
        assertTrue(cluster.node(home).shim.audit.stream()
                .anyMatch(l -> l.startsWith("event=grant ") && l.contains("ip=" + BROWSER_IP)), cluster.node(home).shim.audit.toString());
        assertTrue(cluster.node(home).shim.audit.stream()
                .anyMatch(l -> l.startsWith("event=sign ") && l.contains("ip=" + SSPR_IP)));
        assertTrue(cluster.node(home).shim.audit.stream().noneMatch(l -> l.contains(TestCluster.LoopbackPeers.PEER_ADDRESS)));
    }

    @Test
    void perUsernameLimitHoldsAcrossNodes() throws Exception {
        // ratelimit.perUsername=5: alternate the nodes; the sixth /sign is refused wherever it lands.
        Node n1 = cluster.node("n1");
        Node n2 = cluster.node("n2");
        for (int i = 0; i < 5; i++) {
            assertEquals(200, (i % 2 == 0 ? n1 : n2).handle(signReq("dave")).status);
        }
        assertEquals(429, n1.handle(signReq("dave")).status);
        assertEquals(429, n2.handle(signReq("dave")).status);
    }

    @Test
    void codeIsSingleUseAcrossNodes() throws Exception {
        String home = cluster.homeOf("erin");
        Node notHome = cluster.other(home);
        String handle = handleVia(notHome, "erin");
        Resp grant = notHome.handle(grantReq(handle));
        Resp cb = notHome.handle(Flow.callbackRequest(txnCookie(grant), duoState(grant.redirect),
                cluster.duo.completePrompt("erin")).get("/duo/callback"));
        String code = Flow.query(cb.redirect).get("code");
        assertEquals(200, notHome.handle(tokenReq(code)).status);
        assertEquals(400, cluster.node(home).handle(tokenReq(code)).status, "second redemption on the owner");
        assertEquals(400, notHome.handle(tokenReq(code)).status, "second redemption via the other node");
    }

    @Test
    void repeatAttemptChoicePageIsRelayedWithItsCookie() throws Exception {
        String home = cluster.homeOf("frank");
        Node notHome = cluster.other(home);
        Resp first = notHome.handle(grantReq(handleVia(notHome, "frank")));
        String oldTxn = txnCookie(first);
        // Duo never called back; SSPR sends the browser to /oauth/auth again with the old cookie.
        Resp again = notHome.handle(grantReq(handleVia(notHome, "frank")).cookie(GrantServlet.TXN_COOKIE, oldTxn));
        assertEquals(200, again.status);
        assertTrue(again.contentType.startsWith("text/html"));
        assertTrue(again.body().contains("Start over"));
        String newTxn = txnCookie(again);
        assertNotEquals(oldTxn, newTxn);

        // Start over, again through the other node.
        String t = StartOverServlet.token(newTxn);
        Resp so = notHome.handle(new Req().get("/oauth/startover").param("t", t).cookie(GrantServlet.TXN_COOKIE, newTxn));
        assertEquals(302, so.status, so.body());
        assertTrue(so.redirect.contains("sub_error=usrcan"));
        assertTrue(so.headerValues("Set-Cookie").get(0).contains("Max-Age=0"));
    }

    @Test
    void unreachableOwnerFailsClosed() throws Exception {
        String home = cluster.homeOf("gina");
        Node notHome = cluster.other(home);
        String handle = handleVia(notHome, "gina");
        Resp grant = notHome.handle(grantReq(handle));
        Resp cb = notHome.handle(Flow.callbackRequest(txnCookie(grant), duoState(grant.redirect),
                cluster.duo.completePrompt("gina")).get("/duo/callback"));
        String code = Flow.query(cb.redirect).get("code");

        cluster.peers.down.add(home);
        Resp token = notHome.handle(tokenReq(code));
        assertEquals(503, token.status);
        assertEquals("temporarily_unavailable", JSON.readTree(token.body()).get("error").asText());
        assertTrue(notHome.shim.audited("token", "owner_node_unavailable"));

        Resp browser = notHome.handle(grantReq(home + ".no-such-handle"));
        assertEquals(503, browser.status);
        assertTrue(browser.body().contains("temporarily unavailable"));
    }

    @Test
    void signFallsBackToLocalWhenHomeNodeIsDown() throws Exception {
        String home = cluster.homeOf("hank");
        Node notHome = cluster.other(home);
        cluster.peers.down.add(home);
        String handle = handleVia(notHome, "hank");
        assertTrue(handle.startsWith(notHome.id + "."), "issued locally while the home node is down");
        assertTrue(notHome.shim.audited("sign", "home_node_unavailable"));
        assertEquals(302, notHome.handle(grantReq(handle)).status);
    }

    @Test
    void forgedPeerRequestIsRejectedAndChangesNothing() throws Exception {
        String home = cluster.homeOf("ivy");
        Node h = cluster.node(home);
        String handle = handleVia(h, "ivy");

        Req forged = grantReq(handle).ip("203.0.113.66")
                .header(Cluster.H_FROM, cluster.other(home).id).header(Cluster.H_TO, home)
                .header(Cluster.H_TIME, String.valueOf(cluster.clock.instant().getEpochSecond()))
                .header(Cluster.H_CLIENT, "10.1.1.1").header(Cluster.H_SIGNATURE, "AAAA");
        Resp r = h.handle(forged);
        assertEquals(403, r.status);
        assertTrue(h.shim.audited("cluster", "peer_bad_signature"));
        assertEquals(302, h.handle(grantReq(handle)).status, "the handle was not used up by the forged request");
    }

    @Test
    void signedRequestCannotBeAlteredOrRedirected() throws Exception {
        Cluster c1 = cluster.node("n1").shim.ctx.cluster();
        Map<String, String[]> params = Map.of("code", new String[]{"n2.abc"}, "grant_type", new String[]{"authorization_code"});
        Map<String, String> h = c1.signedHeaders("n2", "POST", "/oauth/token", params, "Basic x", null, "198.51.100.1");
        Cluster c2 = cluster.node("n2").shim.ctx.cluster();
        String from = h.get(Cluster.H_FROM);
        String time = h.get(Cluster.H_TIME);
        String sig = h.get(Cluster.H_SIGNATURE);
        assertNull(c2.verify(from, "n2", time, "198.51.100.1", sig, "POST", "/oauth/token", params, "Basic x", null));
        assertEquals("peer_bad_signature", c2.verify(from, "n2", time, "198.51.100.2", sig, "POST", "/oauth/token", params, "Basic x", null));
        assertEquals("peer_bad_signature", c2.verify(from, "n2", time, "198.51.100.1", sig, "POST", "/oauth/token",
                Map.of("code", new String[]{"n2.xyz"}, "grant_type", new String[]{"authorization_code"}), "Basic x", null));
        assertEquals("peer_bad_signature", c2.verify(from, "n2", time, "198.51.100.1", sig, "POST", "/oauth/token", params, "Basic y", null));
        assertEquals("peer_bad_signature", c2.verify(from, "n2", time, "198.51.100.1", sig, "POST", "/oauth/token", params, "Basic x", "n2.t"));
        assertEquals("peer_bad_signature", c2.verify(from, "n2", time, "198.51.100.1", sig, "POST", "/oauth/userinfo", params, "Basic x", null));
        assertEquals("peer_unknown", c1.verify(from, "n2", time, "198.51.100.1", sig, "POST", "/oauth/token", params, "Basic x", null),
                "a node never accepts a request claiming to come from itself");
        // A request signed for n2 can't be replayed to n3.
        TestCluster three = new TestCluster("n1", "n2", "n3");
        Map<String, String> h3 = three.node("n1").shim.ctx.cluster().signedHeaders("n2", "POST", "/oauth/token", params, "Basic x", null, "198.51.100.1");
        assertEquals("peer_wrong_target", three.node("n3").shim.ctx.cluster().verify("n1", "n2", h3.get(Cluster.H_TIME),
                "198.51.100.1", h3.get(Cluster.H_SIGNATURE), "POST", "/oauth/token", params, "Basic x", null));
        assertEquals("peer_unknown", c2.verify("n9", "n2", time, "198.51.100.1", sig, "POST", "/oauth/token", params, "Basic x", null));
        assertEquals("peer_unknown", c2.verify("n2", "n2", time, "198.51.100.1", sig, "POST", "/oauth/token", params, "Basic x", null));
        cluster.clock.advance(Cluster.MAX_SKEW.plusSeconds(1));
        assertEquals("peer_stale", c2.verify(from, "n2", time, "198.51.100.1", sig, "POST", "/oauth/token", params, "Basic x", null));
    }

    @Test
    void keyNamingAnUnknownNodeIsHandledLocally() throws Exception {
        Node n1 = cluster.node("n1");
        Resp r = n1.handle(tokenReq("zz.not-a-node"));
        assertEquals(400, r.status);
        assertEquals("invalid_grant", JSON.readTree(r.body()).get("error").asText());
        assertTrue(cluster.peers.forwarded.isEmpty());
    }

    @Test
    void healthNamesTheNodeAndIsNeverForwarded() throws Exception {
        Resp r = cluster.node("n2").handle(new Req().get("/health"));
        assertEquals(200, r.status);
        assertEquals("n2", JSON.readTree(r.body()).get("node").asText());
        assertTrue(cluster.peers.forwarded.isEmpty());
    }

    @Test
    void homeNodesSpreadUsersAndAgreeOnEveryNode() {
        Cluster c1 = cluster.node("n1").shim.ctx.cluster();
        Cluster c2 = cluster.node("n2").shim.ctx.cluster();
        int onN1 = 0;
        for (int i = 0; i < 1000; i++) {
            String u = "user" + i;
            assertEquals(c1.homeOf(u), c2.homeOf(u));
            if ("n1".equals(c1.homeOf(u))) {
                onN1++;
            }
        }
        assertTrue(onN1 > 400 && onN1 < 600, "roughly even split: " + onN1);
    }

    @Test
    void singleNodeModeIsUnchanged() throws Exception {
        Flow flow = new Flow();
        assertNull(flow.shim.ctx.cluster());
        String handle = flow.signHandle("judy");
        assertFalse(handle.contains("."), "no node prefix on a single node");
        Resp r = new Resp();
        new ClusterRoutingFilter(flow.shim.ctx).doFilter(
                new Req().post("/oauth/sign").header(Cluster.H_FROM, "n1").build(), r.response,
                (q, s) -> ((javax.servlet.http.HttpServletResponse) s).setStatus(299));
        assertEquals(299, r.status, "pass-through, even with peer headers present");
    }
}
