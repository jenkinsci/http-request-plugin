package jenkins.plugins.http_request;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import java.io.InputStream;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SecretBytes;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.domains.HostnameSpecification;
import com.cloudbees.plugins.credentials.impl.CertificateCredentialsImpl;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;

import hudson.model.Describable;
import hudson.model.Descriptor;
import hudson.model.FreeStyleProject;
import hudson.model.Job;
import hudson.util.Secret;

import jenkins.plugins.http_request.auth.FormAuthentication;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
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
    private static final String CERTIFICATE_ID = "client-certificate";
    private static final String SCOPED_CERTIFICATE_ID = "localhost-certificate";
    private static final String UNRELATED_CERTIFICATE_ID = "unrelated-certificate";
    private static final String SECRET_TEXT_ID = "header-token";
    private static final String FORM_KEY_NAME = "form-login";

    private JenkinsRule j;

    @BeforeEach
    void init(JenkinsRule j) throws Exception {
        this.j = j;
        Map<Domain, List<Credentials>> credentials = new HashMap<>();
        try (InputStream keystore = Objects.requireNonNull(getClass().getResourceAsStream("test.p12"))) {
            SecretBytes bytes = SecretBytes.fromRawBytes(keystore.readAllBytes());
            credentials.put(Domain.global(), List.of(credential(CREDENTIALS_ID),
                    certificate(CERTIFICATE_ID, bytes),
                    new StringCredentialsImpl(CredentialsScope.GLOBAL, SECRET_TEXT_ID, "", Secret.fromString("test-token"))));
            credentials.put(domain("localhost"), List.of(certificate(SCOPED_CERTIFICATE_ID, bytes)));
            credentials.put(domain("unrelated.test"), List.of(certificate(UNRELATED_CERTIFICATE_ID, bytes)));
        }
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(credentials);
        HttpRequestGlobalConfig.get().setFormAuthentications(List.of(new FormAuthentication(FORM_KEY_NAME, List.of())));
    }

    @Test
    void buildStepDropdownsAreServedToPostOnly() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        assertAuthenticationAndProxyChoices(project, HttpRequest.class);
    }

    @Test
    void pipelineStepDropdownsAreServedToPostOnly() throws Exception {
        WorkflowJob project = j.createProject(WorkflowJob.class, "proj");
        assertAuthenticationAndProxyChoices(project, HttpRequestStep.class);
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

    private static Credentials certificate(String id, SecretBytes bytes) {
        return new CertificateCredentialsImpl(CredentialsScope.GLOBAL, id, "", "password",
                new CertificateCredentialsImpl.UploadedKeyStoreSource(null, bytes));
    }

    private void assertAuthenticationAndProxyChoices(Job<?, ?> project, Class<? extends Describable<?>> type)
            throws Exception {
        String authentication = assertServedToPostOnly(project, type, "fillAuthenticationItems");
        assertThat(authentication, containsString(CERTIFICATE_ID));
        assertThat(authentication, containsString(SCOPED_CERTIFICATE_ID));
        assertThat(authentication, containsString(FORM_KEY_NAME));
        assertThat(authentication, not(containsString(UNRELATED_CERTIFICATE_ID)));
        assertThat(authentication, not(containsString(SECRET_TEXT_ID)));

        String proxyAuthentication = assertServedToPostOnly(project, type, "fillProxyAuthenticationItems");
        assertThat(proxyAuthentication, not(containsString(CERTIFICATE_ID)));
        assertThat(proxyAuthentication, not(containsString(SCOPED_CERTIFICATE_ID)));
        assertThat(proxyAuthentication, not(containsString(FORM_KEY_NAME)));
        assertThat(proxyAuthentication, not(containsString(SECRET_TEXT_ID)));
    }

    private String assertServedToPostOnly(Job<?, ?> project, Class<? extends Describable<?>> type, String method)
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
        return post.getContentAsString();
    }
}
