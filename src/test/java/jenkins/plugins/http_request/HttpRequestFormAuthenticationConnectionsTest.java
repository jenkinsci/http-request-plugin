package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.plugins.http_request.auth.FormAuthentication;
import jenkins.plugins.http_request.util.RequestAction;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class HttpRequestFormAuthenticationConnectionsTest extends HttpRequestTestBase {
    @Test
    @Timeout(80)
    void releasesConnectionsBetweenFormActionsAndRetainsCookies() throws Exception {
        AtomicInteger loginRequests = new AtomicInteger();
        Set<SocketAddress> connections = ConcurrentHashMap.newKeySet();
        registerHandler("/login", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                int action = loginRequests.incrementAndGet();
                connections.add(request.getConnectionMetaData().getRemoteSocketAddress());
                if (action > 1) {
                    assertEquals("audit-session=" + (action - 1), request.getHeaders().get("Cookie"));
                }
                response.getHeaders().add("Set-Cookie", "audit-session=" + action + "; Path=/");
                return okText(response, "login response with a body", callback);
            }
        });
        registerHandler("/target", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                connections.add(request.getConnectionMetaData().getRemoteSocketAddress());
                assertEquals("audit-session=5", request.getHeaders().get("Cookie"));
                return okText(response, "final response", callback);
            }
        });
        RequestAction action = new RequestAction(new URL(baseURL() + "/login"), HttpMode.GET, null, List.of());
        HttpRequestGlobalConfig.get().setFormAuthentications(List.of(
                new FormAuthentication("form-login", Collections.nCopies(5, action))));

        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def response = httpRequest url: '%s/target', authentication: 'form-login', timeout: 2
                echo(response.content)
                """.formatted(baseURL()), true));
        var run = job.scheduleBuild2(0).get(40, SECONDS);
        assertEquals(5, loginRequests.get());
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("final response", run);
        assertEquals(1, connections.size(), "The login actions and final request must reuse the connection");
    }

    @Test
    @Timeout(80)
    void rejectedAuthenticationClosesAnUnfinishedResponse() throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(30_000);
            String address = "http://127.0.0.1:" + server.getLocalPort();
            RequestAction action = new RequestAction(new URL(address + "/login"), HttpMode.GET, null, List.of());
            HttpRequestGlobalConfig.get().setFormAuthentications(List.of(
                    new FormAuthentication("form-login", List.of(action))));

            WorkflowJob job = j.createProject(WorkflowJob.class);
            job.setDefinition(new CpsFlowDefinition("""
                    httpRequest url: '%s/target', authentication: 'form-login', timeout: 0
                    """.formatted(address), true));
            var scheduled = job.scheduleBuild2(0);
            assertNotNull(scheduled);
            try (var socket = server.accept()) {
                socket.setSoTimeout(5_000);
                var request = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
                assertTrue(request.readLine().startsWith("GET /login "));
                for (String line = request.readLine(); line != null && !line.isEmpty(); line = request.readLine()) {
                    // Consume all request headers before sending the unfinished response.
                }
                var output = socket.getOutputStream();
                output.write(("HTTP/1.1 401 Unauthorized\r\nTransfer-Encoding: chunked\r\n\r\n"
                        + "5\r\nfirst\r\n").getBytes(US_ASCII));
                output.flush();

                boolean closed;
                try {
                    closed = request.read() == -1;
                } catch (SocketTimeoutException stillOpen) {
                    closed = false;
                } catch (SocketException disconnected) {
                    closed = true;
                }
                assertTrue(closed, "Rejected form authentication left the HTTP connection open");
                var run = scheduled.get(20, SECONDS);
                j.assertBuildStatus(Result.FAILURE, run);
                j.assertLogContains("Error doing authentication", run);
            }
        }
    }
}
