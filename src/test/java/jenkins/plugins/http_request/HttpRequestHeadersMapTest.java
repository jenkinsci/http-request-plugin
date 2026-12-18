package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.model.Items;
import hudson.model.Result;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;

class HttpRequestHeadersMapTest extends HttpRequestTestBase {

    @Test
    void sendsAMapWithExistingHeadersAndMasksAuthorization() throws Exception {
        AtomicReference<HttpFields> received = new AtomicReference<>();
        registerHandler("/headers-map", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                received.set(request.getHeaders());
                return okAllIsWell(response, callback);
            }
        });

        WorkflowRun run = runPipeline(Result.SUCCESS, """
                def headerName = 'X-Request-ID'
                def suffix = '47'
                def requestHeaders = [(headerName): "req-${suffix}", 'aUtHoRiZaTiOn': 'map-secret-for-test']
                httpRequest url: '%s/headers-map', acceptType: 'APPLICATION_JSON',
                    headersMap: requestHeaders,
                    customHeaders: [
                        [name: 'X-Repeat', value: 'first'],
                        [name: 'X-Repeat', value: 'second'],
                        [name: 'X-Masked', value: 'custom-secret-for-test', maskValue: true]
                    ]
                """.formatted(baseURL()));

        HttpFields headers = received.get();
        assertEquals("req-47", headers.get("X-Request-ID"));
        assertEquals("application/json", headers.get("Accept"));
        assertEquals(List.of("first", "second"), headers.getValuesList("X-Repeat"));
        assertEquals("map-secret-for-test", headers.get("Authorization"));
        assertEquals("custom-secret-for-test", headers.get("X-Masked"));
        j.assertLogContains("aUtHoRiZaTiOn: *****", run);
        j.assertLogContains("X-Masked: *****", run);
        j.assertLogNotContains("map-secret-for-test", run);
        j.assertLogNotContains("custom-secret-for-test", run);
    }

    @Test
    void rejectsAnOverlapWithCustomHeadersBeforeSending() throws Exception {
        AtomicInteger requests = countRequests();
        WorkflowRun run = runPipeline(Result.FAILURE, """
                httpRequest url: '%s/headers-map',
                    customHeaders: [[name: 'X-Request-ID', value: 'listed']],
                    headersMap: ['x-request-id': 'mapped']
                """.formatted(baseURL()));

        j.assertLogContains("Conflicting header 'x-request-id' in headersMap", run);
        assertEquals(0, requests.get());
    }

    @Test
    void rejectsAnOverlapWithCredentialHeadersBeforeSending() throws Exception {
        AtomicInteger requests = countRequests();
        WorkflowRun run = runPipeline(Result.FAILURE, """
                httpRequest url: '%s/headers-map',
                    headersMap: ['X-Api-Key': 'mapped'],
                    credentialHeaders: [[name: 'x-api-key', credentialsId: 'unused-secret']]
                """.formatted(baseURL()));

        j.assertLogContains("Conflicting header 'x-api-key'", run);
        assertEquals(0, requests.get());
    }

    @Test
    void retainsHeadersMapWhenJenkinsSerializesTheStep() {
        HttpRequestStep step = new HttpRequestStep(baseURL() + "/headers-map");
        step.setHeadersMap(Map.of("X-Request-ID", "request-47"));

        String xml = Items.XSTREAM2.toXML(step);
        HttpRequestStep restored = (HttpRequestStep) Items.XSTREAM2.fromXML(xml);

        assertEquals(Map.of("X-Request-ID", "request-47"), restored.getHeadersMap());
    }

    private AtomicInteger countRequests() {
        AtomicInteger requests = new AtomicInteger();
        registerHandler("/headers-map", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                requests.incrementAndGet();
                return okAllIsWell(response, callback);
            }
        });
        return requests;
    }

    private WorkflowRun runPipeline(Result expected, String script) throws Exception {
        WorkflowJob project = j.createProject(WorkflowJob.class);
        project.setDefinition(new CpsFlowDefinition(script, true));
        return j.assertBuildStatus(expected, project.scheduleBuild2(0).get());
    }
}
