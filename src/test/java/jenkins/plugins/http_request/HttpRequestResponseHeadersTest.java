package jenkins.plugins.http_request;

import static java.util.concurrent.TimeUnit.SECONDS;

import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpRequestResponseHeadersTest extends HttpRequestTestBase {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readsSingleResponseHeadersInSandbox(boolean remote) throws Exception {
        registerHandler("/response-headers", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                response.getHeaders().add("X-Example", "first");
                response.getHeaders().add("X-Example", "second");
                return okAllIsWell(response, callback);
            }
        });

        String handle = remote ? "LEAVE_OPEN" : "STRING";
        String script = """
                def response = httpRequest url: '%s/response-headers', responseHandle: '%s'
                try {
                    assert response.getHeader('x-example') == 'first'
                    assert response.getHeader('X-EXAMPLE') == 'first'
                    assert response.getHeader('X-Missing') == null
                    assert response.headers['X-Example'] == ['first', 'second']
                } finally {
                    response.close()
                }
                """.formatted(baseURL(), handle);
        if (remote) {
            String label = j.createOnlineSlave().getSelfLabel().getName();
            script = "node('" + label + "') {\n" + script + "\n}";
        }
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition(script, true));
        j.assertBuildStatusSuccess(job.scheduleBuild2(0).get(60, SECONDS));
    }
}
