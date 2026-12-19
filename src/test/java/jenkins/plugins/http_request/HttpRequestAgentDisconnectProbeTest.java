package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Slave;
import hudson.remoting.Channel;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Objects;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.InboundAgentExtension;

class HttpRequestAgentDisconnectProbeTest extends HttpRequestTestBase {
    private static final String AGENT_NAME = "disconnect-probe-agent";
    private static final String READY = "Controller retained the response";
    private static final String CONTINUE = "allow-response-metadata";

    @RegisterExtension
    final InboundAgentExtension agents = new InboundAgentExtension();

    @Test
    @Timeout(150)
    void disconnectClosesTheHttpSocketAndPipelineKeepsMetadata() throws Exception {
        Slave agent = agents.createAgent(j, InboundAgentExtension.Options.newBuilder()
                .name(AGENT_NAME).label(AGENT_NAME).webSocket().build());
        Channel channel = assertInstanceOf(Channel.class, Objects.requireNonNull(agent.toComputer()).getChannel());

        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(30_000);

            WorkflowJob job = j.createProject(WorkflowJob.class);
            job.setDefinition(new CpsFlowDefinition("""
                    def response
                    node('%s') {
                        response = httpRequest url: 'http://127.0.0.1:%d', responseHandle: 'LEAVE_OPEN'
                    }
                    node('%s') {
                        echo('%s')
                        timeout(time: 60, unit: 'SECONDS') {
                            waitUntil { fileExists('%s') }
                        }
                        echo('Status after agent disconnect: ' + response.status)
                        echo('Header after agent disconnect: ' + response.headers['X-Disconnect-Probe'][0])
                        response.close()
                        response.close()
                        echo('Response closed twice after agent disconnect')
                    }
                    """.formatted(AGENT_NAME, server.getLocalPort(), j.jenkins.getSelfLabel().getName(),
                            READY, CONTINUE), true));

            var scheduled = job.scheduleBuild2(0);
            assertNotNull(scheduled);
            var run = scheduled.waitForStart();
            try (var socket = server.accept()) {
                socket.setSoTimeout(10_000);
                var request = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
                assertNotNull(request.readLine(), "The agent must send a request before disconnecting");
                for (String line = request.readLine(); line != null && !line.isEmpty(); line = request.readLine()) {
                    // Consume the request headers before sending an unfinished response.
                }
                var output = socket.getOutputStream();
                output.write(("HTTP/1.1 202 Accepted\r\nTransfer-Encoding: chunked\r\n"
                        + "Content-Type: text/plain\r\nX-Disconnect-Probe: retained\r\n\r\n"
                        + "5\r\nfirst\r\n").getBytes(US_ASCII));
                output.flush();

                j.waitForMessage(READY, run);
                assertTrue(agents.isAlive(AGENT_NAME), "The inbound agent process must start alive");
                socket.setSoTimeout(300);
                assertThrows(SocketTimeoutException.class, request::read,
                        "The unfinished HTTP connection must still be open before disconnecting");

                channel.close();
                channel.join(10_000);
                assertTrue(channel.isInClosed() && channel.isOutClosed(), "The original channel must close");
                socket.setSoTimeout(15_000);
                boolean socketClosed;
                try {
                    int result = request.read();
                    assertEquals(-1, result, "The agent must not send more HTTP request data");
                    socketClosed = true;
                } catch (SocketTimeoutException stillOpen) {
                    socketClosed = false;
                } catch (SocketException disconnected) {
                    // Closing with unread data can produce a connection reset instead of EOF.
                    socketClosed = true;
                }
                assertTrue(agents.isAlive(AGENT_NAME), "The inbound agent process must survive the socket check");
                var controllerWorkspace = Objects.requireNonNull(j.jenkins.getWorkspaceFor(job));
                controllerWorkspace.child(CONTINUE).write("", "UTF-8");

                j.assertBuildStatusSuccess(scheduled.get(30, SECONDS));
                j.assertLogContains("Status after agent disconnect: 202", run);
                j.assertLogContains("Header after agent disconnect: retained", run);
                j.assertLogContains("Response closed twice after agent disconnect", run);
                assertTrue(agents.isAlive(AGENT_NAME), "The agent JVM must remain alive through the metadata assertions");
                System.out.println("The agent process survived and Pipeline read status 202 and X-Disconnect-Probe: retained.");
                assertTrue(socketClosed, "The HTTP socket stayed open for 15 seconds after the Remoting channel closed");
            }
        }
    }
}
