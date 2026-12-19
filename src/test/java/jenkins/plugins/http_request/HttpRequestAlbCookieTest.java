package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.logging.Level;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestAlbCookieTest extends HttpRequestTestBase {

    private static final String REPORTED_COOKIE =
            "AWSALBCORS=synthetic+alb/cookie"
                    + "; Expires=Tue, 31 Jan 2023 09:16:37 GMT; Path=/; SameSite=None; Secure";
    private static final String CONTROL_COOKIE = "invalid_cookie=1; Domain=unrelated.invalid; Path=/";
    private static final String COOKIE_WARNING = "Invalid cookie header";

    @Issue("JENKINS-70481")
    @Test
    void reportedAlbCookieDoesNotCauseWarningInPipeline() throws Exception {
        registerCookie("/reported-cookie", REPORTED_COOKIE);
        registerCookie("/control-cookie", CONTROL_COOKIE);

        try (LogRecorder logs = new LogRecorder()
                .record("org.apache.hc.client5.http.protocol.ResponseProcessCookies", Level.WARNING)
                .record("org.apache.http.client.protocol.ResponseProcessCookies", Level.WARNING)
                .capture(50)) {
            WorkflowRun reported = requestCookie("/reported-cookie", REPORTED_COOKIE, "reported");
            j.assertLogNotContains(COOKIE_WARNING, reported);
            j.assertLogNotContains("Cookie rejected", reported);
            assertTrue(logs.getMessages().isEmpty(), logs::toString);

            WorkflowRun control = requestCookie("/control-cookie", CONTROL_COOKIE, "control");
            j.assertLogNotContains(COOKIE_WARNING, control);
            assertTrue(logs.getMessages().stream()
                    .anyMatch(message -> message.contains("Cookie rejected") && message.contains("unrelated.invalid")),
                    () -> "Expected a warning for the incompatible cookie domain: " + logs.getMessages());
        }
    }

    private void registerCookie(String path, String cookie) {
        registerHandler(path, HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.getHeaders().put(HttpHeader.SET_COOKIE, cookie);
                return okAllIsWell(response, callback);
            }
        });
    }

    private WorkflowRun requestCookie(String path, String cookie, String jobName) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, jobName);
        job.setDefinition(new CpsFlowDefinition(
                "def response = httpRequest url: '" + baseURL() + path + "'\n"
                        + "assert response.status == 200\n"
                        + "assert response.headers['Set-Cookie'].contains('" + cookie + "')\n",
                true));
        return j.buildAndAssertSuccess(job);
    }
}
