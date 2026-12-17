package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.FilePath;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import java.io.InputStream;
import java.util.Objects;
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
