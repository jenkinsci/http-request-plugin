package jenkins.plugins.http_request;

import static jenkins.plugins.http_request.Registers.registerAcceptedTypeRequestChecker;
import static jenkins.plugins.http_request.Registers.registerBasicAuth;
import static jenkins.plugins.http_request.Registers.registerContentTypeRequestChecker;
import static jenkins.plugins.http_request.Registers.registerCustomHeaders;
import static jenkins.plugins.http_request.Registers.registerFileUpload;
import static jenkins.plugins.http_request.Registers.registerFormAuth;
import static jenkins.plugins.http_request.Registers.registerFormAuthBad;
import static jenkins.plugins.http_request.Registers.registerFormData;
import static jenkins.plugins.http_request.Registers.registerFormDataText;
import static jenkins.plugins.http_request.Registers.registerInvalidStatusCode;
import static jenkins.plugins.http_request.Registers.registerReqAction;
import static jenkins.plugins.http_request.Registers.registerRequestChecker;
import static jenkins.plugins.http_request.Registers.registerTimeout;
import static jenkins.plugins.http_request.Registers.registerMultipartContentEncoding;
import static jenkins.plugins.http_request.Registers.registerUploadContentEncoding;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.io.FilenameUtils;
import org.apache.hc.core5.http.ContentType;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graph.StepNode;
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import hudson.model.Result;
import hudson.AbortException;
import hudson.model.Items;

import jenkins.plugins.http_request.auth.FormAuthentication;
import jenkins.plugins.http_request.util.HttpRequestNameValuePair;
import jenkins.plugins.http_request.util.RequestAction;

/**
 * @author Martin d'Anjou
 */
@WithJenkins
class HttpRequestStepTest extends HttpRequestTestBase {

    @TempDir
    private File folder;

    @Test
    void simpleGetTest() throws Exception {
        // Prepare the server
        registerRequestChecker(HttpMode.GET);

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest '"+baseURL()+"/doGET'\n" +
            "println('Status: '+response.status)\n" +
            "println('Response: '+response.content)\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Status: 200",run);
        j.assertLogContains("Response: "+ ALL_IS_WELL,run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void displaysAnOptionalLabelOnThePipelineNode() throws Exception {
        registerRequestChecker(HttpMode.GET);
        String url = baseURL() + "/doGET";
        WorkflowJob project = j.jenkins.createProject(WorkflowJob.class, "labels");
        project.setDefinition(new CpsFlowDefinition(
                "httpRequest url: '" + url + "', label: '  Check service health  '\n"
                        + "httpRequest url: '" + url + "', label: '   '\n"
                        + "httpRequest url: '" + url + "'",
                true));

        WorkflowRun run = j.buildAndAssertSuccess(project);
        List<String> displayNames = new DepthFirstScanner().allNodes(run.getExecution()).stream()
                .filter(node -> node instanceof StepNode step
                        && step.getDescriptor() instanceof HttpRequestStep.DescriptorImpl)
                .map(FlowNode::getDisplayName)
                .sorted()
                .toList();
        String defaultName = j.jenkins.getDescriptorByType(HttpRequestStep.DescriptorImpl.class).getDisplayName();
        assertEquals(List.of("Check service health", defaultName, defaultName), displayNames);
    }

    @Test
    void encodesQueryParameterNamesAndValues() throws Exception {
        registerHandler("/query", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                return okText(response, request.getHttpURI().getQuery(), callback);
            }
        });

        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "encoded-query");
        job.setDefinition(new CpsFlowDefinition("""
                def response = httpRequest(
                    url: '%s/query#client?only',
                    queryParameters: [[name: 'city & café', value: 'Zürich / + & = # %%'],
                                      [name: 'flag'], [name: 'empty', value: '']])
                echo "Query: ${response.content}"
                """.formatted(baseURL()), true));

        WorkflowRun run = j.buildAndAssertSuccess(job);
        j.assertLogContains(
                "Query: city%20%26%20caf%C3%A9=Z%C3%BCrich%20%2F%20%2B%20%26%20%3D%20%23%20%25&flag&empty=", run);
    }

    @Test
    void appendsQueryParametersWithoutChangingExistingOnesOrThePostBody() throws Exception {
        registerHandler("/query", HttpMode.POST, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                return okText(response, request.getHttpURI().getQuery() + "\n" + requestBody(request), callback);
            }
        });

        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "existing-query");
        job.setDefinition(new CpsFlowDefinition("""
                def response = httpRequest(
                    url: '%s/query?tag=old%%20value&encoded=%%2f%%2B&literal=one+two&tag=second#client',
                    httpMode: 'POST', requestBody: 'original body',
                    queryParameters: [[name: 'tag', value: 'new'], [name: 'tag', value: 'last']])
                echo "Query and body: ${response.content}"
                """.formatted(baseURL()), true));

        WorkflowRun run = j.buildAndAssertSuccess(job);
        j.assertLogContains(
                "Query and body: tag=old%20value&encoded=%2f%2B&literal=one+two&tag=second&tag=new&tag=last\noriginal body",
                run);
    }

    @Test
    void appendsMapQueryParametersAfterListAndExistingQuery() throws Exception {
        registerHandler("/query-map", HttpMode.POST, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                return okText(response, request.getHttpURI().getQuery() + "\n" + requestBody(request), callback);
            }
        });

        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "query-map");
        job.setDefinition(new CpsFlowDefinition("""
                def values = ['tag': 'map value', 'city & caf\u00e9': 'Z\u00fcrich / + & = # %%', 'flag': null, 'empty': '']
                def response = httpRequest(
                    url: '%s/query-map?tag=old%%20value&encoded=%%2f%%2B#client',
                    httpMode: 'POST', requestBody: 'original body',
                    queryParameters: [[name: 'tag', value: 'list value']],
                    queryParametersMap: values)
                echo "Query and body: ${response.content}"
                """.formatted(baseURL()), true));

        WorkflowRun run = j.buildAndAssertSuccess(job);
        j.assertLogContains(
                "Query and body: tag=old%20value&encoded=%2f%2B&tag=list%20value&tag=map%20value"
                    + "&city%20%26%20caf%C3%A9=Z%C3%BCrich%20%2F%20%2B%20%26%20%3D%20%23%20%25&flag&empty=\noriginal body",
                run);
    }

    @Test
    void preservesQueryMapThroughStepSerialization() throws Exception {
        HttpRequestStep step = new HttpRequestStep("https://example.test/?existing=first");
        Map<String, String> values = new LinkedHashMap<>();
        values.put("search", "a & b");
        values.put("flag", null);
        step.setQueryParametersMap(values);
        values.put("extra", "not part of the step");

        HttpRequestStep restored = (HttpRequestStep) Items.XSTREAM2.fromXML(Items.XSTREAM2.toXML(step));
        assertEquals("https://example.test/?existing=first&search=a%20%26%20b&flag", restored.resolveUrl());
        restored.setQueryParametersMap(null);
        assertEquals("https://example.test/?existing=first", restored.resolveUrl());
    }

    @Test
    void rejectsNullQueryMapName() {
        HttpRequestStep step = new HttpRequestStep("https://example.test/");
        Map<String, String> values = new LinkedHashMap<>();
        values.put(null, "value");
        step.setQueryParametersMap(values);
        assertThrows(AbortException.class, step::resolveUrl);
    }

    @Test
    void quietTest() throws Exception {
        // Prepare the server
        registerRequestChecker(HttpMode.GET);

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
                "def response = httpRequest(url: '"+baseURL()+"/doGET', quiet: true)\n" +
                        "println('Status: '+response.status)\n" +
                        "println('Response: '+response.content)\n",
                true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Status: 200",run);
        j.assertLogContains("Response: "+ ALL_IS_WELL,run);
        j.assertLogNotContains("HttpMethod:", run);
        j.assertLogNotContains("URL:", run);
        j.assertLogNotContains("Sending request to url:", run);
        j.assertLogNotContains("Response Code:", run);
    }

    @Test
    void canDetectActualContent() throws Exception {
        // Prepare the server
        registerRequestChecker(HttpMode.GET);

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/doGET',\n" +
            "    consoleLogResponseBody: true\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains(ALL_IS_WELL, run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void badContentFailsTheBuild() throws Exception {
        // Prepare the server
        registerRequestChecker(HttpMode.GET);

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/doGET',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    validResponseContent: 'bad content'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Fail: Response doesn't contain expected content 'bad content'", run);
        j.assertLogContains(" while calling " + baseURL(), run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void noContentFailsOnlyWhenContentIsRequired() throws Exception {
        registerHandler("/no-content", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.setStatus(HttpStatus.NO_CONTENT_204);
                callback.succeeded();
                return true;
            }
        });
        WorkflowJob job = j.createProject(WorkflowJob.class);
        String request = "httpRequest url: '%s/no-content', validResponseCodes: '204'".formatted(baseURL());

        job.setDefinition(new CpsFlowDefinition(request, true));
        j.buildAndAssertSuccess(job);

        job.setDefinition(new CpsFlowDefinition(request + ", validResponseContent: 'expected text'", true));
        WorkflowRun run = j.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0).get());

        j.assertLogContains("Success: Status code 204 is in the accepted range: 204", run);
        j.assertLogContains("Fail: Response doesn't contain expected content 'expected text'", run);
        j.assertLogNotContains("NullPointerException", run);
    }

    @Test
    void responseMatchAcceptedMimeType() throws Exception {
        // Prepare the server
        registerRequestChecker(HttpMode.GET);

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/doGET',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    acceptType: 'TEXT_PLAIN'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains(ALL_IS_WELL,run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void responseDoesNotMatchAcceptedMimeTypeDoesNotFailTheBuild() throws Exception {
        // Prepare the server
        registerRequestChecker(HttpMode.GET);

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/doGET',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    acceptType: 'TEXT_HTML'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains(ALL_IS_WELL,run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void doAllRequestTypes() throws Exception {
        for (HttpMode mode: HttpMode.values()) {
            // Prepare the server
            registerRequestChecker(mode);
            doRequest(mode);

            cleanHandlers();
        }
    }

    private void doRequest(final HttpMode mode) throws Exception {
        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj"+mode.toString());
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/do"+ mode +"',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    httpMode: '"+ mode +"'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);

        if (mode == HttpMode.HEAD) return;

        j.assertLogContains(ALL_IS_WELL,run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void invalidResponseCodeFailsTheBuild() throws Exception {
        // Prepare the server
        registerInvalidStatusCode();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/invalidStatusCode',\n" +
            "    consoleLogResponseBody: true\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Throwing status 400 for test",run);
        j.assertLogContains("Fail: Status code 400 is not in the accepted range: 100:399", run);
        j.assertLogContains(" while calling " + baseURL(), run);
        // Not logged twice: consoleLogResponseBody already printed it, the
        // failure-path logging must not print the body again
        assertEquals(1, j.getLog(run).split("Response: \n", -1).length - 1);
    }

    @Test
    void invalidResponseCodeLogsResponseBody() throws Exception {
        // Prepare the server
        registerInvalidStatusCode();

        // Configure the build (consoleLogResponseBody not set, defaults to false)
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/invalidStatusCode'\n" +
            "println('Status: '+response.getStatus())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations: the response body is logged on failure even
        // without consoleLogResponseBody, so the error explanation from the
        // server is not lost
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Throwing status 400 for test",run);
        j.assertLogContains("Fail: Status code 400 is not in the accepted range: 100:399", run);
    }

    @Test
    void acceptsWhitespaceInValidResponseCodes() throws Exception {
        registerRequestChecker(HttpMode.GET);
        registerInvalidStatusCode();
        WorkflowJob project = j.jenkins.createProject(WorkflowJob.class, "status-codes");
        project.setDefinition(new CpsFlowDefinition("""
                def defaultRange = httpRequest url: '%s/doGET', validResponseCodes: '   '
                println('Default range status: ' + defaultRange.status)
                def customRange = httpRequest url: '%s/invalidStatusCode', validResponseCodes: ' 201, 399 : 401, 404 '
                println('Custom range status: ' + customRange.status)
                """.formatted(baseURL(), baseURL()), true));

        WorkflowRun run = j.buildAndAssertSuccess(project);
        j.assertLogContains("Default range status: 200", run);
        j.assertLogContains("Custom range status: 400", run);
    }

    @Test
    void invalidResponseCodeIsAccepted() throws Exception {
        // Prepare the server
        registerInvalidStatusCode();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/invalidStatusCode',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    validResponseCodes: '100:599'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Throwing status 400 for test",run);
        j.assertLogContains("Success: Status code 400 is in the accepted range: 100:599", run);
        j.assertLogNotContains(" while calling " + baseURL(), run);
    }

    @Test
    void reverseRangeFailsTheBuild() throws Exception {
        // Prepare the server
        registerInvalidStatusCode();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/invalidStatusCode',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    validResponseCodes: '599:100'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Interval 599:100 should be FROM less than TO", run);
    }

    @Test
    void notANumberRangeValueFailsTheBuild() throws Exception {
        // Prepare the server
        registerInvalidStatusCode();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/invalidStatusCode',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    validResponseCodes: 'text'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Invalid number text", run);
    }

    @Test
    void rangeWithTextFailsTheBuild() throws Exception {
        // Prepare the server
        registerInvalidStatusCode();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/invalidStatusCode',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    validResponseCodes: '1:text'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Invalid number text", run);
    }

    @Test
    void invalidRangeFailsTheBuild() throws Exception {
        // Prepare the server
        registerInvalidStatusCode();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/invalidStatusCode',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    validResponseCodes: '1:2:3'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Code 1:2:3 should be an interval from:to or a single value", run);
    }

    @Test
    void sendAllContentTypes() throws Exception {
        for (MimeType mimeType : MimeType.values()) {
            // Prepare the server
            registerContentTypeRequestChecker(mimeType, HttpMode.GET, ALL_IS_WELL);

            sendContentType(mimeType);
            cleanHandlers();
        }
    }

    private void sendContentType(final MimeType mimeType) throws Exception {
        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj"+mimeType.toString());
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/incoming_"+ mimeType +"',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    contentType: '"+ mimeType +"'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains(ALL_IS_WELL,run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void sendAllAcceptTypes() throws Exception {
        for (MimeType mimeType : MimeType.values()) {
            // Prepare the server
            registerAcceptedTypeRequestChecker(mimeType);
            sendAcceptType(mimeType);

            cleanHandlers();
        }
    }

    private void sendAcceptType(final MimeType mimeType) throws Exception {
        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj"+mimeType.toString());
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/accept_"+ mimeType +"',\n" +
            "    consoleLogResponseBody: true,\n" +
            "    acceptType: '"+ mimeType +"'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains(ALL_IS_WELL,run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void acceptsTimeoutAboveIntegerMillisecondRange() throws Exception {
        registerRequestChecker(HttpMode.GET);
        WorkflowJob project = j.jenkins.createProject(WorkflowJob.class, "large-timeout");
        project.setDefinition(new CpsFlowDefinition(
                "def response = httpRequest url: '" + baseURL() + "/doGET', timeout: 2147484\n"
                        + "println(response.content)",
                true));

        WorkflowRun run = j.buildAndAssertSuccess(project);
        j.assertLogContains(ALL_IS_WELL, run);
    }

    @Test
    void timeoutFailsTheBuild() throws Exception {
        // Prepare the server
        registerTimeout();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/timeout',\n" +
            "    timeout: 2\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Fail: Connection failed or timed out: Read timed out", run);
        j.assertLogContains(" while calling " + baseURL() + "/timeout", run);
    }

    @Test
    @Issue("JENKINS-70505")
    void unknownHostFailsTheBuild() throws Exception {
        // The host name of the URL is unresolvable on purpose
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'https://github.invalid/api/v3'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations: a name resolution error fails the build with a
        // clear message instead of a fake HTTP status code
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Fail: Host does not exist or could not be resolved", run);
        j.assertLogContains(" while calling https://github.invalid/api/v3", run);
        j.assertLogNotContains("Status code 404 is not in the accepted range", run);
        j.assertLogNotContains("IllegalStateException", run);
    }

    @Test
    @Issue("JENKINS-76353")
    void contentEncodingNoneIsIgnored() throws Exception {
        // Prepare the server: some servers send "Content-Encoding: none" for uncompressed content
        registerHandler("/contentEncodingNone", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.getHeaders().add(HttpHeader.CONTENT_ENCODING, "none");
                return okAllIsWell(response, callback);
            }
        });

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest '" + baseURL() + "/contentEncodingNone'\n" +
            "println('Response: ' + response.content)\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Response: " + ALL_IS_WELL, run);
    }

    @Test
    void canDoCustomHeaders() throws Exception {
        // Prepare the server
        registerCustomHeaders();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/customHeaders',\n" +
            "    customHeaders: [[name: 'customHeader', value: 'value1'],[name: 'customHeader', value: 'value2']]\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void nonExistentBasicAuthFailsTheBuild() throws Exception {
        // Prepare the server
        registerBasicAuth();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/basicAuth',\n" +
            "    authentication: 'invalid'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Authentication 'invalid' doesn't exist anymore", run);
    }

    @Test
    void canDoBasicDigestAuthentication() throws Exception {
        // Prepare the server
        registerBasicAuth();

        // Prepare the authentication
        registerBasicCredential("keyname1", "username1", "password1");
        registerBasicCredential("keyname2", "username2", "password2");

        // Prepare HttpRequest
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/basicAuth',\n" +
            "    authentication: 'keyname1'\n" +
            "println('Status: '+response.getStatus())\n" +
            "println('Response: '+response.getContent())\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void canDoFormAuthentication() throws Exception {
        // Prepare the server
        registerReqAction();
        registerFormAuth();

        // Prepare the authentication
        List<HttpRequestNameValuePair> params = new ArrayList<>();
        params.add(new HttpRequestNameValuePair("param1","value1"));
        params.add(new HttpRequestNameValuePair("param2","value2"));

        RequestAction action = new RequestAction(new URL(baseURL()+"/reqAction"),HttpMode.GET,null,params);
        List<RequestAction> actions = new ArrayList<>();
        actions.add(action);

        FormAuthentication formAuth = new FormAuthentication("keyname",actions);
        List<FormAuthentication> formAuthList = new ArrayList<>();
        formAuthList.add(formAuth);

        // Store the configuration
        HttpRequestGlobalConfig.get().setFormAuthentications(formAuthList);

        // Prepare HttpRequest
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/formAuth',\n" +
            "    authentication: 'keyname'\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void rejectedFormCredentialsFailTheBuild() throws Exception {
        // Prepare the server
        registerFormAuthBad();

        // Prepare the authentication
        List<HttpRequestNameValuePair> params = new ArrayList<>();
        params.add(new HttpRequestNameValuePair("param1","value1"));
        params.add(new HttpRequestNameValuePair("param2","value2"));

        RequestAction action = new RequestAction(new URL(baseURL()+"/formAuthBad"),HttpMode.GET,null,params);
        List<RequestAction> actions = new ArrayList<>();
        actions.add(action);

        FormAuthentication formAuth = new FormAuthentication("keyname",actions);
        List<FormAuthentication> formAuthList = new ArrayList<>();
        formAuthList.add(formAuth);

        // Store the configuration
        HttpRequestGlobalConfig.get().setFormAuthentications(formAuthList);

        // Prepare HttpRequest
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/formAuthBad',\n" +
            "    authentication: 'keyname'\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Error doing authentication",run);
    }

    @Test
    void invalidKeyFormAuthenticationFailsTheBuild() throws Exception {
        // Prepare the authentication
        List<HttpRequestNameValuePair> params = new ArrayList<>();
        params.add(new HttpRequestNameValuePair("param1","value1"));
        params.add(new HttpRequestNameValuePair("param2","value2"));

        // The request action won't be sent but we need to prepare it
        RequestAction action = new RequestAction(new URL(baseURL()+"/non-existent"),HttpMode.GET,null,params);
        List<RequestAction> actions = new ArrayList<>();
        actions.add(action);

        FormAuthentication formAuth = new FormAuthentication("keyname",actions);
        List<FormAuthentication> formAuthList = new ArrayList<>();
        formAuthList.add(formAuth);

        // Store the configuration
        HttpRequestGlobalConfig.get().setFormAuthentications(formAuthList);

        // Prepare HttpRequest
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
            "def response = httpRequest url:'"+baseURL()+"/non-existent',\n" +
            "    authentication: 'non-existent'\n",
            true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Authentication 'non-existent' doesn't exist anymore", run);
    }

    @Test
    void testPostBody() throws Exception {
        //configure server
        registerHandler("/doPostBody", HttpMode.POST, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                assertEquals("POST", request.getMethod());

                String body = requestBody(request);
                return body(response, HttpStatus.OK_200, ContentType.TEXT_PLAIN, body, callback);
            }
        });

        String body = "send-body-workflow";

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "postBody");
        proj.setDefinition(new CpsFlowDefinition(
                "def response = httpRequest" +
                        " httpMode: 'POST'," +
                        " requestBody: '" + body + "'," +
                        " url: '" + baseURL() + "/doPostBody'\n" +
                        "println('Response: ' + response.content)\n",
                true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains("Response: " + body, run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Test
    void testFileUpload() throws Exception {
        // Prepare the server
        final File testFolder = newFolder(folder, "junit");
        File uploadFile = File.createTempFile("upload", ".zip", testFolder);
        String responseText = "File upload successful!";
        registerFileUpload(uploadFile, responseText);

        // Prepare HttpRequest
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "uploadFile");
        proj.setDefinition(new CpsFlowDefinition(
                "node {\n"+
                    "def response = httpRequest" +
                        " httpMode: 'POST'," +
                        " validResponseCodes: '201'," +
                        " consoleLogResponseBody: true," +
                        " acceptType: '" + MimeType.TEXT_PLAIN + "'," +
                        " contentType: '" + MimeType.APPLICATION_ZIP + "'," +
                        " uploadFile: '" + uploadFile.getAbsolutePath().replace("\\", "\\\\") + "'," +
                        " multipartName: 'file-name'," +
                        " url: '" + baseURL() + "/uploadFile'\n" +
                "}",
                true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains(responseText, run);
        j.assertLogContains("Success: Status code 201 is in the accepted range: 201", run);
    }

    @Test
    void testFormData() throws Exception {
        File projectRoot = Paths.get("").toAbsolutePath().toFile();
        String responseText = "File upload successful!";
        String json = "{\"foo\": \"bar\"}";
        File file1 = new File(projectRoot, "src/test/resources/testdata/readme.txt");
        File file2 = new File(projectRoot, "src/test/resources/testdata/small.zip");
        registerFormData(json, file1, file2, responseText);

        // Let's upload these files and a JSON
        String script = "node {\n"
                + "def response = httpRequest httpMode: 'POST', validResponseCodes: '201', "
                + "consoleLogResponseBody: true, acceptType: '" + MimeType.TEXT_PLAIN
                + "', url: '" + baseURL() + "/formData', "
                + "formData: [[contentType: 'application/json', body: '" + json
                + "', name: 'model'], [contentType: 'text/plain', name: 'file1', fileName: 'readme.txt', uploadFile: '"
                + FilenameUtils.separatorsToUnix(file1.getPath()) // Developing on windows is a	joyride
                + "'], [contentType: 'application/zip', name: 'file2', fileName: 'small.zip', uploadFile: '"
                + FilenameUtils.separatorsToUnix(file2.getPath()) + "']]\n}";

        // Prepare HttpRequest
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "formData");
        proj.setDefinition(new CpsFlowDefinition(script, true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatusSuccess(run);
        j.assertLogContains(responseText, run);
    }

    @Test
    void testFormDataWithNonLatinText() throws Exception {
        Map<String, String> received = registerFormDataText("plain", "json");

        String script = "httpRequest httpMode: 'POST', url: '" + baseURL() + "/formDataText', formData: [\n"
                + "  [name: 'plain', body: 'Grüße, こんにちは'],\n"
                + "  [name: 'json', contentType: 'application/json', body: '{\"name\": \"日本\"}']]";

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "formDataText");
        proj.setDefinition(new CpsFlowDefinition(script, true));

        j.buildAndAssertSuccess(proj);

        assertEquals("Grüße, こんにちは", received.get("plain"));
        assertEquals("{\"name\": \"日本\"}", received.get("json"));
    }

    @Test
    void testFormDataWithCharset() throws Exception {
        Map<String, String> received = registerFormDataText("latin1");

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "formDataCharset");
        proj.setDefinition(new CpsFlowDefinition("httpRequest httpMode: 'POST', url: '" + baseURL() + "/formDataText', "
                + "formData: [[name: 'latin1', contentType: 'text/plain; charset=ISO-8859-1', body: 'Grüße']]", true));

        j.buildAndAssertSuccess(proj);

        assertEquals("Grüße", received.get("latin1"));
    }

    @Test
    void testFormDataDeclaresCharsetOfPlainText() throws Exception {
        Map<String, String> received = registerFormDataText("plain");

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "formDataPlainText");
        proj.setDefinition(new CpsFlowDefinition("httpRequest httpMode: 'POST', url: '" + baseURL() + "/formDataText', "
                + "formData: [[name: 'plain', contentType: 'text/plain', body: '日本']]", true));

        j.buildAndAssertSuccess(proj);

        assertEquals("text/plain; charset=UTF-8", received.get("plain Content-Type"));
        assertEquals("日本", received.get("plain"));
    }

    @Test
    void testFormDataFailsWhenCharsetCannotRepresentText() throws Exception {
        Map<String, String> received = registerFormDataText("latin1");

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "formDataUnmappable");
        proj.setDefinition(new CpsFlowDefinition("httpRequest httpMode: 'POST', url: '" + baseURL() + "/formDataText', "
                + "formData: [[name: 'latin1', contentType: 'text/plain; charset=ISO-8859-1', body: '日本']]", true));

        WorkflowRun run = j.buildAndAssertStatus(Result.FAILURE, proj);

        j.assertLogContains("The text of the form data part 'latin1' cannot be encoded as ISO-8859-1", run);
        assertEquals(Map.of(), received);
    }

    @Test
    void testUploadFileSendsContentEncodingOnlyWhenSet() throws Exception {
        File uploadFile = File.createTempFile("upload", ".gz", folder);
        List<List<String>> received = registerUploadContentEncoding();

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "uploadContentEncoding");
        String request = "httpRequest httpMode: 'PUT', url: '" + baseURL() + "/uploadContentEncoding', "
                + "wrapAsMultipart: false, uploadFile: '" + FilenameUtils.separatorsToUnix(uploadFile.getPath()) + "'";
        proj.setDefinition(new CpsFlowDefinition("node {\n"
                + request + "\n"
                + request + ", customHeaders: [[name: 'Content-Encoding', value: 'gzip']]\n"
                + "}", true));

        j.buildAndAssertSuccess(proj);

        assertEquals(List.of(List.of(), List.of("gzip")), received);
    }

    @Test
    void testMultipartUploadDoesNotSendContentEncodingOfFile() throws Exception {
        File uploadFile = File.createTempFile("upload", ".gz", folder);
        Files.writeString(uploadFile.toPath(), "file content");
        List<String> received = registerMultipartContentEncoding();

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "multipartContentEncoding");
        proj.setDefinition(new CpsFlowDefinition("node {\n"
                + "httpRequest httpMode: 'POST', url: '" + baseURL() + "/multipartContentEncoding', "
                + "multipartName: 'file', uploadFile: '" + FilenameUtils.separatorsToUnix(uploadFile.getPath()) + "', "
                + "customHeaders: [[name: 'Content-Encoding', value: 'gzip']]\n"
                + "}", true));

        j.buildAndAssertSuccess(proj);

        assertEquals(List.of("[] file content"), received);
    }

    @Test
    void nonExistentProxyAuthFailsTheBuild() throws Exception {
        // Prepare the server
        registerBasicAuth();

        // Configure the build
        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "proj");
        proj.setDefinition(new CpsFlowDefinition(
                "def response = httpRequest url:'"+baseURL()+"/proxyAuth',\n" +
                        "    httpProxy: 'http://proxy.example.com:8080',\n" +
                        "    proxyAuthentication: 'invalid'\n" +
                        "println('Status: '+response.getStatus())\n" +
                        "println('Response: '+response.getContent())\n",
                true));

        // Execute the build
        WorkflowRun run = proj.scheduleBuild2(0).get();

        // Check expectations
        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Proxy authentication 'invalid' doesn't exist anymore or is not a username/password credential type", run);
    }

    @Issue("JENKINS-47356")
    @Test
    void deleteWithoutBodyDoesNotSendContentType() throws Exception {
        registerContentTypeRequestChecker(MimeType.NOT_SET, HttpMode.DELETE, ALL_IS_WELL);

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "deleteNoBody");
        proj.setDefinition(new CpsFlowDefinition(
                "def response = httpRequest url:'" + baseURL() + "/incoming_NOT_SET',\n" +
                        "    httpMode: 'DELETE',\n" +
                        "    consoleLogResponseBody: true\n" +
                        "println('Status: ' + response.getStatus())\n",
                true));

        WorkflowRun run = proj.scheduleBuild2(0).get();

        j.assertBuildStatusSuccess(run);
        j.assertLogContains(ALL_IS_WELL, run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    @Issue("JENKINS-47356")
    @Test
    void deleteWithBodySendsContentType() throws Exception {
        registerContentTypeRequestChecker(MimeType.APPLICATION_JSON, HttpMode.DELETE, null);

        WorkflowJob proj = j.jenkins.createProject(WorkflowJob.class, "deleteWithBody");
        proj.setDefinition(new CpsFlowDefinition(
                "def response = httpRequest url:'" + baseURL() + "/incoming_APPLICATION_JSON',\n" +
                        "    httpMode: 'DELETE',\n" +
                        "    contentType: 'APPLICATION_JSON',\n" +
                        "    requestBody: '{\"id\":1}',\n" +
                        "    consoleLogResponseBody: true\n" +
                        "println('Status: ' + response.getStatus())\n",
                true));

        WorkflowRun run = proj.scheduleBuild2(0).get();

        j.assertBuildStatusSuccess(run);
        j.assertLogContains("{\"id\":1}", run);
        j.assertLogContains("Success: Status code 200 is in the accepted range: 100:399", run);
    }

    private static File newFolder(File root, String... subDirs) throws IOException {
        String subFolder = String.join("/", subDirs);
        File result = new File(root, subFolder);
        if (!result.mkdirs()) {
            throw new IOException("Couldn't create folders " + root);
        }
        return result;
    }
}
