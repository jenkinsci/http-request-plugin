package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.model.Cause.UserIdCause;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestExpandedFilePathsTest extends HttpRequestTestBase {

    @TempDir
    private Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void ignoresBlankExpandedOutputPath(String value) throws Exception {
        HttpRequest request = outputRequest();
        request.setConsoleLogResponseBody(true);
        var build = run(request, value, false);
        j.assertLogContains(ALL_IS_WELL, build);
        j.assertLogNotContains("Saving response body to", build);
    }

    @Test
    void savesToNonblankExpandedOutputPath() throws Exception {
        var build = run(outputRequest(), "response.txt", false);
        assertEquals(ALL_IS_WELL, Objects.requireNonNull(build.getWorkspace()).child("response.txt").readToString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void ignoresBlankExpandedUploadPath(String value) throws Exception {
        AtomicReference<String> body = registerBodyReceiver();
        HttpRequest request = uploadRequest();
        request.setRequestBody("original body");
        run(request, value, true);
        assertEquals("original body", body.get());
    }

    @Test
    void uploadsNonblankExpandedPath() throws Exception {
        AtomicReference<String> body = registerBodyReceiver();
        HttpRequest request = uploadRequest();
        Path file = Files.writeString(temporary.resolve("upload.txt"), "file contents");
        run(request, file.toString(), true);
        assertEquals("file contents", body.get());
    }

    private HttpRequest outputRequest() {
        registerHandler("/download", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                return okAllIsWell(response, callback);
            }
        });
        HttpRequest request = new HttpRequest(baseURL() + "/download");
        request.setOutputFile("${PATH_VALUE}");
        return request;
    }

    private HttpRequest uploadRequest() {
        HttpRequest request = new HttpRequest(baseURL() + "/upload");
        request.setHttpMode(HttpMode.POST);
        request.setWrapAsMultipart(false);
        request.setUploadFile("${PATH_VALUE}");
        return request;
    }

    private AtomicReference<String> registerBodyReceiver() {
        AtomicReference<String> body = new AtomicReference<>();
        registerHandler("/upload", HttpMode.POST, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                body.set(requestBody(request));
                return okAllIsWell(response, callback);
            }
        });
        return body;
    }

    private FreeStyleBuild run(HttpRequest request, String value, boolean publisher) throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        project.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("PATH_VALUE", "default")));
        if (publisher) {
            project.getPublishersList().add(new HttpRequestPublisher(request));
        } else {
            project.getBuildersList().add(request);
        }
        j.configRoundtrip(project);
        return j.assertBuildStatusSuccess(project.scheduleBuild2(0, new UserIdCause(),
                new ParametersAction(new StringParameterValue("PATH_VALUE", value))).get());
    }
}
