package duoshim.cluster;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Optional active-active cluster settings ({@code cluster.*}). Absent unless at least one
 * {@code cluster.*} key is set; then {@code cluster.nodeId}, {@code cluster.peers} and
 * {@code cluster.secret} are all required.
 */
public final class ClusterConfig {

    /** Node ids are short and safe to put in keys, URLs and log lines. */
    public static final Pattern NODE_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    static final int MIN_SECRET_LENGTH = 32;
    static final int DEFAULT_TIMEOUT_SECONDS = 20;
    static final int MIN_TIMEOUT_SECONDS = 5;
    static final int MAX_TIMEOUT_SECONDS = 30;

    private final String nodeId;
    private final Map<String, URI> nodes;
    private final String secret;
    private final Duration timeout;
    private final Path trustStore;
    private final String trustStorePassword;

    private ClusterConfig(String nodeId, Map<String, URI> nodes, String secret, Duration timeout,
                          Path trustStore, String trustStorePassword) {
        this.nodeId = nodeId;
        this.nodes = Collections.unmodifiableMap(nodes);
        this.secret = secret;
        this.timeout = timeout;
        this.trustStore = trustStore;
        this.trustStorePassword = trustStorePassword;
    }

    /** Builds a configuration directly (tests). Values are not validated here. */
    public static ClusterConfig of(String nodeId, Map<String, URI> nodes, String secret) {
        return new ClusterConfig(nodeId, new LinkedHashMap<>(nodes), secret,
                Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS), null, null);
    }

    /**
     * Reads the {@code cluster.*} keys. Returns null when none is set (single-node mode).
     * Problems are added to {@code problems}; the caller reports them all at once.
     */
    public static ClusterConfig parse(Properties p, List<String> problems) {
        boolean any = p.stringPropertyNames().stream().anyMatch(k -> k.startsWith("cluster."));
        if (!any) {
            return null;
        }
        String nodeId = trimmed(p, "cluster.nodeId");
        String peers = trimmed(p, "cluster.peers");
        String secret = trimmed(p, "cluster.secret");
        int before = problems.size();

        if (nodeId == null) {
            problems.add("missing required key 'cluster.nodeId' (cluster mode is on because a cluster.* key is set)");
        } else if (!NODE_ID.matcher(nodeId).matches()) {
            problems.add("cluster.nodeId must be 1 to 32 lower-case letters, digits or '-', starting with a letter or digit");
        }

        Map<String, URI> nodes = new LinkedHashMap<>();
        if (peers == null) {
            problems.add("missing required key 'cluster.peers' (cluster mode is on because a cluster.* key is set)");
        } else {
            for (String entry : peers.split(",")) {
                String e = entry.trim();
                if (e.isEmpty()) {
                    continue;
                }
                int eq = e.indexOf('=');
                if (eq <= 0) {
                    problems.add("cluster.peers entry '" + e + "' must be <nodeId>=https://<host>[:port]/<context>");
                    continue;
                }
                String id = e.substring(0, eq).trim();
                String url = e.substring(eq + 1).trim();
                if (!NODE_ID.matcher(id).matches()) {
                    problems.add("cluster.peers node id '" + id + "' is not a valid node id");
                    continue;
                }
                if (nodes.containsKey(id)) {
                    problems.add("cluster.peers lists node '" + id + "' more than once");
                    continue;
                }
                URI uri = peerUri(id, url, problems);
                if (uri != null) {
                    nodes.put(id, uri);
                }
            }
            if (nodes.size() < 2 && problems.size() == before) {
                problems.add("cluster.peers must list at least two nodes, including this one");
            }
            if (nodeId != null && !nodes.isEmpty() && !nodes.containsKey(nodeId) && problems.size() == before) {
                problems.add("cluster.peers must include this node (cluster.nodeId=" + nodeId + ")");
            }
        }

        if (secret == null) {
            problems.add("missing required key 'cluster.secret' (cluster mode is on because a cluster.* key is set)");
        } else if (secret.length() < MIN_SECRET_LENGTH) {
            problems.add("cluster.secret must be at least " + MIN_SECRET_LENGTH + " characters (use a long random value)");
        }

        int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        String t = trimmed(p, "cluster.timeoutSeconds");
        if (t != null) {
            try {
                timeoutSeconds = Integer.parseInt(t);
                if (timeoutSeconds < MIN_TIMEOUT_SECONDS || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
                    problems.add("cluster.timeoutSeconds must be between " + MIN_TIMEOUT_SECONDS + " and " + MAX_TIMEOUT_SECONDS);
                }
            } catch (NumberFormatException ex) {
                problems.add("cluster.timeoutSeconds must be a whole number");
            }
        }

        Path trustStore = null;
        String ts = trimmed(p, "cluster.trustStore");
        if (ts != null) {
            trustStore = Path.of(ts);
            if (!trustStore.isAbsolute() || !Files.isRegularFile(trustStore) || !Files.isReadable(trustStore)) {
                problems.add("cluster.trustStore must be an absolute path to a readable file");
            }
        }
        String tsPassword = trimmed(p, "cluster.trustStorePassword");

        return new ClusterConfig(nodeId, nodes, secret, Duration.ofSeconds(timeoutSeconds), trustStore, tsPassword);
    }

    private static URI peerUri(String id, String url, List<String> problems) {
        try {
            URI uri = new URI(url);
            boolean https = "https".equals(uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT));
            if (!https || uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getRawUserInfo() != null) {
                problems.add("cluster.peers URL for node '" + id + "' must be https://<host>[:port]/<context>, without query, fragment or user info");
                return null;
            }
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            return new URI(uri.getScheme().toLowerCase(Locale.ROOT), null, uri.getHost(), uri.getPort(), path, null, null);
        } catch (URISyntaxException e) {
            problems.add("cluster.peers URL for node '" + id + "' is not a valid URL: " + e.getMessage());
            return null;
        }
    }

    private static String trimmed(Properties p, String key) {
        String v = p.getProperty(key);
        if (v == null) {
            return null;
        }
        v = v.trim();
        return v.isEmpty() ? null : v;
    }

    /** This node's id. */
    public String nodeId() { return nodeId; }

    /** Every node in the cluster, this one included: id to base URL (scheme, host, port, context path). */
    public Map<String, URI> nodes() { return nodes; }

    /** Shared secret that authenticates requests forwarded between nodes. */
    public String secret() { return secret; }

    /** Time allowed for a forwarded request, end to end (it may include a call to Duo). */
    public Duration timeout() { return timeout; }

    /** Optional trust store for the peers' TLS certificates; null uses the JVM default. */
    public Path trustStore() { return trustStore; }

    public String trustStorePassword() { return trustStorePassword; }

    /** Safe summary for the startup log: no secret. */
    @Override
    public String toString() {
        return "cluster.nodeId=" + nodeId + ", cluster.peers=" + nodes + ", cluster.timeoutSeconds=" + timeout.toSeconds()
                + (trustStore == null ? "" : ", cluster.trustStore=" + trustStore);
    }
}
