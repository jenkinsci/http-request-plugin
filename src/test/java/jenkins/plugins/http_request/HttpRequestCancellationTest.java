package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Result;
import hudson.model.Slave;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.List;
import jenkins.plugins.http_request.auth.FormAuthentication;
import jenkins.plugins.http_request.util.RequestAction;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpRequestCancellationTest extends HttpRequestTestBase {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(100)
    void timeoutClosesConnectionWhileWaitingForHeaders(boolean remote) throws Exception {
        assertTimeoutClosesConnection(remote, false, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(100)
    void timeoutClosesConnectionWhileReadingBody(boolean remote) throws Exception {
        assertTimeoutClosesConnection(remote, true, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(100)
    void timeoutClosesConnectionDuringFormAuthentication(boolean remote) throws Exception {
        assertTimeoutClosesConnection(remote, false, true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(100)
    void timeoutClosesConnectionWhileReadingFormAuthenticationBody(boolean remote) throws Exception {
        assertTimeoutClosesConnection(remote, true, true);
    }

    private void assertTimeoutClosesConnection(boolean remote, boolean sendIncompleteResponse,
                                               boolean formAuthentication) throws Exception {
        Slave agent = remote ? j.createOnlineSlave() : null;
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(30_000);
            String address = "http://127.0.0.1:" + server.getLocalPort();
            if (formAuthentication) {
                RequestAction action = new RequestAction(new URL(address + "/login"), HttpMode.GET, null, List.of());
                HttpRequestGlobalConfig.get().setFormAuthentications(List.of(
                        new FormAuthentication("form-login", List.of(action))));
            }
            String request = "httpRequest url: '" + address + "/target', timeout: 0"
                    + (formAuthentication ? ", authentication: 'form-login'" : "");
            String script = "timeout(time: 12, unit: 'SECONDS') {\n" + request + "\n}";
            if (agent != null) {
                script = "node('" + agent.getNodeName() + "') {\n" + script + "\n}";
            }

            WorkflowJob job = j.createProject(WorkflowJob.class);
            job.setDefinition(new CpsFlowDefinition(script, true));
            var scheduled = job.scheduleBuild2(0);
            assertNotNull(scheduled);
            var run = scheduled.waitForStart();
            boolean socketClosed;
            try (var socket = server.accept()) {
                socket.setSoTimeout(5_000);
                var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
                String expectedPath = formAuthentication ? "/login" : "/target";
                assertTrue(input.readLine().startsWith("GET " + expectedPath + " "));
                for (String line = input.readLine(); line != null && !line.isEmpty(); line = input.readLine()) {
                    // Consume the headers before waiting or sending an unfinished response.
                }
                if (sendIncompleteResponse) {
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                            + "5\r\nfirst\r\n").getBytes(US_ASCII));
                    socket.getOutputStream().flush();
                }
                j.waitForMessage("Cancelling nested steps due to timeout", run);
                try {
                    assertEquals(-1, input.read());
                    socketClosed = true;
                } catch (SocketTimeoutException stillOpen) {
                    socketClosed = false;
                } catch (SocketException disconnected) {
                    socketClosed = true;
                }
            }

            j.assertBuildStatus(Result.ABORTED, scheduled.get(30, SECONDS));
            if (agent != null) {
                assertTrue(agent.toComputer().isOnline(), "Cancellation must leave the build agent online");
            }
            assertTrue(socketClosed, "The HTTP socket must close promptly after the Pipeline times out");
            if (formAuthentication) {
                server.setSoTimeout(300);
                assertThrows(SocketTimeoutException.class, () -> {
                    try (var ignored = server.accept()) {
                        // The target request must not be issued after cancelling authentication.
                    }
                });
            }
        }
    }
}
