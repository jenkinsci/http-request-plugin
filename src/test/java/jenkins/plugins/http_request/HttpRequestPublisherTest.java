package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.AbstractProject;
import hudson.model.BuildListener;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Result;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.BuildStepMonitor;
import hudson.tasks.Publisher;
import hudson.tasks.Recorder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jenkins.plugins.http_request.util.HttpRequestNameValuePair;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.FailureBuilder;
import org.jvnet.hudson.test.TestExtension;

class HttpRequestPublisherTest extends HttpRequestTestBase {

    @Test
    void supportsEveryHttpMode() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        AtomicInteger calls = new AtomicInteger();

        for (HttpMode mode : HttpMode.values()) {
            String path = "/publisher-" + mode;
            registerHandler(path, mode, new SimpleHandler() {
                @Override
                boolean doHandle(Request request, Response response, Callback callback) {
                    assertEquals(mode.name(), request.getMethod());
                    calls.incrementAndGet();
                    return okAllIsWell(response, callback);
                }
            });
            HttpRequest request = new HttpRequest(baseURL() + path);
            request.setHttpMode(mode);
            project.getPublishersList().clear();
            project.getPublishersList().add(new HttpRequestPublisher(request));
            j.buildAndAssertSuccess(project);
        }

        assertEquals(HttpMode.values().length, calls.get());
    }

    @Test
    void publishesFromAgentWithCredentialsAndExpandedRequest() throws Exception {
        registerBasicCredential("publisher-credential", "username1", "password1");
        String expectedAuthorization = "Basic " + Base64.getEncoder().encodeToString(
                "username1:password1".getBytes(StandardCharsets.UTF_8));
        registerHandler("/publisher-agent", HttpMode.POST, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                assertEquals(expectedAuthorization, request.getHeaders().get(HttpHeader.AUTHORIZATION));
                assertEquals("1", request.getHeaders().get("X-Build-Number"));
                assertEquals("build=1", requestBody(request));
                return okText(response, "publisher accepted", callback);
            }
        });

        Label label = Label.get("publisher-agent");
        j.createOnlineSlave(label);
        FreeStyleProject project = j.createFreeStyleProject();
        project.setAssignedLabel(label);
        HttpRequest request = new HttpRequest(baseURL() + "/publisher-agent");
        request.setHttpMode(HttpMode.POST);
        request.setAuthentication("publisher-credential");
        request.setRequestBody("build=$BUILD_NUMBER");
        request.setCustomHeaders(List.of(new HttpRequestNameValuePair("X-Build-Number", "$BUILD_NUMBER")));
        request.setValidResponseContent("publisher accepted");
        request.setOutputFile("publisher-response.txt");
        project.getPublishersList().add(new HttpRequestPublisher(request));

        var build = j.buildAndAssertSuccess(project);
        var workspace = build.getWorkspace();
        assertNotNull(workspace);
        assertEquals("publisher accepted", workspace.child("publisher-response.txt").readToString());
    }

    @Test
    void followsConfiguredPostBuildOrder() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        AtomicReference<Result> resultAtRequest = new AtomicReference<>();
        registerHandler("/publisher-result", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                resultAtRequest.set(project.getLastBuild().getResult());
                return okAllIsWell(response, callback);
            }
        });

        HttpRequestPublisher publisher = new HttpRequestPublisher(new HttpRequest(baseURL() + "/publisher-result"));
        MarkUnstableRecorder recorder = new MarkUnstableRecorder();
        assertTrue(Publisher.all().indexOf(recorder.getDescriptor()) < Publisher.all().indexOf(publisher.getDescriptor()));
        project.getPublishersList().add(recorder);
        project.getPublishersList().add(publisher);

        j.assertBuildStatus(Result.UNSTABLE, project.scheduleBuild2(0).get());
        assertEquals(Result.UNSTABLE, resultAtRequest.get());

        project.getPublishersList().clear();
        project.getPublishersList().add(publisher);
        project.getPublishersList().add(recorder);

        j.assertBuildStatus(Result.UNSTABLE, project.scheduleBuild2(0).get());
        assertEquals(Result.SUCCESS, resultAtRequest.get());
    }

    @Test
    void publishesEvenWhenABuildStepFails() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        registerHandler("/publisher-failed-build", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                calls.incrementAndGet();
                return okAllIsWell(response, callback);
            }
        });

        FreeStyleProject project = j.createFreeStyleProject();
        project.getBuildersList().add(new FailureBuilder());
        project.getPublishersList().add(new HttpRequestPublisher(new HttpRequest(baseURL() + "/publisher-failed-build")));

        j.assertBuildStatus(Result.FAILURE, project.scheduleBuild2(0).get());
        assertEquals(1, calls.get());
    }

    @Test
    void rejectedResponseFailsBuild() throws Exception {
        Registers.registerInvalidStatusCode();
        FreeStyleProject project = j.createFreeStyleProject();
        project.getPublishersList().add(new HttpRequestPublisher(new HttpRequest(baseURL() + "/invalidStatusCode")));

        var build = j.assertBuildStatus(Result.FAILURE, project.scheduleBuild2(0).get());
        j.assertLogContains("Status code 400 is not in the accepted range", build);
    }

    @Test
    void configurationRoundTripKeepsRequestOptions() throws Exception {
        registerBasicCredential("request-credential", "user", "password");
        registerBasicCredential("proxy-credential", "proxy", "password");
        HttpRequest request = new HttpRequest("http://example.test/notify");
        request.setHttpMode(HttpMode.PATCH);
        request.setAuthentication("request-credential");
        request.setHttpProxy("http://proxy.example.test:3128");
        request.setProxyAuthentication("proxy-credential");
        request.setRequestBody("notification");
        request.setContentType(MimeType.TEXT_PLAIN);
        request.setCustomHeaders(List.of(new HttpRequestNameValuePair("X-Example", "value", true)));
        request.setValidResponseCodes("202");
        request.setValidResponseContent("accepted");
        request.setOutputFile("response.txt");
        request.setWriteOutputFileOnInvalidStatus(true);
        request.setUseEnvironmentProxy(true);
        request.setFollowRedirects(false);
        request.setTimeout(25);
        FreeStyleProject project = j.createFreeStyleProject();
        project.getPublishersList().add(new HttpRequestPublisher(request));

        j.configRoundtrip(project);

        HttpRequest reload = project.getPublishersList().get(HttpRequestPublisher.class).getRequest();
        j.assertEqualBeans(request, reload,
                "url,httpMode,authentication,httpProxy,proxyAuthentication,requestBody,contentType,"
                        + "validResponseCodes,validResponseContent,outputFile,writeOutputFileOnInvalidStatus,"
                        + "useEnvironmentProxy,followRedirects,timeout");
        assertEquals(1, reload.getCustomHeaders().size());
        HttpRequestNameValuePair header = reload.getCustomHeaders().get(0);
        assertEquals("X-Example", header.getName());
        assertEquals("value", header.getValue());
        assertTrue(header.getMaskValue());
    }

    public static final class MarkUnstableRecorder extends Recorder {
        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
            build.setResult(Result.UNSTABLE);
            return true;
        }

        @Override
        public BuildStepMonitor getRequiredMonitorService() {
            return BuildStepMonitor.NONE;
        }

        @TestExtension("followsConfiguredPostBuildOrder")
        public static final class DescriptorImpl extends BuildStepDescriptor<Publisher> {
            @Override
            public boolean isApplicable(Class<? extends AbstractProject> jobType) {
                return true;
            }

            @NonNull
            @Override
            public String getDisplayName() {
                return "Mark unstable";
            }
        }
    }
}
