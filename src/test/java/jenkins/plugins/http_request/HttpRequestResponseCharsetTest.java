package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import hudson.FilePath;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Result;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.Objects;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestResponseCharsetTest extends HttpRequestTestBase {

    private static final String UNKNOWN_CHARSET = "http-request-unknown-charset";
    private static final byte[] BINARY_BODY = {0, 1, (byte) 0x80, (byte) 0xff, 10};

    @ParameterizedTest
    @ValueSource(strings = {UNKNOWN_CHARSET, "bad charset"})
    void savesBinaryResponseWithoutDecoding(String charset) throws Exception {
        registerResponse("application/octet-stream; charset=\"" + charset + "\"", BINARY_BODY);

        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                node {
                    httpRequest url: '%s/charset-response', responseHandle: 'NONE', outputFile: 'response.bin'
                }
                """.formatted(baseURL()), true));
        j.buildAndAssertSuccess(job);
        assertBinaryBody(Objects.requireNonNull(j.jenkins.getWorkspaceFor(job)).child("response.bin"));

        FreeStyleProject project = j.createFreeStyleProject();
        HttpRequest request = new HttpRequest(baseURL() + "/charset-response");
        request.setOutputFile("response.bin");
        project.getBuildersList().add(request);
        var build = j.buildAndAssertSuccess(project);
        assertBinaryBody(Objects.requireNonNull(build.getWorkspace()).child("response.bin"));
    }

    @Test
    void streamsBinaryResponseOnControllerAndAgent() throws Exception {
        registerResponse("application/octet-stream; charset=" + UNKNOWN_CHARSET, BINARY_BODY);
        j.createOnlineSlave(Label.get("charset-agent"));
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def controllerResponse = httpRequest url: '%s/charset-response', responseHandle: 'LEAVE_OPEN'
                try {
                    echo('Controller charset: ' + controllerResponse.charset)
                    echo('Controller bytes: ' + controllerResponse.contentStream.readAllBytes().encodeBase64())
                } finally {
                    controllerResponse.close()
                }
                node('charset-agent') {
                    def agentResponse = httpRequest url: '%s/charset-response', responseHandle: 'LEAVE_OPEN'
                    try {
                        echo('Agent charset: ' + agentResponse.charset)
                        echo('Agent bytes: ' + agentResponse.contentStream.readAllBytes().encodeBase64())
                    } finally {
                        agentResponse.close()
                    }
                }
                """.formatted(baseURL(), baseURL()), false));
        var run = j.buildAndAssertSuccess(job);
        String encoded = Base64.getEncoder().encodeToString(BINARY_BODY);
        j.assertLogContains("Controller charset: " + UNKNOWN_CHARSET, run);
        j.assertLogContains("Controller bytes: " + encoded, run);
        j.assertLogContains("Agent charset: " + UNKNOWN_CHARSET, run);
        j.assertLogContains("Agent bytes: " + encoded, run);
    }

    @Test
    void unsupportedCharsetStillFailsWhenTextIsRequested() throws Exception {
        registerResponse("text/plain; charset=" + UNKNOWN_CHARSET, BINARY_BODY);
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("httpRequest url: '" + baseURL() + "/charset-response'", true));
        var run = j.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0).get());
        j.assertLogContains("UnsupportedCharsetException: " + UNKNOWN_CHARSET, run);
    }

    @Test
    void unsupportedCharsetFailsWhenReadingStreamAsText() throws Exception {
        registerResponse("text/plain; charset=" + UNKNOWN_CHARSET, BINARY_BODY);
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def response = httpRequest url: '%s/charset-response', responseHandle: 'LEAVE_OPEN'
                try {
                    echo('Received status: ' + response.status)
                    echo(response.content)
                } finally {
                    response.close()
                }
                """.formatted(baseURL()), true));
        var run = j.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0).get());
        j.assertLogContains("Received status: 200", run);
        j.assertLogContains("UnsupportedCharsetException: " + UNKNOWN_CHARSET, run);
    }

    @Test
    void stillDecodesSupportedCharsets() throws Exception {
        String text = "Caf\u00e9";
        registerResponse("text/plain; charset=ISO-8859-1", text.getBytes(ISO_8859_1));
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def bufferedResponse = httpRequest url: '%s/charset-response'
                echo('Buffered: ' + bufferedResponse.content)
                def response = httpRequest url: '%s/charset-response', responseHandle: 'LEAVE_OPEN'
                try {
                    echo('Streamed: ' + response.content)
                } finally {
                    response.close()
                }
                """.formatted(baseURL(), baseURL()), true));
        var run = j.buildAndAssertSuccess(job);
        j.assertLogContains("Buffered: " + text, run);
        j.assertLogContains("Streamed: " + text, run);
    }

    private void registerResponse(String contentType, byte[] body) {
        registerHandler("/charset-response", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.getHeaders().put(HttpHeader.CONTENT_TYPE, contentType);
                response.write(true, ByteBuffer.wrap(body), callback);
                return true;
            }
        });
    }

    private static void assertBinaryBody(FilePath file) throws Exception {
        try (InputStream input = file.read()) {
            assertArrayEquals(BINARY_BODY, input.readAllBytes());
        }
    }
}
