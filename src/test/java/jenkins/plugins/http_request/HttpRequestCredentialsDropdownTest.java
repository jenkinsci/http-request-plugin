package jenkins.plugins.http_request;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.domains.HostnameSpecification;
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

    @Test
    void proxyDropdownIncludesProxyAndLegacyTargetCredentials() throws Exception {
        Map<Domain, List<Credentials>> credentials = new HashMap<>();
        credentials.put(Domain.global(), List.of(credential(CREDENTIALS_ID)));
        credentials.put(domain("proxy.test"), List.of(credential("proxy-domain-id")));
        credentials.put(domain("destination.test"), List.of(credential("legacy-target-id")));
        credentials.put(domain("unrelated.test"), List.of(credential("unrelated-domain-id")));
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(credentials);

        FreeStyleProject freestyle = j.createFreeStyleProject();
        WorkflowJob pipeline = j.createProject(WorkflowJob.class, "proxy-dropdown");
        assertProxyDomains(freestyle, HttpRequest.class);
        assertProxyDomains(pipeline, HttpRequestStep.class);
    }

    private void assertProxyDomains(Job<?, ?> project, Class<? extends Describable<?>> type) throws Exception {
        Descriptor<?> descriptor = j.jenkins.getDescriptorOrDie(type);
        URL url = new URL(j.getURL(), project.getUrl() + descriptor.getDescriptorUrl()
                + "/fillProxyAuthenticationItems?httpProxy=http://proxy.test:8080&url=http://destination.test/");
        JenkinsRule.WebClient wc = j.createWebClient();
        WebResponse response = wc.loadWebResponse(wc.addCrumb(new WebRequest(url, HttpMethod.POST)));
        assertThat(response.getStatusCode(), is(200));
        assertThat(response.getContentAsString(), containsString("proxy-domain-id"));
        assertThat(response.getContentAsString(), containsString("legacy-target-id"));
        assertThat(response.getContentAsString(), containsString(CREDENTIALS_ID));
        assertThat(response.getContentAsString().split("\"" + CREDENTIALS_ID + "\"", -1).length, is(2));
        assertThat(response.getContentAsString(), not(containsString("unrelated-domain-id")));
    }

    private static Domain domain(String hostname) {
        return new Domain(hostname, "", List.of(new HostnameSpecification(hostname, null)));
    }

    private static Credentials credential(String id) throws Descriptor.FormException {
        return new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, id, "", "user", "password");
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
