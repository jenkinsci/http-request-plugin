package jenkins.plugins.http_request;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.AbstractProject;
import hudson.model.BuildListener;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.BuildStepMonitor;
import hudson.tasks.Notifier;
import hudson.tasks.Publisher;
import java.io.IOException;
import java.util.Objects;
import org.kohsuke.stapler.DataBoundConstructor;

/**
 * Runs an HTTP request as a post-build action.
 */
public class HttpRequestPublisher extends Notifier {

    private final HttpRequest request;

    @DataBoundConstructor
    public HttpRequestPublisher(@NonNull HttpRequest request) {
        this.request = Objects.requireNonNull(request);
    }

    @NonNull
    public HttpRequest getRequest() {
        return request;
    }

    @Override
    public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener)
            throws InterruptedException, IOException {
        return request.perform(build, launcher, listener);
    }

    @Override
    public BuildStepMonitor getRequiredMonitorService() {
        return BuildStepMonitor.NONE;
    }

    @Extension
    public static final class DescriptorImpl extends BuildStepDescriptor<Publisher> {
        @Override
        public boolean isApplicable(Class<? extends AbstractProject> jobType) {
            return true;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "HTTP Request";
        }
    }
}
