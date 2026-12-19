package jenkins.plugins.http_request.auth;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Serial;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.io.CloseMode;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;

import jenkins.plugins.http_request.HttpRequestGlobalConfig;
import jenkins.plugins.http_request.util.HttpClientUtil;
import jenkins.plugins.http_request.util.RequestAction;

/**
 * @author Janario Oliveira
 */
public class FormAuthentication extends AbstractDescribableImpl<FormAuthentication>
        implements Authenticator {

    @Serial
    private static final long serialVersionUID = -4370238820437831639L;
    private final String keyName;
    private final List<RequestAction> actions;

    @DataBoundConstructor
    public FormAuthentication(String keyName, List<RequestAction> actions) {
        this.keyName = keyName;
        this.actions = actions == null ? new ArrayList<>() : actions;
    }

    public String getKeyName() {
        return keyName;
    }

    public List<RequestAction> getActions() {
        return Collections.unmodifiableList(actions);
    }

    @Override
    public CloseableHttpClient authenticate(HttpClientBuilder clientBuilder, HttpClientContext context,
                                   HttpUriRequestBase requestBase, PrintStream logger) throws IOException {
        CloseableHttpClient client = clientBuilder.build();
        final HttpClientUtil clientUtil = new HttpClientUtil();
        try {
            for (RequestAction requestAction : actions) {
                final HttpUriRequestBase method = clientUtil.createRequestBase(requestAction);

                CloseableHttpResponse response = (CloseableHttpResponse) clientUtil.execute(client, context, method, logger);
                try {
                    if (response.getCode() >= 400 && response.getCode() <= 599) {
                        method.cancel();
                        throw new IllegalStateException("Error doing authentication");
                    }
                    EntityUtils.consume(response.getEntity());
                } finally {
                    // A rejected or incomplete login response must not keep the connection leased.
                    response.close(CloseMode.IMMEDIATE);
                }
            }
            return client;
        } catch (IOException | RuntimeException | Error failure) {
            client.close(CloseMode.IMMEDIATE);
            throw failure;
        }
    }

    @Extension
    public static class FormAuthenticationDescriptor extends Descriptor<FormAuthentication> {

        public FormValidation doCheckKeyName(@QueryParameter String value) {
            return HttpRequestGlobalConfig.validateKeyName(value);
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Form Authentication";
        }

    }
}
