package duoshim.cluster;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Active-active cluster without shared storage: every handle, transaction, code and token lives
 * only on the node that created it, and its key starts with that node's id ({@code n1.…}).
 * A node that receives a request for a key it doesn't own forwards the request to the owner,
 * which handles it as if the browser or SSPR had called it directly.
 *
 * <p>/oauth/sign is routed by username instead (rendezvous hashing over the node ids), so all of
 * one user's attempts land on the same "home" node and the per-username rate limits hold across
 * the whole cluster.
 *
 * <p>Forwarded requests are authenticated with HMAC-SHA256 under {@code cluster.secret}. The
 * signature covers the sender, the intended receiver, a timestamp, a random nonce, the method and path, every
 * parameter, the Authorization header, the transaction cookie and the original client address.
 * Each signature is accepted once: a repeat within its validity window is refused.
 */
public final class Cluster {

    public static final String H_FROM = "X-Duoshim-Peer-From";
    public static final String H_TO = "X-Duoshim-Peer-To";
    public static final String H_TIME = "X-Duoshim-Peer-Time";
    /** Random per forwarded request, so two identical requests in one second still differ. */
    public static final String H_NONCE = "X-Duoshim-Peer-Nonce";
    public static final String H_CLIENT = "X-Duoshim-Peer-Client";
    public static final String H_SIGNATURE = "X-Duoshim-Peer-Signature";

    /** How far a forwarded request's timestamp may be from this node's clock. */
    public static final Duration MAX_SKEW = Duration.ofSeconds(60);

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    /** What follows the node prefix in every key: 256 bits, base64url without padding. */
    private static final Pattern KEY_BODY = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final ClusterConfig config;
    private final Clock clock;
    private final byte[] key;
    /** Signatures already accepted, until they could no longer pass the time check. */
    private final ConcurrentHashMap<String, Instant> seen = new ConcurrentHashMap<>();

    public Cluster(ClusterConfig config, Clock clock) {
        this.config = Objects.requireNonNull(config);
        this.clock = Objects.requireNonNull(clock);
        this.key = config.secret().getBytes(StandardCharsets.UTF_8);
    }

    public String nodeId() {
        return config.nodeId();
    }

    public ClusterConfig config() {
        return config;
    }

    /** Prefix for every key this node issues. */
    public String keyPrefix() {
        return config.nodeId() + ".";
    }

    public boolean isSelf(String nodeId) {
        return config.nodeId().equals(nodeId);
    }

    public URI baseUri(String nodeId) {
        return config.nodes().get(nodeId);
    }

    /**
     * The node that issued this key, or null if it isn't shaped like one of the shim's keys or
     * names no known node. Malformed values are handled (and rejected) locally, never forwarded.
     */
    public String ownerOf(String key) {
        if (key == null) {
            return null;
        }
        int dot = key.indexOf('.');
        if (dot <= 0 || dot > 32 || !KEY_BODY.matcher(key.substring(dot + 1)).matches()) {
            return null;
        }
        String id = key.substring(0, dot);
        return config.nodes().containsKey(id) ? id : null;
    }

    /**
     * The node that handles /oauth/sign for this (normalised) username: the node with the highest
     * SHA-256(nodeId, user) score. Every node computes the same answer from the same node list,
     * and adding or removing a node moves only the users whose top score changes.
     */
    public String homeOf(String userKey) {
        String best = null;
        byte[] bestScore = null;
        for (String id : config.nodes().keySet()) {
            byte[] score = sha256(id + "\n" + userKey);
            if (bestScore == null || compareUnsigned(score, bestScore) > 0) {
                best = id;
                bestScore = score;
            }
        }
        return best;
    }

    /** Headers that authenticate a request this node forwards to {@code to}. */
    public Map<String, String> signedHeaders(String to, String method, String path, Map<String, String[]> params,
                                             String authorization, String txnCookie, String clientIp) {
        String time = Long.toString(clock.instant().getEpochSecond());
        String from = config.nodeId();
        Map<String, String> h = new LinkedHashMap<>();
        h.put(H_FROM, from);
        h.put(H_TO, to);
        String nonce = duoshim.store.Secrets.newToken();
        h.put(H_TIME, time);
        h.put(H_NONCE, nonce);
        h.put(H_CLIENT, clientIp);
        h.put(H_SIGNATURE, sign(canonical(from, to, time, nonce, method, path, params, authorization, txnCookie, clientIp)));
        return h;
    }

    /**
     * Checks a forwarded request. Returns null when it is authentic and meant for this node,
     * otherwise a short reason for the audit log.
     */
    public String verify(String from, String to, String time, String nonce, String clientIp, String signature,
                         String method, String path, Map<String, String[]> params,
                         String authorization, String txnCookie) {
        if (from == null || to == null || time == null || nonce == null || clientIp == null || signature == null) {
            return "peer_headers_incomplete";
        }
        if (!config.nodes().containsKey(from) || isSelf(from)) {
            return "peer_unknown";
        }
        if (!isSelf(to)) {
            return "peer_wrong_target";
        }
        long seconds;
        try {
            seconds = Long.parseLong(time);
        } catch (NumberFormatException e) {
            return "peer_bad_time";
        }
        if (Math.abs(clock.instant().getEpochSecond() - seconds) > MAX_SKEW.toSeconds()) {
            return "peer_stale";
        }
        String expected = sign(canonical(from, to, time, nonce, method, path, params, authorization, txnCookie, clientIp));
        byte[] a = signature.getBytes(StandardCharsets.UTF_8);
        byte[] b = expected.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(a, b)) {
            return "peer_bad_signature";
        }
        // Accept each signature once. It passes the time check only until time + MAX_SKEW, so it
        // needs remembering just that long (at most two minutes after it arrives).
        Instant keepUntil = Instant.ofEpochSecond(seconds).plus(MAX_SKEW).plusSeconds(1);
        return seen.putIfAbsent(expected, keepUntil) == null ? null : "peer_replayed";
    }

    /** Forgets signatures that can no longer pass the time check. */
    public void sweep() {
        Instant now = clock.instant();
        seen.values().removeIf(until -> !now.isBefore(until));
    }

    int rememberedSignatures() {
        return seen.size();
    }

    /**
     * Parameters as application/x-www-form-urlencoded, sorted by name. Used both as the body of a
     * forwarded request and inside the signed text, so both sides compute it the same way.
     */
    public static String formEncode(Map<String, String[]> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String[]> e : new TreeMap<>(params).entrySet()) {
            String[] values = e.getValue() == null || e.getValue().length == 0 ? new String[]{""} : e.getValue();
            for (String v : values) {
                if (sb.length() > 0) {
                    sb.append('&');
                }
                sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8));
            }
        }
        return sb.toString();
    }

    static String canonical(String from, String to, String time, String nonce, String method, String path,
                            Map<String, String[]> params, String authorization, String txnCookie, String clientIp) {
        // Each variable field is length-prefixed, so no value can shift text into its neighbour.
        StringBuilder sb = new StringBuilder("duoshim-peer-v1");
        for (String f : new String[]{from, to, time, nonce, method, path, formEncode(params), authorization, txnCookie, clientIp}) {
            String v = f == null ? "" : f;
            sb.append('\n').append(f == null ? -1 : v.length()).append(':').append(v);
        }
        return sb.toString();
    }

    private String sign(String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return B64URL.encodeToString(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 not available", e);
        }
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static int compareUnsigned(byte[] a, byte[] b) {
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            int c = Integer.compare(a[i] & 0xff, b[i] & 0xff);
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.length, b.length);
    }
}
