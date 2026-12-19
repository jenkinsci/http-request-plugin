package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.domains.HostnameSpecification;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestAuthenticatedConnectTest extends HttpRequestTestBase {

    private static final String HOST = "127.0.0.1";
    private static final String ORIGIN_HOST = "localhost";
    private static final String PROXY_USER = "test-proxy-user";
    private static final String PROXY_PASSWORD = "test-proxy-password";
    private static final String HTTPS_RESPONSE = "response-from-local-tls-origin";

    @Issue("JENKINS-64397")
    @Test
    @Timeout(240)
    void pipelineAuthenticatesConnectWithProxyDomainCredentialsAndReachesHttpsOrigin() throws Exception {
        InetAddress address = InetAddress.getByName(HOST);
        HttpsServer origin = HttpsServer.create(new InetSocketAddress(address, 0), 0);
        ExecutorService proxyThreads = Executors.newCachedThreadPool();
        AtomicReference<String> originRequest = new AtomicReference<>();
        AtomicReference<String> originProxyAuthorization = new AtomicReference<>();

        origin.setHttpsConfigurator(new HttpsConfigurator(testSslContext()));
        origin.createContext("/through-proxy", exchange -> {
            try (exchange) {
                originRequest.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
                originProxyAuthorization.set(exchange.getRequestHeaders().getFirst("Proxy-Authorization"));
                byte[] body = HTTPS_RESPONSE.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Connection", "close");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        origin.start();

        try (ServerSocket proxy = new ServerSocket(0, 10, address)) {
            proxy.setSoTimeout(20_000);
            int originPort = origin.getAddress().getPort();
            String authority = ORIGIN_HOST + ":" + originPort;
            String expectedAuthorization = "Basic " + Base64.getEncoder().encodeToString(
                    (PROXY_USER + ":" + PROXY_PASSWORD).getBytes(StandardCharsets.UTF_8));
            Domain domain = new Domain("connect-proxy-domain", "", List.of(new HostnameSpecification(HOST, null)));
            Credentials credential = new UsernamePasswordCredentialsImpl(
                    CredentialsScope.GLOBAL, "connect-proxy", "", PROXY_USER, PROXY_PASSWORD);
            SystemCredentialsProvider.getInstance().setDomainCredentialsMap(Map.of(domain, List.of(credential)));

            WorkflowJob project = j.createProject(WorkflowJob.class, "authenticated-connect");
            project.setDefinition(new CpsFlowDefinition(
                    "def response = httpRequest url: 'https://" + authority + "/through-proxy', "
                            + "httpProxy: 'http://" + HOST + ":" + proxy.getLocalPort() + "', "
                            + "proxyAuthentication: 'connect-proxy', ignoreSslErrors: true, timeout: 10\n"
                            + "echo('HTTPS status: ' + response.status)\n"
                            + "echo(response.content)\n", true));

            var tunnel = proxyThreads.submit(() ->
                    serveAuthenticatedTunnel(proxy, address, originPort, expectedAuthorization, proxyThreads));
            var build = project.scheduleBuild2(0).get(60, TimeUnit.SECONDS);
            j.assertBuildStatusSuccess(build);
            j.assertLogContains("HTTPS status: 200", build);
            j.assertLogContains(HTTPS_RESPONSE, build);
            assertEquals(expectedAuthorization, tunnel.get(15, TimeUnit.SECONDS));
            assertEquals("GET /through-proxy", originRequest.get());
            assertNull(originProxyAuthorization.get(), "Proxy credentials must stay at the proxy");
            System.out.println("Verified CONNECT credentials and HTTPS origin GET with status 200");
        } finally {
            origin.stop(0);
            proxyThreads.shutdownNow();
        }
    }

    private static SSLContext testSslContext() throws Exception {
        char[] password = "password".toCharArray();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream data = HttpRequestAuthenticatedConnectTest.class.getResourceAsStream("test.p12")) {
            keyStore.load(data, password);
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    private static String serveAuthenticatedTunnel(
            ServerSocket proxy, InetAddress address, int originPort, String expectedAuthorization,
            ExecutorService proxyThreads) throws IOException {
        String connect = "CONNECT " + ORIGIN_HOST + ":" + originPort + " HTTP/1.1";
        for (int attempts = 0; attempts < 4; attempts++) {
            try (Socket client = proxy.accept()) {
                client.setSoTimeout(12_000);
                InputStream incoming = new BufferedInputStream(client.getInputStream());
                String requestLine = readLine(incoming);
                if (!connect.equals(requestLine)) {
                    throw new IOException("Expected loopback CONNECT, received " + requestLine);
                }
                String authorization = null;
                for (String line = readLine(incoming); !line.isEmpty(); line = readLine(incoming)) {
                    int separator = line.indexOf(':');
                    if (separator >= 0 && line.substring(0, separator).equalsIgnoreCase("Proxy-Authorization")) {
                        authorization = line.substring(separator + 1).trim();
                    }
                }

                if (!expectedAuthorization.equals(authorization)) {
                    System.out.println("CONNECT received without matching credentials; returning HTTP 407");
                    client.getOutputStream().write(
                            ("HTTP/1.1 407 Proxy Authentication Required\r\n"
                                    + "Proxy-Authenticate: Basic realm=\"local-proxy-test\"\r\n"
                                    + "Content-Length: 0\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                    continue;
                }

                System.out.println("CONNECT received with matching proxy credentials; opening local TLS tunnel");
                try (Socket upstream = new Socket(address, originPort)) {
                    upstream.setSoTimeout(12_000);
                    client.getOutputStream().write(
                            "HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    proxyThreads.submit(() -> {
                        incoming.transferTo(upstream.getOutputStream());
                        upstream.shutdownOutput();
                        return null;
                    });
                    upstream.getInputStream().transferTo(client.getOutputStream());
                }
                return authorization;
            }
        }
        throw new IOException("The proxy never received the expected CONNECT credentials");
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int value = input.read(); value != -1; value = input.read()) {
            if (value == '\n') {
                return line.toString(StandardCharsets.ISO_8859_1);
            }
            if (value != '\r') {
                line.write(value);
            }
        }
        throw new EOFException("Incomplete CONNECT request");
    }
}
