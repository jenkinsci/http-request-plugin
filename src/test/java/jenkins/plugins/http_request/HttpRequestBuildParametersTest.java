package jenkins.plugins.http_request;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.model.Cause.UserIdCause;
import hudson.model.FreeStyleProject;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import jenkins.plugins.http_request.util.HttpRequestQueryParameter;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sendsExplicitQueryParametersFromFreestyleBuilderOrPublisher(boolean publisher) throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        registerHandler("/explicit-query", HttpMode.POST, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                received.set(new ReceivedRequest(request.getHttpURI().getQuery(), requestBody(request)));
                return okAllIsWell(response, callback);
            }
        });
        FreeStyleProject project = j.createFreeStyleProject();
        project.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("foo", "default")));
        HttpRequest request = new HttpRequest(baseURL() + "/explicit-query?old=%2f%2B#client");
        request.setHttpMode(HttpMode.POST);
        request.setRequestBody("original body");
        request.setQueryParameters(List.of(query("tag", "first"), query("tag", "second"),
                query("search", "${foo}"), query("name-${foo}", "ok"), query("empty", "")));
        if (publisher) {
            project.getPublishersList().add(new HttpRequestPublisher(request));
        } else {
            project.getBuildersList().add(request);
        }
        j.configRoundtrip(project);

        j.assertBuildStatusSuccess(project.scheduleBuild2(0, new UserIdCause(),
                new ParametersAction(new StringParameterValue("foo", "caf\u00e9 & a+b"))).get());
        assertEquals(new ReceivedRequest("old=%2f%2B&tag=first&tag=second&search=caf%C3%A9%20%26%20a%2Bb"
                + "&name-caf%C3%A9%20%26%20a%2Bb=ok&empty=",
                "original body"), received.get());
    }

    @Test
    void appendsExplicitQueryAfterAutomaticBuildParameters() throws Exception {
        AtomicReference<String> received = new AtomicReference<>();
        registerHandler("/combined-query", HttpMode.GET, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) {
                received.set(request.getHttpURI().getQuery());
                return okAllIsWell(response, callback);
            }
        });
        FreeStyleProject project = j.createFreeStyleProject();
        project.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("foo", "default")));
        HttpRequest request = new HttpRequest(baseURL() + "/combined-query?old=value");
        request.setHttpMode(HttpMode.GET);
        request.setPassBuildParameters(true);
        request.setQueryParameters(List.of(query("foo", "second")));
        project.getBuildersList().add(request);
        j.configRoundtrip(project);

        j.assertBuildStatusSuccess(project.scheduleBuild2(0, new UserIdCause(),
                new ParametersAction(new StringParameterValue("foo", "first"))).get());
        assertEquals("old=value&foo=first&foo=second", received.get());
    }

    @Test
    void preservesAutomaticPostBodyWithExplicitQueryParameters() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        registerHandler("/post-query", HttpMode.POST, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                received.set(new ReceivedRequest(request.getHttpURI().getQuery(), requestBody(request)));
                return okAllIsWell(response, callback);
            }
        });
        FreeStyleProject project = j.createFreeStyleProject();
        project.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("foo", "default")));
        HttpRequest request = new HttpRequest(baseURL() + "/post-query");
        request.setHttpMode(HttpMode.POST);
        request.setPassBuildParameters(true);
        request.setQueryParameters(List.of(query("page", "2")));
        project.getBuildersList().add(request);
        j.configRoundtrip(project);

        j.assertBuildStatusSuccess(project.scheduleBuild2(0, new UserIdCause(),
                new ParametersAction(new StringParameterValue("foo", "value"))).get());
        assertEquals(new ReceivedRequest("page=2", "foo=value"), received.get());
    }

    private static HttpRequestQueryParameter query(String name, String value) {
        HttpRequestQueryParameter parameter = new HttpRequestQueryParameter(name);
        parameter.setValue(value);
        return parameter;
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
