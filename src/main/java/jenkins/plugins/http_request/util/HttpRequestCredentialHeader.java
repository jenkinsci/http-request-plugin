package jenkins.plugins.http_request.util;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.util.Objects;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

public final class HttpRequestCredentialHeader extends AbstractDescribableImpl<HttpRequestCredentialHeader> {

    private final String name;
    private final String credentialsId;
    private String prefix = "";

    @DataBoundConstructor
    public HttpRequestCredentialHeader(@NonNull String name, @NonNull String credentialsId) {
        this.name = Objects.requireNonNull(name);
        this.credentialsId = Objects.requireNonNull(credentialsId);
    }

    public String getName() {
        return name;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public String getPrefix() {
        return prefix == null ? "" : prefix;
    }

    @DataBoundSetter
    public void setPrefix(String prefix) {
        this.prefix = prefix == null ? "" : prefix;
    }

    @Extension
    public static final class DescriptorImpl extends Descriptor<HttpRequestCredentialHeader> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Credential-backed header";
        }
    }
}
