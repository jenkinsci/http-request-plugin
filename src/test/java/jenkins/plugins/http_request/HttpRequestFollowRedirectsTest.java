package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.plugins.http_request.auth.FormAuthentication;
import jenkins.plugins.http_request.util.RequestAction;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;

class HttpRequestFollowRedirectsTest extends HttpRequestTestBase {

    private static final String LEGACY_CONFIG =
            "HttpRequestBackwardCompatibilityTest/oldConfigWithCustomHeadersShouldLoad/jobs/old/config.xml";
    private static final String OUTPUT_FILE = "redirect-response.txt";
    private static final String REDIRECT_BODY = "body from the redirect response";
    private static final String FINAL_BODY = "body from the redirect destination";

    @Test
    void savedFreestyleJobWithoutFollowRedirectsSavesFinalResponseBody() throws Exception {
        AtomicInteger destinationRequests = registerRedirectEndpoints();
        FreeStyleProject job = loadSavedJob("saved-default", "200", "");
        assertFalse(job.getConfigFile().asString().contains("followRedirects"));

        FreeStyleBuild run = j.buildAndAssertSuccess(job);

        assertEquals(1, destinationRequests.get());
        assertEquals(FINAL_BODY, run.getWorkspace().child(OUTPUT_FILE).readToString());
    }

    @Test
    void freestyleOptOutSurvivesConfigurationRoundTrip() throws Exception {
        AtomicInteger destinationRequests = registerRedirectEndpoints();
        FreeStyleProject job = loadSavedJob("saved-opt-out", "302", "<followRedirects>false</followRedirects>");

        j.configRoundtrip(job);
        FreeStyleBuild run = j.buildAndAssertSuccess(job);

        assertEquals(0, destinationRequests.get());
        assertEquals(REDIRECT_BODY, run.getWorkspace().child(OUTPUT_FILE).readToString());
    }

    @Test
    void pipelineOptOutReturnsTheRedirectResponse() throws Exception {
        AtomicInteger destinationRequests = registerRedirectEndpoints();
        WorkflowRun run = runPipelineOptOut("");

        j.assertLogContains("Response: 302 /redirect-destination " + REDIRECT_BODY, run);
        assertEquals(0, destinationRequests.get());
    }

    @Test
    void pipelineOptOutStillFollowsFormAuthenticationRedirects() throws Exception {
        AtomicInteger destinationRequests = registerRedirectEndpoints();
        AtomicInteger loginDestinationRequests = new AtomicInteger();
        registerHandler("/login", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                Response.sendRedirect(request, response, callback, 302, "/login-session", false);
                return true;
            }
        });
        registerHandler("/login-session", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                loginDestinationRequests.incrementAndGet();
                return okAllIsWell(response, callback);
            }
        });
        RequestAction login = new RequestAction(URI.create(baseURL() + "/login").toURL(), HttpMode.GET, null, List.of());
        HttpRequestGlobalConfig.get().setFormAuthentications(List.of(new FormAuthentication("local-login", List.of(login))));

        WorkflowRun run = runPipelineOptOut(", authentication: 'local-login'");

        j.assertLogContains("Response: 302 /redirect-destination " + REDIRECT_BODY, run);
        assertEquals(1, loginDestinationRequests.get());
        assertEquals(0, destinationRequests.get());
    }

    private AtomicInteger registerRedirectEndpoints() {
        AtomicInteger destinationRequests = new AtomicInteger();
        registerHandler("/redirect-start", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.setStatus(HttpStatus.FOUND_302);
                response.getHeaders().put(HttpHeader.LOCATION, "/redirect-destination");
                Content.Sink.write(response, true, REDIRECT_BODY, callback);
                return true;
            }
        });
        registerHandler("/redirect-destination", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                destinationRequests.incrementAndGet();
                return okText(response, FINAL_BODY, callback);
            }
        });
        return destinationRequests;
    }

    private FreeStyleProject loadSavedJob(String name, String responseCode, String redirectSetting) throws IOException {
        try (InputStream fixture = HttpRequestFollowRedirectsTest.class.getResourceAsStream(LEGACY_CONFIG)) {
            assertNotNull(fixture);
            String xml = new String(fixture.readAllBytes(), UTF_8)
                    .replace("<url>url</url>", "<url>" + baseURL() + "/redirect-start</url>")
                    .replace("<httpMode>POST</httpMode>", "<httpMode>GET</httpMode>" + redirectSetting)
                    .replace("<outputFile></outputFile>", "<outputFile>" + OUTPUT_FILE + "</outputFile>")
                    .replace("<validResponseCodes>100:399</validResponseCodes>",
                            "<validResponseCodes>" + responseCode + "</validResponseCodes>");
            try (var config = new ByteArrayInputStream(xml.getBytes(UTF_8))) {
                return (FreeStyleProject) j.jenkins.createProjectFromXML(name, config);
            }
        }
    }

    private WorkflowRun runPipelineOptOut(String authentication) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def response = httpRequest url: '%s/redirect-start',
                    followRedirects: false, validResponseCodes: '302'%s
                echo('Response: ' + response.status + ' ' + response.headers['Location'][0] + ' ' + response.content)
                """.formatted(baseURL(), authentication), true));
        return j.buildAndAssertSuccess(job);
    }
}
