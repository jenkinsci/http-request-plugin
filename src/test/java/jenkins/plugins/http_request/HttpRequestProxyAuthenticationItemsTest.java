package jenkins.plugins.http_request;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;

import hudson.util.ListBoxModel;

import jenkins.plugins.http_request.auth.FormAuthentication;

import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The proxy of a request is authenticated with a Username with password credential. A key name of a form
 * authentication cannot be used for it, so the dropdown of the proxy authentication must not offer one.
 */
@WithJenkins
class HttpRequestProxyAuthenticationItemsTest {

    private static final String CREDENTIALS_ID = "proxy-credentials";
    private static final String FORM_KEY_NAME = "form-login";
    private static final String URL = "http://localhost/";

    private JenkinsRule j;
    private WorkflowJob project;

    @BeforeEach
    void init(JenkinsRule j) throws Exception {
        this.j = j;
        Map<Domain, List<Credentials>> credentials = new HashMap<>();
        credentials.put(Domain.global(), List.of(
                new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, CREDENTIALS_ID, "", "user", "password")));
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(credentials);
        HttpRequestGlobalConfig.get().setFormAuthentications(List.of(new FormAuthentication(FORM_KEY_NAME, List.of())));
        project = j.createProject(WorkflowJob.class, "proj");
    }

    @Test
    void buildStepProxyAuthenticationListsOnlyUsernamePasswordCredentials() {
        HttpRequest.DescriptorImpl descriptor = j.jenkins.getDescriptorByType(HttpRequest.DescriptorImpl.class);
        List<String> values = values(descriptor.doFillProxyAuthenticationItems(project, URL, URL));
        assertThat(values, hasItem(CREDENTIALS_ID));
        assertThat(values, not(hasItem(FORM_KEY_NAME)));
    }

    @Test
    void pipelineStepProxyAuthenticationListsOnlyUsernamePasswordCredentials() {
        HttpRequestStep.DescriptorImpl descriptor = j.jenkins.getDescriptorByType(HttpRequestStep.DescriptorImpl.class);
        List<String> values = values(descriptor.doFillProxyAuthenticationItems(project, URL, URL));
        assertThat(values, hasItem(CREDENTIALS_ID));
        assertThat(values, not(hasItem(FORM_KEY_NAME)));
    }

    @Test
    void pipelineStepAuthenticationStillOffersCredentialsAndFormAuthentications() {
        HttpRequestStep.DescriptorImpl descriptor = j.jenkins.getDescriptorByType(HttpRequestStep.DescriptorImpl.class);
        assertThat(values(descriptor.doFillAuthenticationItems(project, URL)), hasItems(CREDENTIALS_ID, FORM_KEY_NAME));
    }

    private static List<String> values(ListBoxModel items) {
        return items.stream().map(option -> option.value).toList();
    }
}
