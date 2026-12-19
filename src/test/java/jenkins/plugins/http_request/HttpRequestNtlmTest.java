package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleProject;
import hudson.model.Result;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.steps.StepConfigTester;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestNtlmTest extends HttpRequestTestBase {

    @Test
    void freestyleConfigurationRetainsNtlmOption() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        HttpRequest builder = new HttpRequest("http://example.test/");
        HttpRequest publisher = new HttpRequest("http://example.test/");
        assertFalse(builder.isUseNtlm());
        builder.setUseNtlm(true);
        publisher.setUseNtlm(true);
        project.getBuildersList().add(builder);
        project.getPublishersList().add(new HttpRequestPublisher(publisher));

        j.configRoundtrip(project);
        assertTrue(project.getBuildersList().get(HttpRequest.class).isUseNtlm());
        assertTrue(project.getPublishersList().get(HttpRequestPublisher.class).getRequest().isUseNtlm());
    }

    @Test
    void pipelineConfigurationRetainsNtlmOption() throws Exception {
        HttpRequestStep step = new HttpRequestStep("http://example.test/");
        assertFalse(step.isUseNtlm());
        assertFalse(new StepConfigTester(j).configRoundTrip(step).isUseNtlm());
        step.setUseNtlm(true);
        assertTrue(new StepConfigTester(j).configRoundTrip(step).isUseNtlm());
    }

    @Test
    void ntlmRespectsConfiguredResponseTimeout() throws Exception {
        WorkflowJob job = slowRequest(1);
        var run = j.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0).get());
        j.assertLogContains("Using authentication: ntlm-user", run);
        j.assertLogContains("Read timed out", run);
    }

    @Test
    void ntlmAllowsSlowResponseWhenTimeoutDisabled() throws Exception {
        WorkflowJob job = slowRequest(0);
        var run = j.buildAndAssertSuccess(job);
        j.assertLogContains("Using authentication: ntlm-user", run);
        j.assertLogContains("Success: Status code 200", run);
    }

    private WorkflowJob slowRequest(int timeout) throws Exception {
        registerBasicCredential("ntlm-user", "DOMAIN\\user", "password");
        registerHandler("/slow-response", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                try {
                    Thread.sleep(3000);
                    return okAllIsWell(response, callback);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    callback.failed(e);
                    return true;
                }
            }
        });
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                httpRequest url: '%s/slow-response', authentication: 'ntlm-user', useNtlm: true, timeout: %d
                """.formatted(baseURL(), timeout), true));
        return job;
    }
}
