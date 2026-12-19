package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.model.Cause.UserIdCause;
import hudson.model.FreeStyleProject;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestBuildParametersTest extends HttpRequestTestBase {

    @ParameterizedTest
    @EnumSource(value = HttpMode.class, names = {"GET", "HEAD", "OPTIONS"})
    void sendsBuildParametersOnlyInTheQuery(HttpMode mode) throws Exception {
        assertEquals(new ReceivedRequest("foo=value", ""), sendRequest(mode, null));
    }

    @Test
    void preservesExplicitGetBody() throws Exception {
        assertEquals(new ReceivedRequest("foo=value", "explicit body"), sendRequest(HttpMode.GET, "explicit body"));
    }

    @Test
    void preservesPostFormBody() throws Exception {
        assertEquals(new ReceivedRequest(null, "foo=value"), sendRequest(HttpMode.POST, null));
    }

    private ReceivedRequest sendRequest(HttpMode mode, String body) throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        registerHandler("/build-parameters", mode, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                received.set(new ReceivedRequest(request.getHttpURI().getQuery(), requestBody(request)));
                return okAllIsWell(response, callback);
            }
        });

        FreeStyleProject project = j.createFreeStyleProject();
        project.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("foo", "default")));
        HttpRequest request = new HttpRequest(baseURL() + "/build-parameters");
        request.setHttpMode(mode);
        request.setPassBuildParameters(true);
        request.setRequestBody(body);
        project.getBuildersList().add(request);
        j.configRoundtrip(project);

        j.assertBuildStatusSuccess(project.scheduleBuild2(0, new UserIdCause(),
                new ParametersAction(new StringParameterValue("foo", "value"))).get());
        return received.get();
    }

    private record ReceivedRequest(String query, String body) {}
}
