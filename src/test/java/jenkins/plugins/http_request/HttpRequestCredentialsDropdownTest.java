package jenkins.plugins.http_request;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;

import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;

import hudson.model.Describable;
import hudson.model.Descriptor;
import hudson.model.FreeStyleProject;
import hudson.model.Job;

import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The dropdowns of the authentication and proxy authentication fields list credentials,
 * so Jenkins serves them to POST requests only, which is also how the select box asks for them.
 */
@WithJenkins
class HttpRequestCredentialsDropdownTest {

    private static final String CREDENTIALS_ID = "dropdown-test";

    private JenkinsRule j;

    @BeforeEach
    void init(JenkinsRule j) throws Exception {
        this.j = j;
        Map<Domain, List<Credentials>> credentials = new HashMap<>();
        credentials.put(Domain.global(), List.of(
                new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, CREDENTIALS_ID, "", "user", "password")));
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(credentials);
    }

    @Test
    void buildStepDropdownsAreServedToPostOnly() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        assertServedToPostOnly(project, HttpRequest.class, "fillAuthenticationItems");
        assertServedToPostOnly(project, HttpRequest.class, "fillProxyAuthenticationItems");
    }

    @Test
    void pipelineStepDropdownsAreServedToPostOnly() throws Exception {
        WorkflowJob project = j.createProject(WorkflowJob.class, "proj");
        assertServedToPostOnly(project, HttpRequestStep.class, "fillAuthenticationItems");
        assertServedToPostOnly(project, HttpRequestStep.class, "fillProxyAuthenticationItems");
    }

    private void assertServedToPostOnly(Job<?, ?> project, Class<? extends Describable<?>> type, String method)
            throws Exception {
        Descriptor<?> descriptor = j.jenkins.getDescriptorOrDie(type);
        URL url = new URL(j.getURL(), project.getUrl() + descriptor.getDescriptorUrl() + "/" + method
                + "?url=http://localhost/");
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnFailingStatusCode(false);

        WebResponse post = wc.loadWebResponse(wc.addCrumb(new WebRequest(url, HttpMethod.POST)));
        assertThat(method + " answers POST", post.getStatusCode(), is(200));
        assertThat(method + " lists the credential", post.getContentAsString(), containsString(CREDENTIALS_ID));

        WebResponse get = wc.loadWebResponse(new WebRequest(url, HttpMethod.GET));
        assertThat(method + " rejects GET", get.getStatusCode(), anyOf(is(404), is(405)));
    }
}
