package jenkins.plugins.http_request.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.utils.URIUtils;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.Test;

class EnvironmentProxyRoutePlannerTest {

    private static final HttpHost HTTP_PROXY = new HttpHost("http", "http-proxy.example", 8080);
    private static final HttpHost HTTPS_PROXY = new HttpHost("http", "https-proxy.example", 8443);
    private static final HttpHost JVM_PROXY = new HttpHost("http", "jvm-proxy.example", 8888);

    @Test
    void choosesTheProxyForTheTargetSchemeAndPrefersUppercase() throws Exception {
        EnvironmentProxyRoutePlanner planner = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", " http://http-proxy.example:8080 ", "http_proxy", "lowercase.example:8080",
                        "HTTPS_PROXY", " ", "https_proxy", "https-proxy.example:8443"),
                jvmProxySelector());

        assertEquals(HTTP_PROXY, proxyFor(planner, "http://service.example"));
        assertEquals(HTTPS_PROXY, proxyFor(planner, "https://service.example"));
    }

    @Test
    void noProxyMatchesNamesOnLabelBoundariesAndIpLiterals() throws Exception {
        EnvironmentProxyRoutePlanner planner = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", "http-proxy.example:8080",
                        "no_proxy", " LOCALHOST, .Internal.Example, 127.0.0.1, [::1] "),
                jvmProxySelector());

        assertNull(proxyFor(planner, "http://localhost"));
        assertNull(proxyFor(planner, "http://internal.example"));
        assertNull(proxyFor(planner, "http://sub.internal.example."));
        assertNull(proxyFor(planner, "http://127.0.0.1"));
        assertNull(proxyFor(planner, "http://[::1]"));
        assertEquals(HTTP_PROXY, proxyFor(planner, "http://notinternal.example"));
        assertEquals(HTTP_PROXY, proxyFor(planner, "http://127.0.0.2"));
    }

    @Test
    void noProxyCanMatchAPortOrBypassEveryDestination() throws Exception {
        EnvironmentProxyRoutePlanner planner = new EnvironmentProxyRoutePlanner(
                Map.of("NO_PROXY", "internal.example:443, [::1]:8080", "no_proxy", "*"), jvmProxySelector());

        assertNull(proxyFor(planner, "https://internal.example"));
        assertNull(proxyFor(planner, "http://[::1]:8080"));
        assertEquals(JVM_PROXY, proxyFor(planner, "http://internal.example"));
        assertEquals(JVM_PROXY, proxyFor(planner, "http://[::1]"));

        EnvironmentProxyRoutePlanner wildcard = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", "http-proxy.example:8080", "NO_PROXY", "*"), jvmProxySelector());
        assertNull(proxyFor(wildcard, "http://service.example"));
    }

    @Test
    void noProxyMatchesEquivalentIpv6AddressesAtTheConfiguredPort() throws Exception {
        EnvironmentProxyRoutePlanner planner = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", "http-proxy.example:8080", "NO_PROXY", "[0:0:0:0:0:0:0:1]:8080"), null);

        assertNull(proxyFor(planner, "http://[::1]:8080"));
        assertEquals(HTTP_PROXY, proxyFor(planner, "http://[::1]:8081"));
        assertEquals(HTTP_PROXY, proxyFor(planner, "http://[::2]:8080"));
    }

    @Test
    void noProxyMatchesEquivalentIpv4MappedIpv6AddressesAtTheConfiguredPort() throws Exception {
        EnvironmentProxyRoutePlanner planner = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", "http-proxy.example:8080", "NO_PROXY", "[::ffff:192.0.2.1]:8080"), null);

        assertNull(proxyFor(planner, "http://[::ffff:c000:201]:8080"));
        assertNull(proxyFor(planner, "http://[0:0:0:0:0:ffff:c000:201]:8080"));
        assertNull(proxyFor(planner, "http://[0:0:0:0:0:ffff:192.0.2.1]:8080"));
        assertEquals(HTTP_PROXY, proxyFor(planner, "http://[::ffff:c000:201]:8081"));
        assertEquals(HTTP_PROXY, proxyFor(planner, "http://[::ffff:c000:202]:8080"));
    }

    @Test
    void noProxyKeepsIpv4AndIpv4MappedIpv6AddressesDistinct() throws Exception {
        EnvironmentProxyRoutePlanner ipv4Bypass = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", "http-proxy.example:8080", "NO_PROXY", "192.0.2.1"), null);
        EnvironmentProxyRoutePlanner mappedBypass = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", "http-proxy.example:8080", "NO_PROXY", "[::ffff:192.0.2.1]"), null);

        assertEquals(HTTP_PROXY, proxyFor(ipv4Bypass, "http://[::ffff:192.0.2.1]"));
        assertEquals(HTTP_PROXY, proxyFor(mappedBypass, "http://192.0.2.1"));
    }

    @Test
    void fallsBackToJvmProxyOnlyWhenConfigured() throws Exception {
        Map<String, String> environment = Map.of("HTTP_PROXY", "http-proxy.example:8080");

        assertEquals(JVM_PROXY, proxyFor(new EnvironmentProxyRoutePlanner(environment, jvmProxySelector()),
                "https://service.example"));
        assertNull(proxyFor(new EnvironmentProxyRoutePlanner(environment, null), "https://service.example"));
    }

    @Test
    void reportsInvalidProxyWithoutPrintingItsContents() {
        EnvironmentProxyRoutePlanner planner = new EnvironmentProxyRoutePlanner(
                Map.of("HTTP_PROXY", "http://user:example-password@http-proxy.example:8080"), jvmProxySelector());

        HttpException failure = assertThrows(HttpException.class, () -> proxyFor(planner, "http://service.example"));
        assertEquals("Invalid HTTP proxy address in HTTP_PROXY", failure.getMessage());
        assertNull(failure.getCause());
    }

    private static HttpHost proxyFor(EnvironmentProxyRoutePlanner planner, String target) throws HttpException {
        // Use the same host extraction as HttpClientUtil.execute for IPv6 literals.
        HttpHost host = URIUtils.extractHost(URI.create(target));
        return planner.determineRoute(host, HttpClientContext.create()).getProxyHost();
    }

    private static ProxySelector jvmProxySelector() {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return List.of(new Proxy(Proxy.Type.HTTP,
                        InetSocketAddress.createUnresolved(JVM_PROXY.getHostName(), JVM_PROXY.getPort())));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException failure) {
                throw new AssertionError(failure);
            }
        };
    }
}
