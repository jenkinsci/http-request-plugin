package jenkins.plugins.http_request.util;

import java.util.Objects;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

public class HttpRequestFormParameter extends AbstractDescribableImpl<HttpRequestFormParameter> {
    private final String name;
    private String value;

    @DataBoundConstructor
    public HttpRequestFormParameter(@NonNull String name) {
        this.name = Objects.requireNonNull(name);
    }

    public String getName() {
        return name;
    }

    public String getValue() {
        return value;
    }

    @DataBoundSetter
    public void setValue(String value) {
        this.value = value;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<HttpRequestFormParameter> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Form parameter";
        }

        public FormValidation doCheckName(@QueryParameter String value) {
            return FormValidation.validateRequired(value);
        }
    }
}
