package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.model.Label;
import hudson.model.Result;
import hudson.util.Secret;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jenkins.plugins.http_request.util.HttpRequestCredentialHeader;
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
        registerSecret();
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

    private static void registerSecret() {
        SystemCredentialsProvider.getInstance().getCredentials().add(
                new StringCredentialsImpl(CredentialsScope.GLOBAL, "api-token", "", Secret.fromString(TOKEN)));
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
