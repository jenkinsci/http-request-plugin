package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import hudson.EnvVars;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import java.io.IOException;
import java.net.InetSocketAddress;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.StepConfigTester;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class HttpRequestEnvironmentProxyTest extends HttpRequestTestBase {

    @Test
    @Timeout(180)
    void agentEnvironmentProxyRespectsOptInBypassAndExplicitProxyPrecedence() throws Exception {
        registerHandler("/origin", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                return okText(response, "origin", callback);
            }
        });

        HttpServer environmentProxy = HttpServer.create();
        HttpServer explicitProxy = HttpServer.create();
        try {
            String environmentProxyUrl = startProxy(environmentProxy, "environment proxy");
            String explicitProxyUrl = startProxy(explicitProxy, "explicit proxy");
            j.createOnlineSlave(Label.get("proxy-agent"),
                    new EnvVars("HTTP_PROXY", environmentProxyUrl, "NO_PROXY", "localhost"));

            String bypassedUrl = baseURL() + "/origin";
            String nonBypassedBaseUrl = baseURL().replace("localhost", "127.0.0.1");
            environmentProxy.createContext("/redirect", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Location", bypassedUrl);
                    exchange.sendResponseHeaders(302, -1);
                }
            });
            String proxiedUrl = nonBypassedBaseUrl + "/origin";
            WorkflowJob job = j.createProject(WorkflowJob.class);
            job.setDefinition(new CpsFlowDefinition("""
                    node('proxy-agent') {
                        def defaultResponse = httpRequest(url: '%s')
                        echo "Default: ${defaultResponse.content}"
                        def proxyResponse = httpRequest(url: '%s', useEnvironmentProxy: true)
                        echo "Environment: ${proxyResponse.content}"
                        def bypassResponse = httpRequest(url: '%s', useEnvironmentProxy: true)
                        echo "Bypass: ${bypassResponse.content}"
                        def explicitResponse = httpRequest(
                            url: '%s', useEnvironmentProxy: true, httpProxy: '%s')
                        echo "Explicit: ${explicitResponse.content}"
                        def redirectedResponse = httpRequest(url: '%s/redirect', useEnvironmentProxy: true)
                        echo "Redirect: ${redirectedResponse.content}"
                    }
                    """.formatted(proxiedUrl, proxiedUrl, bypassedUrl, bypassedUrl, explicitProxyUrl,
                            nonBypassedBaseUrl), true));

            WorkflowRun run = j.buildAndAssertSuccess(job);
            j.assertLogContains("Default: origin", run);
            j.assertLogContains("Environment: environment proxy", run);
            j.assertLogContains("Bypass: origin", run);
            j.assertLogContains("Explicit: explicit proxy", run);
            j.assertLogContains("Redirect: origin", run);
        } finally {
            explicitProxy.stop(0);
            environmentProxy.stop(0);
        }
    }

    @Test
    void preservesOptInInPipelineAndFreestyleConfiguration() throws Exception {
        HttpRequestStep step = new HttpRequestStep(baseURL());
        step.setUseEnvironmentProxy(true);
        assertTrue(new StepConfigTester(j).configRoundTrip(step).isUseEnvironmentProxy());

        HttpRequest builder = new HttpRequest(baseURL());
        builder.setUseEnvironmentProxy(true);
        FreeStyleProject project = j.createFreeStyleProject();
        project.getBuildersList().add(builder);
        j.configRoundtrip(project);
        assertTrue(project.getBuildersList().get(HttpRequest.class).isUseEnvironmentProxy());
    }

    private static String startProxy(HttpServer proxy, String body) throws IOException {
        proxy.bind(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            try (exchange) {
                byte[] bytes = body.getBytes(UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        proxy.start();
        return "http://127.0.0.1:" + proxy.getAddress().getPort();
    }
}
