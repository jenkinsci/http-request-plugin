package jenkins.plugins.http_request;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import hudson.AbortException;
import java.io.IOException;
import java.util.List;
import jenkins.plugins.http_request.util.HttpRequestFormDataPart;
import jenkins.plugins.http_request.util.HttpRequestFormParameter;
import jenkins.plugins.http_request.util.HttpRequestNameValuePair;
import org.apache.hc.core5.http.ContentType;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class HttpRequestFormParametersTest extends HttpRequestTestBase {
    @ParameterizedTest
    @EnumSource(value = HttpMode.class, names = {"POST", "PUT", "PATCH"})
    void sendsUtf8FormParameters(HttpMode method) throws Exception {
        registerHandler("/form-fields", method, new SimpleHandler() {
            @Override
            boolean doHandle(Request request, Response response, Callback callback) throws IOException {
                ContentType type = ContentType.parse(request.getHeaders().get(HttpHeader.CONTENT_TYPE));
                assertEquals(ContentType.APPLICATION_FORM_URLENCODED.getMimeType(), type.getMimeType());
                assertEquals(UTF_8, type.getCharset());
                assertEquals("format=json&page=2&sort=a%20b", request.getHttpURI().getQuery());
                return okText(response, requestBody(request), callback);
            }
        });

        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition("""
                def response = httpRequest url: '%s/form-fields?format=json',
                    httpMode: '%s', queryParameters: [[name: 'page', value: '2']],
                    queryParametersMap: [sort: 'a b'],
                    formParameters: [[name: 'caf\u00e9 & search', value: 'Z\u00fcrich / + %%'],
                                     [name: 'tag', value: 'first'], [name: 'tag', value: 'second'],
                                     [name: 'empty', value: ''], [name: 'unset']]
                echo "Form: ${response.content}"
                """.formatted(baseURL(), method), true));
        var run = j.buildAndAssertSuccess(job);
        j.assertLogContains("Form: caf%C3%A9+%26+search=Z%C3%BCrich+%2F+%2B+%25"
                + "&tag=first&tag=second&empty=&unset=", run);
    }

    @Test
    void rejectsConflictingBodySources() {
        HttpRequestStep step = withFormParameters();
        step.setRequestBody("body");
        assertThrows(AbortException.class, step::resolveBody);
        step.setRequestBody("");
        step.setUploadFile("file.txt");
        assertThrows(AbortException.class, step::resolveBody);
        step.setUploadFile(null);
        step.setFormData(List.of(new HttpRequestFormDataPart(null, "part", null, null, "value")));
        assertThrows(AbortException.class, step::resolveBody);
    }

    @Test
    void rejectsUnsupportedMethodAndContentType() {
        HttpRequestStep step = withFormParameters();
        step.setHttpMode(HttpMode.GET);
        assertThrows(AbortException.class, step::resolveBody);
        step.setHttpMode(HttpMode.POST);
        step.setContentType(MimeType.APPLICATION_JSON);
        assertThrows(AbortException.class, step::resolveHeaders);
        step.setContentType(MimeType.NOT_SET);
        step.setCustomHeaders(List.of(new HttpRequestNameValuePair("Content-Type", "text/plain")));
        assertThrows(AbortException.class, step::resolveHeaders);
    }

    @Test
    void leavesExistingBodyAndTypeAloneWhenFormParametersAreEmpty() throws Exception {
        HttpRequestStep step = new HttpRequestStep("https://example.test/");
        step.setHttpMode(HttpMode.POST);
        step.setRequestBody("existing body");
        step.setContentType(MimeType.APPLICATION_JSON);
        assertEquals("existing body", step.resolveBody());
        assertEquals(MimeType.APPLICATION_JSON.getContentType().toString(), step.resolveHeaders().get(0).getValue());
    }

    private static HttpRequestStep withFormParameters() {
        HttpRequestStep step = new HttpRequestStep("https://example.test/");
        step.setHttpMode(HttpMode.POST);
        HttpRequestFormParameter parameter = new HttpRequestFormParameter("field");
        parameter.setValue("value");
        step.setFormParameters(List.of(parameter));
        return step;
    }
}
