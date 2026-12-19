package jenkins.plugins.http_request;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.BaseStandardCredentials;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Result;
import hudson.util.Secret;

import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The authentication of a request is a Username with password or a Certificate credential. A credential of another
 * type exists, so the message must not say that it does not exist.
 */
@WithJenkins
class HttpRequestUnsupportedCredentialTest {

    @Test
    void credentialOfAnUnsupportedTypeIsNamedInTheMessage(JenkinsRule j) throws Exception {
        Map<Domain, List<Credentials>> credentials = new HashMap<>();
        credentials.put(Domain.global(), List.of(new UnsupportedCredentials("unsupported")));
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(credentials);

        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "proj");
        job.setDefinition(new CpsFlowDefinition(
                "httpRequest url: 'http://localhost:1/', authentication: 'unsupported'\n", true));

        WorkflowRun run = job.scheduleBuild2(0).get();

        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Authentication 'unsupported' is of the credential type 'Test credential', "
                + "which is not supported. Use a Username with password or a Certificate credential.", run);
    }

    @Test
    void authenticationThatDoesNotExistKeepsItsMessage(JenkinsRule j) throws Exception {
        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "proj");
        job.setDefinition(new CpsFlowDefinition(
                "httpRequest url: 'http://localhost:1/', authentication: 'missing'\n", true));

        WorkflowRun run = job.scheduleBuild2(0).get();

        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Authentication 'missing' doesn't exist anymore", run);
    }

    @Test
    void secretTextAuthenticationSuggestsCredentialHeaders(JenkinsRule j) throws Exception {
        String token = "synthetic-secret-text-token";
        Map<Domain, List<Credentials>> credentials = new HashMap<>();
        credentials.put(Domain.global(), List.of(new StringCredentialsImpl(
                CredentialsScope.GLOBAL, "secret-token", "", Secret.fromString(token))));
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(credentials);

        WorkflowJob job = j.jenkins.createProject(WorkflowJob.class, "secret-text-authentication");
        job.setDefinition(new CpsFlowDefinition(
                "httpRequest url: 'http://localhost:1/', authentication: 'secret-token'\n", true));

        WorkflowRun run = job.scheduleBuild2(0).get();

        j.assertBuildStatus(Result.FAILURE, run);
        j.assertLogContains("Authentication 'secret-token' is of the credential type", run);
        j.assertLogContains("Use a Username with password or a Certificate credential.", run);
        j.assertLogContains("For Secret text, configure credentialHeaders to supply a request header.", run);
        j.assertLogNotContains(token, run);
    }

    /** A credential of a type that the plugin does not use. */
    public static class UnsupportedCredentials extends BaseStandardCredentials {

        UnsupportedCredentials(String id) {
            super(CredentialsScope.GLOBAL, id, "an unsupported credential");
        }

        @TestExtension
        public static class DescriptorImpl extends BaseStandardCredentialsDescriptor {

            @NonNull
            @Override
            public String getDisplayName() {
                return "Test credential";
            }
        }
    }
}
