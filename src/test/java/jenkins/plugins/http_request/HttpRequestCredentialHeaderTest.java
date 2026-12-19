package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.model.FreeStyleProject;
import hudson.model.Fingerprint;
import hudson.model.Items;
import hudson.model.Label;
import hudson.model.Result;
import hudson.model.Run;
import hudson.util.Secret;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jenkins.plugins.http_request.util.HttpRequestCredentialHeader;
import jenkins.plugins.http_request.util.HttpRequestNameValuePair;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.StepConfigTester;
import org.junit.jupiter.api.Test;

class HttpRequestCredentialHeaderTest extends HttpRequestTestBase {

    private static final String TOKEN = "synthetic-test-token";

    @Test
    void sendsHeadersOnAnAgentAndMasksTheirValues() throws Exception {
        StringCredentialsImpl credential = registerSecret();
        assertNull(CredentialsProvider.getFingerprintOf(credential));
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> apiKey = new AtomicReference<>();
        registerHandler("/headers", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                authorization.set(request.getHeaders().get("Authorization"));
                apiKey.set(request.getHeaders().get("X-Api-Key"));
                return okText(response, "Received " + apiKey.get(), callback);
            }
        });
        registerRedirect("/start", "/headers");
        j.createOnlineSlave(Label.get("credential-header-agent"));

        WorkflowRun run = runPipeline(Result.SUCCESS, """
                node('credential-header-agent') {
                    httpRequest url: '%s/start', validResponseCodes: '200', consoleLogResponseBody: true,
                        credentialHeaders: [
                            [name: 'Authorization', credentialsId: 'api-token', prefix: 'token '],
                            [name: 'X-Api-Key', credentialsId: 'api-token']
                        ]
                }
                """.formatted(baseURL()));

        assertEquals("token " + TOKEN, authorization.get());
        assertEquals(TOKEN, apiKey.get());
        j.assertLogContains("Authorization: *****", run);
        j.assertLogContains("X-Api-Key: *****", run);
        j.assertLogContains("Received *****", run);
        j.assertLogNotContains(TOKEN, run);
        assertTracked(credential, run);
    }

    @Test
    void stopsRedirectThatWouldCarryCredentialToADifferentOrigin() throws Exception {
        registerSecret();
        AtomicInteger redirectedRequests = new AtomicInteger();
        registerHandler("/other-origin", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                redirectedRequests.incrementAndGet();
                return okAllIsWell(response, callback);
            }
        });
        registerRedirect("/redirect", baseURL().replace("localhost", "127.0.0.1") + "/other-origin");

        WorkflowRun run = runPipeline(Result.FAILURE, """
                httpRequest url: '%s/redirect', validResponseCodes: '200',
                    credentialHeaders: [[name: 'X-Api-Key', credentialsId: 'api-token']]
                """.formatted(baseURL()));

        assertEquals(0, redirectedRequests.get());
        j.assertLogContains("Status code 302 is not in the accepted range", run);
        j.assertLogNotContains(TOKEN, run);
    }

    @Test
    void refusesCredentialsThatAreMissingOrNotSecretText() throws Exception {
        registerBasicCredential("user-and-password", "username", "password");
        for (String credentialsId : new String[] {"absent", "user-and-password"}) {
            WorkflowRun run = runPipeline(Result.FAILURE, """
                    httpRequest url: '%s/headers',
                        credentialHeaders: [[name: 'X-Api-Key', credentialsId: '%s']]
                    """.formatted(baseURL(), credentialsId));
            j.assertLogContains("Secret text credential '" + credentialsId + "' is unavailable for header 'X-Api-Key'", run);
        }
    }

    @Test
    void rejectsConflictingLiteralHeader() throws Exception {
        registerSecret();
        WorkflowRun run = runPipeline(Result.FAILURE, """
                httpRequest url: '%s/headers',
                    credentialHeaders: [[name: 'X-Api-Key', credentialsId: 'api-token']],
                    customHeaders: [[name: 'x-api-key', value: 'literal']]
                """.formatted(baseURL()));
        j.assertLogContains("Conflicting header 'X-Api-Key'", run);
        j.assertLogNotContains(TOKEN, run);
    }

    @Test
    void credentialHeadersRoundTripInSnippetGenerator() throws Exception {
        HttpRequestStep step = new HttpRequestStep(baseURL() + "/headers");
        HttpRequestCredentialHeader header = new HttpRequestCredentialHeader("Authorization", "api-token");
        header.setPrefix("token ");
        step.setCredentialHeaders(List.of(header));

        HttpRequestStep restored = new StepConfigTester(j).configRoundTrip(step);

        assertEquals(1, restored.getCredentialHeaders().size());
        HttpRequestCredentialHeader restoredHeader = restored.getCredentialHeaders().get(0);
        assertEquals("Authorization", restoredHeader.getName());
        assertEquals("api-token", restoredHeader.getCredentialsId());
        assertEquals("token ", restoredHeader.getPrefix());
    }

    @Test
    void sendsAndMasksCredentialHeadersInFreestyleBuildAndPostBuildActions() throws Exception {
        StringCredentialsImpl credential = registerSecret();
        assertNull(CredentialsProvider.getFingerprintOf(credential));
        List<String> authorization = Collections.synchronizedList(new ArrayList<>());
        List<String> apiKeys = Collections.synchronizedList(new ArrayList<>());
        List<String> entryPoints = Collections.synchronizedList(new ArrayList<>());
        registerHandler("/freestyle-headers/1", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                authorization.add(request.getHeaders().get(HttpHeader.AUTHORIZATION));
                String apiKey = request.getHeaders().get("X-Api-Key");
                apiKeys.add(apiKey);
                entryPoints.add(request.getHeaders().get("X-Entry-Point"));
                return okText(response, "Received " + apiKey, callback);
            }
        });
        Label label = Label.get("freestyle-credential-header-agent");
        j.createOnlineSlave(label);
        FreeStyleProject project = j.createFreeStyleProject();
        project.setAssignedLabel(label);
        HttpRequest builder = freestyleRequest("builder");
        HttpRequest publisher = freestyleRequest("publisher");
        project.getBuildersList().add(builder);
        project.getPublishersList().add(new HttpRequestPublisher(publisher));

        var build = j.buildAndAssertSuccess(project);

        assertEquals(List.of("Bearer " + TOKEN, "Bearer " + TOKEN), authorization);
        assertEquals(List.of(TOKEN, TOKEN), apiKeys);
        assertEquals(List.of("builder", "publisher"), entryPoints);
        j.assertLogContains("Authorization: *****", build);
        j.assertLogContains("X-Api-Key: *****", build);
        j.assertLogContains("Received *****", build);
        j.assertLogNotContains(TOKEN, build);
        assertTracked(credential, build);
    }

    @Test
    void rejectsMissingWrongTypeAndConflictingFreestyleHeaders() throws Exception {
        registerBasicCredential("user-and-password", "username", "password");
        registerSecret();
        AtomicInteger calls = new AtomicInteger();
        registerHandler("/freestyle-rejected", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                calls.incrementAndGet();
                return okAllIsWell(response, callback);
            }
        });
        FreeStyleProject project = j.createFreeStyleProject();

        for (String credentialsId : List.of("absent", "user-and-password")) {
            HttpRequest request = new HttpRequest(baseURL() + "/freestyle-rejected");
            request.setCredentialHeaders(List.of(new HttpRequestCredentialHeader("X-Api-Key", credentialsId)));
            project.getBuildersList().clear();
            project.getBuildersList().add(request);
            var build = j.assertBuildStatus(Result.FAILURE, project.scheduleBuild2(0).get());
            j.assertLogContains("Secret text credential '" + credentialsId + "' is unavailable for header 'X-Api-Key'", build);
        }

        HttpRequest request = new HttpRequest(baseURL() + "/freestyle-rejected");
        request.setCredentialHeaders(List.of(new HttpRequestCredentialHeader("X-Api-Key", "api-token")));
        request.setCustomHeaders(List.of(new HttpRequestNameValuePair("x-api-key", "literal")));
        project.getBuildersList().clear();
        project.getPublishersList().add(new HttpRequestPublisher(request));
        var build = j.assertBuildStatus(Result.FAILURE, project.scheduleBuild2(0).get());
        j.assertLogContains("Conflicting header 'X-Api-Key'", build);
        j.assertLogNotContains(TOKEN, build);
        assertEquals(0, calls.get());
    }

    @Test
    void freestyleCredentialHeaderPreventsCrossOriginRedirect() throws Exception {
        registerSecret();
        AtomicInteger redirectedRequests = new AtomicInteger();
        registerHandler("/freestyle-other-origin", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                redirectedRequests.incrementAndGet();
                return okAllIsWell(response, callback);
            }
        });
        registerRedirect("/freestyle-redirect", baseURL().replace("localhost", "127.0.0.1") + "/freestyle-other-origin");

        FreeStyleProject project = j.createFreeStyleProject();
        HttpRequest request = new HttpRequest(baseURL() + "/freestyle-redirect");
        request.setValidResponseCodes("200");
        request.setCredentialHeaders(List.of(new HttpRequestCredentialHeader("X-Api-Key", "api-token")));
        project.getPublishersList().add(new HttpRequestPublisher(request));

        var build = j.assertBuildStatus(Result.FAILURE, project.scheduleBuild2(0).get());
        j.assertLogContains("Status code 302 is not in the accepted range", build);
        j.assertLogNotContains(TOKEN, build);
        assertEquals(0, redirectedRequests.get());
    }

    @Test
    void credentialHeadersRoundTripInFreestyleConfiguration() throws Exception {
        registerSecret();
        FreeStyleProject project = j.createFreeStyleProject();
        project.getBuildersList().add(freestyleRequest("builder"));
        project.getPublishersList().add(new HttpRequestPublisher(freestyleRequest("publisher")));

        j.configRoundtrip(project);

        HttpRequest builder = project.getBuildersList().get(HttpRequest.class);
        HttpRequest publisher = project.getPublishersList().get(HttpRequestPublisher.class).getRequest();
        for (HttpRequest request : List.of(builder, publisher)) {
            List<HttpRequestCredentialHeader> headers = request.getCredentialHeaders();
            assertEquals(2, headers.size());
            assertEquals("Authorization", headers.get(0).getName());
            assertEquals("api-token", headers.get(0).getCredentialsId());
            assertEquals("Bearer ", headers.get(0).getPrefix());
            assertEquals("X-Api-Key", headers.get(1).getName());
            assertEquals("api-token", headers.get(1).getCredentialsId());
            assertEquals("", headers.get(1).getPrefix());
        }
        assertFalse(project.getConfigFile().asString().contains(TOKEN));
    }

    @Test
    void omittedPrefixInSavedConfigurationIsEmpty() {
        HttpRequestCredentialHeader header = (HttpRequestCredentialHeader) Items.XSTREAM2.fromXML("""
                <jenkins.plugins.http_request.util.HttpRequestCredentialHeader>
                  <name>X-Api-Key</name>
                  <credentialsId>api-token</credentialsId>
                </jenkins.plugins.http_request.util.HttpRequestCredentialHeader>
                """);
        assertEquals("", header.getPrefix());
    }

    private HttpRequest freestyleRequest(String entryPoint) {
        HttpRequest request = new HttpRequest(baseURL() + "/freestyle-headers/$BUILD_NUMBER");
        HttpRequestCredentialHeader authorization = new HttpRequestCredentialHeader("Authorization", "api-token");
        authorization.setPrefix("Bearer ");
        request.setCredentialHeaders(List.of(authorization, new HttpRequestCredentialHeader("X-Api-Key", "api-token")));
        request.setCustomHeaders(List.of(new HttpRequestNameValuePair("X-Entry-Point", entryPoint)));
        request.setConsoleLogResponseBody(true);
        return request;
    }

    private static StringCredentialsImpl registerSecret() {
        StringCredentialsImpl credential =
                new StringCredentialsImpl(CredentialsScope.GLOBAL, "api-token", "", Secret.fromString(TOKEN));
        SystemCredentialsProvider.getInstance().getCredentials().add(credential);
        return credential;
    }

    private static void assertTracked(StringCredentialsImpl credential, Run<?, ?> run) throws Exception {
        Fingerprint fingerprint = CredentialsProvider.getFingerprintOf(credential);
        assertNotNull(fingerprint, "Credential usage should be tracked");
        Fingerprint.RangeSet usage = fingerprint.getRangeSet(run.getParent());
        assertNotNull(usage);
        assertTrue(usage.includes(run.getNumber()));
    }

    private static void registerRedirect(String path, String location) {
        registerHandler(path, HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.setStatus(HttpStatus.FOUND_302);
                response.getHeaders().put(HttpHeader.LOCATION, location);
                callback.succeeded();
                return true;
            }
        });
    }

    private WorkflowRun runPipeline(Result expected, String script) throws Exception {
        WorkflowJob project = j.createProject(WorkflowJob.class);
        project.setDefinition(new CpsFlowDefinition(script, true));
        return j.assertBuildStatus(expected, project.scheduleBuild2(0).get());
    }
}
