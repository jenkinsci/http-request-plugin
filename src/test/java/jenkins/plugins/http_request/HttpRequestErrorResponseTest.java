package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.FilePath;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.model.Slave;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.stream.Stream;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestErrorResponseTest extends HttpRequestTestBase {

    private static final String ERROR_BODY = "{\"error\":\"Caf\u00e9 temporarily unavailable\"}\n";
    private static final String EXISTING_FILE = "Previous response";
    private static final String STATUS_FAILURE = "Fail: Status code 503 is not in the accepted range: 100:399";

    @BeforeEach
    void serveErrorResponse() {
        registerHandler("/error", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.setStatus(HttpStatus.SERVICE_UNAVAILABLE_503);
                response.getHeaders().put(HttpHeader.CONTENT_TYPE, "application/json; charset=UTF-8");
                Content.Sink.write(response, true, ERROR_BODY, callback);
                return true;
            }
        });
    }

    @Test
    void leavesExistingOutputFileAloneByDefault() throws Exception {
        WorkflowRun run = runPipeline("writeFile file: 'response.json', text: '" + EXISTING_FILE + "'", "");
        j.assertLogContains(STATUS_FAILURE, run);
        j.assertLogContains("temporarily unavailable", run);
        assertEquals(EXISTING_FILE, outputFile(run).readToString());
    }

    @Test
    void savesRejectedStreamingResponseAndStillFails() throws Exception {
        WorkflowRun run = runPipeline("", ", writeOutputFileOnInvalidStatus: true");
        j.assertLogContains(STATUS_FAILURE, run);
        j.assertLogNotContains("temporarily unavailable", run);
        assertSavedBody(outputFile(run));
    }

    @Test
    void savesRejectedResponseWhenConsoleLoggingIsEnabled() throws Exception {
        WorkflowRun run = runPipeline("", ", writeOutputFileOnInvalidStatus: true, consoleLogResponseBody: true");
        j.assertLogContains(STATUS_FAILURE, run);
        j.assertLogContains("temporarily unavailable", run);
        assertSavedBody(outputFile(run));
    }

    @Test
    void reportsRejectedStatusEvenIfSavingFails() throws Exception {
        WorkflowRun run = runPipeline("dir('response.json') { writeFile file: 'keep', text: 'content' }",
                ", writeOutputFileOnInvalidStatus: true");
        j.assertLogContains(STATUS_FAILURE, run);
        j.assertLogContains("Unable to save response body to", run);
        assertEquals("content", outputFile(run).child("keep").readToString());
    }

    @ParameterizedTest
    @CsvSource({"200,false", "503,false", "200,true", "503,true"})
    @Timeout(80)
    void failedOutputFileClosesAnUnfinishedResponse(int status, boolean remote) throws Exception {
        Slave agent = remote ? j.createOnlineSlave() : null;
        String label = (agent != null ? agent.getSelfLabel() : j.jenkins.getSelfLabel()).getName();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(30_000);
            WorkflowJob job = j.createProject(WorkflowJob.class, "output-failure");
            job.setDefinition(new CpsFlowDefinition("""
                    node('%s') {
                        dir('response.json') { writeFile file: 'keep', text: 'content' }
                        httpRequest url: 'http://127.0.0.1:%d', outputFile: 'response.json',
                            responseHandle: 'LEAVE_OPEN', writeOutputFileOnInvalidStatus: true, timeout: 0
                    }
                    """.formatted(label, server.getLocalPort()), true));
            var scheduled = job.scheduleBuild2(0);
            assertNotNull(scheduled);
            var run = scheduled.waitForStart();
            boolean closed;
            try (var socket = server.accept()) {
                socket.setSoTimeout(5_000);
                var request = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
                assertNotNull(request.readLine());
                for (String line = request.readLine(); line != null && !line.isEmpty(); line = request.readLine()) {
                    // Read the request before sending the headers and the first part of the response.
                }
                var output = socket.getOutputStream();
                output.write(("HTTP/1.1 " + status + (status == 200 ? " OK" : " Service Unavailable")
                        + "\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nfirst\r\n").getBytes(US_ASCII));
                output.flush();
                j.waitForMessage("Saving response body to", run);
                try {
                    closed = request.read() == -1;
                } catch (SocketTimeoutException stillOpen) {
                    closed = false;
                } catch (SocketException disconnected) {
                    closed = true;
                }
            }
            j.assertBuildStatus(Result.FAILURE, scheduled.get(20, SECONDS));
            if (status == 503) {
                j.assertLogContains(STATUS_FAILURE, run);
                j.assertLogContains("Unable to save response body to", run);
            } else {
                IOException failure = assertInstanceOf(IOException.class,
                        Objects.requireNonNull(run.getExecution()).getCauseOfFailure());
                assertTrue(Stream.<Throwable>iterate(failure, Objects::nonNull, Throwable::getCause)
                        .map(Throwable::getMessage)
                        .filter(Objects::nonNull)
                        .anyMatch(message -> message.contains("response.json")));
            }
            var workspace = Objects.requireNonNull(agent != null ? agent.getWorkspaceFor(job) : j.jenkins.getWorkspaceFor(job));
            assertEquals("content", workspace.child("response.json/keep").readToString());
            assertTrue(closed, "The connection should close promptly when opening the output file fails");
            if (agent != null) {
                assertTrue(agent.toComputer().isOnline());
            }
        }
    }

    @Test
    void savesRejectedResponseInFreestyleAfterConfigurationRoundTrip() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        HttpRequest request = new HttpRequest(baseURL() + "/error");
        request.setOutputFile("response.json");
        request.setWriteOutputFileOnInvalidStatus(true);
        project.getBuildersList().add(request);
        j.configRoundtrip(project);

        FreeStyleBuild build = j.assertBuildStatus(Result.FAILURE, project.scheduleBuild2(0).get());

        j.assertLogContains(STATUS_FAILURE, build);
        assertSavedBody(Objects.requireNonNull(build.getWorkspace()).child("response.json"));
    }

    @Test
    void contentValidationFailureStillLeavesOutputFileAlone() throws Exception {
        WorkflowRun run = runPipeline("writeFile file: 'response.json', text: '" + EXISTING_FILE + "'",
                ", validResponseCodes: '503', validResponseContent: 'expected content', writeOutputFileOnInvalidStatus: true");
        j.assertLogContains("Fail: Response doesn't contain expected content 'expected content'", run);
        assertEquals(EXISTING_FILE, outputFile(run).readToString());
    }

    private WorkflowRun runPipeline(String prepareWorkspace, String extraArguments) throws Exception {
        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "error-response");
        job.setDefinition(new CpsFlowDefinition("""
                node {
                    %s
                    httpRequest url: '%s/error', outputFile: 'response.json', responseHandle: 'LEAVE_OPEN'%s
                }
                """.formatted(prepareWorkspace, baseURL(), extraArguments), true));
        return j.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0).get());
    }

    private FilePath outputFile(WorkflowRun run) {
        return Objects.requireNonNull(j.jenkins.getWorkspaceFor(run.getParent())).child("response.json");
    }

    private void assertSavedBody(FilePath file) throws Exception {
        try (InputStream body = file.read()) {
            assertArrayEquals(ERROR_BODY.getBytes(UTF_8), body.readAllBytes());
        }
    }
}
