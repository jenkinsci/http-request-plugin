package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import hudson.model.Label;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.util.concurrent.CompletableFuture;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;

class HttpRequestStreamingResponseTest extends HttpRequestTestBase {

    @Test
    void discardedResponsesReturnMetadataWithoutAClosedStream() throws Exception {
        registerHandler("/discarded-response", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.getHeaders().put("X-Response-Test", "metadata");
                return okText(response, "known response body", callback);
            }
        });
        j.createOnlineSlave(Label.get("discard-response-agent"));
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def controllerResponse = httpRequest url: '%s/discarded-response', responseHandle: 'NONE'
                assert controllerResponse.status == 200
                assert controllerResponse.headers['X-Response-Test'] == ['metadata']
                assert controllerResponse.content == null
                assert controllerResponse.contentStream == null
                controllerResponse.close()
                node('discard-response-agent') {
                    def agentResponse = httpRequest url: '%s/discarded-response', responseHandle: 'NONE', outputFile: 'response.txt'
                    assert agentResponse.status == 200
                    assert agentResponse.headers['X-Response-Test'] == ['metadata']
                    assert agentResponse.content == null
                    assert agentResponse.contentStream == null
                    assert readFile('response.txt') == 'known response body'
                    agentResponse.close()
                }
                """.formatted(baseURL(), baseURL()), true));
        j.buildAndAssertSuccess(job);
    }

    @Test
    void noneStillBuffersTextForValidationAndLogging() throws Exception {
        registerHandler("/buffered-response", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                return okText(response, "known response body", callback);
            }
        });
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def validatedResponse = httpRequest url: '%s/buffered-response', responseHandle: 'NONE', validResponseContent: 'known response body'
                assert validatedResponse.content == 'known response body'
                def loggedResponse = httpRequest url: '%s/buffered-response', responseHandle: 'NONE', consoleLogResponseBody: true
                assert loggedResponse.content == 'known response body'
                """.formatted(baseURL(), baseURL()), true));
        var run = j.buildAndAssertSuccess(job);
        j.assertLogContains("Response: \nknown response body", run);
    }

    @Test
    void returnsTheBodyWhenStreamingOnAnAgent() throws Exception {
        registerHandler("/stream-response", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                return okText(response, "known response body", callback);
            }
        });
        j.createOnlineSlave(Label.get("stream-response-agent"));
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def controllerResponse = httpRequest url: '%s/stream-response', responseHandle: 'LEAVE_OPEN'
                try {
                    echo('Controller body: ' + controllerResponse.content)
                } finally {
                    controllerResponse.close()
                }
                node('stream-response-agent') {
                    def bufferedResponse = httpRequest url: '%s/stream-response', responseHandle: 'STRING'
                    echo('Buffered agent body: ' + bufferedResponse.content)
                    for (int attempt = 1; attempt <= 2; attempt++) {
                        def agentResponse = httpRequest url: '%s/stream-response', responseHandle: 'LEAVE_OPEN'
                        try {
                            echo('Agent body ' + attempt + ': ' + agentResponse.content)
                        } finally {
                            agentResponse.close()
                        }
                    }
                }
                """.formatted(baseURL(), baseURL(), baseURL()), true));

        var run = j.buildAndAssertSuccess(job);
        j.assertLogContains("Controller body: known response body", run);
        j.assertLogContains("Buffered agent body: known response body", run);
        j.assertLogContains("Agent body 1: known response body", run);
        j.assertLogContains("Agent body 2: known response body", run);
    }

    @Test
    void agentResponseIsAvailableBeforeTheBodyIsComplete() throws Exception {
        var pending = new CompletableFuture<PendingResponse>();
        registerHandler("/delayed-response", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain; charset=UTF-8");
                response.write(false, UTF_8.encode("first "), new Callback() {
                    @Override
                    public void succeeded() {
                        pending.complete(new PendingResponse(response, callback));
                    }

                    @Override
                    public void failed(Throwable failure) {
                        pending.completeExceptionally(failure);
                        callback.failed(failure);
                    }
                });
                return true;
            }
        });
        j.createOnlineSlave(Label.get("delayed-response-agent"));
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                node('delayed-response-agent') {
                    def response = httpRequest url: '%s/delayed-response', responseHandle: 'LEAVE_OPEN', timeout: 15
                    try {
                        echo('Agent response available: ' + response.status)
                        sleep time: 1, unit: 'SECONDS'
                        echo('Complete agent body: ' + response.content)
                    } finally {
                        response.close()
                    }
                }
                """.formatted(baseURL()), true));

        var scheduled = job.scheduleBuild2(0);
        var run = scheduled.waitForStart();
        j.waitForMessage("Agent response available: 200", run);
        PendingResponse response = pending.get(5, SECONDS);
        response.response().write(true, UTF_8.encode("second"), response.callback());

        j.assertBuildStatusSuccess(scheduled.get(30, SECONDS));
        j.assertLogContains("Complete agent body: first second", run);
    }

    @Test
    void closingAnUnreadAgentStreamClosesTheHttpConnection() throws Exception {
        j.createOnlineSlave(Label.get("close-stream-agent"));
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(30_000);
            var closed = CompletableFuture.supplyAsync(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(15_000);
                    var request = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
                    for (String line = request.readLine(); line != null && !line.isEmpty(); line = request.readLine()) {
                        // Read the request headers before sending an incomplete chunked response.
                    }
                    var output = socket.getOutputStream();
                    output.write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n"
                            + "Content-Type: text/plain\r\n\r\n5\r\nfirst\r\n").getBytes(US_ASCII));
                    output.flush();
                    try {
                        return request.read() == -1;
                    } catch (SocketException disconnected) {
                        // An immediate close can reset a connection with unread data.
                        return true;
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            WorkflowJob job = j.createProject(WorkflowJob.class);
            job.setDefinition(new CpsFlowDefinition("""
                    node('close-stream-agent') {
                        def response = httpRequest url: 'http://127.0.0.1:%d', responseHandle: 'LEAVE_OPEN', timeout: 10
                        response.close()
                        response.close()
                        echo('Closed response: ' + response.status)
                    }
                    """.formatted(server.getLocalPort()), true));

            j.assertLogContains("Closed response: 200", j.buildAndAssertSuccess(job));
            assertTrue(closed.get(15, SECONDS), "The agent should close the unfinished HTTP connection");
        }
    }

    private record PendingResponse(Response response, Callback callback) {}
}
