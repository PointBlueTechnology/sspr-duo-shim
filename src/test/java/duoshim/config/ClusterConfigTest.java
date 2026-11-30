package duoshim.config;

import duoshim.cluster.ClusterConfig;
import duoshim.testsupport.TestShim;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ClusterConfigTest {

    private static final String SECRET = "a-cluster-secret-that-is-long-enough-123";

    private static Properties cluster(String nodeId, String peers, String secret) {
        Properties p = TestShim.baseProperties();
        if (nodeId != null) {
            p.setProperty("cluster.nodeId", nodeId);
        }
        if (peers != null) {
            p.setProperty("cluster.peers", peers);
        }
        if (secret != null) {
            p.setProperty("cluster.secret", secret);
        }
        return p;
    }

    private static String problems(Properties p) {
        ConfigException e = assertThrows(ConfigException.class, () -> ShimConfig.fromProperties(p));
        return e.getMessage();
    }

    @Test
    void offWithoutClusterKeys() throws Exception {
        assertNull(ShimConfig.fromProperties(TestShim.baseProperties()).cluster());
    }

    @Test
    void validClusterParses() throws Exception {
        ShimConfig c = ShimConfig.fromProperties(cluster("n1",
                "n1=https://sspr1.example.test:8443/duoshim/, n2 = https://sspr2.example.test:8443/duoshim", SECRET));
        ClusterConfig cc = c.cluster();
        assertEquals("n1", cc.nodeId());
        assertEquals(URI.create("https://sspr1.example.test:8443/duoshim"), cc.nodes().get("n1"), "trailing slash removed");
        assertEquals(2, cc.nodes().size());
        assertFalse(c.toString().contains(SECRET), "secret never logged");
        assertTrue(c.toString().contains("cluster.nodeId=n1"));
    }

    @Test
    void anyClusterKeyRequiresTheRest() {
        Properties p = TestShim.baseProperties();
        p.setProperty("cluster.timeoutSeconds", "30");
        String msg = problems(p);
        assertTrue(msg.contains("cluster.nodeId"));
        assertTrue(msg.contains("cluster.peers"));
        assertTrue(msg.contains("cluster.secret"));
    }

    @Test
    void rejectsBadValues() {
        String peers = "n1=https://a.example.test/duoshim,n2=https://b.example.test/duoshim";
        assertTrue(problems(cluster("N1!", peers, SECRET)).contains("cluster.nodeId must be"));
        assertTrue(problems(cluster("n3", peers, SECRET)).contains("must include this node"));
        assertTrue(problems(cluster("n1", "n1=https://a.example.test/duoshim", SECRET)).contains("at least two nodes"));
        assertTrue(problems(cluster("n1", "n1=http://a.example.test/duoshim,n2=https://b.example.test/duoshim", SECRET))
                .contains("must be https"));
        assertTrue(problems(cluster("n1", "n1=https://a.example.test/duoshim?x=1,n2=https://b.example.test/duoshim", SECRET))
                .contains("without query"));
        assertTrue(problems(cluster("n1", "n1=https://a.example.test/duoshim,n1=https://b.example.test/duoshim", SECRET))
                .contains("more than once"));
        assertTrue(problems(cluster("n1", "n1https://a.example.test", SECRET)).contains("must be <nodeId>="));
        assertTrue(problems(cluster("n1", peers, "short")).contains("at least 32"));
        Properties slow = cluster("n1", peers, SECRET);
        slow.setProperty("cluster.timeoutSeconds", "31");
        assertTrue(problems(slow).contains("between 5 and 30"));
    }

    @Test
    void secretMustDifferFromClientSecrets() {
        Properties p = cluster("n1", "n1=https://a.example.test/duoshim,n2=https://b.example.test/duoshim", "x");
        String longSspr = "sspr-secret-that-is-at-least-32-characters";
        p.setProperty("sspr.clientSecret", longSspr);
        p.setProperty("cluster.secret", longSspr);
        assertTrue(problems(p).contains("cluster.secret must be its own value"));
    }

    @Test
    void trustStoreMustExist() {
        Properties p = cluster("n1", "n1=https://a.example.test/duoshim,n2=https://b.example.test/duoshim", SECRET);
        p.setProperty("cluster.trustStore", "/no/such/truststore.p12");
        assertTrue(problems(p).contains("cluster.trustStore"));
    }
}
