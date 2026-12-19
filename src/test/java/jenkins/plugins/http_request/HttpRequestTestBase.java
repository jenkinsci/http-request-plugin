package jenkins.plugins.http_request;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.both;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.ServletException;

import org.apache.hc.core5.http.ContentType;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.server.handler.DefaultHandler;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.Invocable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import hudson.model.Descriptor.FormException;
import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;

/**
 * @author Martin d'Anjou
 */
@WithJenkins
class HttpRequestTestBase {

    private static ServerRunning SERVER;
    static final String ALL_IS_WELL = "All is well";
    protected JenkinsRule j;

    private Map<Domain, List<Credentials>> credentials;

    final String baseURL() {
        return SERVER.baseURL;
    }

    void registerBasicCredential(String id, String username, String password) throws FormException {
        credentials.get(Domain.global()).add(
                new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL,
                        id, "", username, password));
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(credentials);
    }

    static void registerHandler(String target, HttpMode method, SimpleHandler handler) {
        Map<HttpMode, Handler> handlerByMethod = SERVER.handlersByMethodByTarget.computeIfAbsent(target, k -> new HashMap<>());
        handlerByMethod.put(method, handler);
    }

    @BeforeAll
    static void beforeClass() throws Exception {
        if (SERVER != null) {
            return;
        }
        SERVER = new ServerRunning();
    }

    @AfterAll
    static void afterClass() throws Exception {
        if (SERVER != null) {
            SERVER.server.stop();
            SERVER = null;
        }
    }

    @BeforeEach
    void init(JenkinsRule j) {
        this.j = j;
        credentials = new HashMap<>();
        credentials.put(Domain.global(), new ArrayList<>());
    }

    @AfterEach
    void cleanHandlers() {
        if (SERVER != null) {
            SERVER.handlersByMethodByTarget.clear();
        }
    }

    protected abstract static class SimpleHandler extends Handler.Abstract {
        @Override
        public final boolean handle(Request request, Response response, Callback callback) throws IOException, ServletException {
            return doHandle(request, response, callback);
        }

        String requestBody(Request request) throws IOException {
            return Content.Source.asString(request, StandardCharsets.UTF_8);
        }

        boolean okAllIsWell(Response response, Callback callback) {
            return okText(response, ALL_IS_WELL, callback);
        }

        boolean okText(Response response, String body, Callback callback) {
            return body(response, HttpStatus.OK_200, ContentType.TEXT_PLAIN, body, callback);
        }

        boolean body(Response response, int status, ContentType contentType, String body, Callback callback) {
            assertThat(status, is(both(greaterThanOrEqualTo(200)).and(lessThan(300))));
            if (contentType != null) {
                response.getHeaders().add(HttpHeader.CONTENT_TYPE, contentType.toString());
            }
            response.setStatus(status);
            Content.Sink.write(response, true, body, callback);
            return true;
        }

        abstract boolean doHandle(Request request, Response response, Callback callback) throws IOException, ServletException;
    }

    private static final class ServerRunning {
        private final Server server;
        private final int port;
        private final String baseURL;
        private final Map<String, Map<HttpMode, Handler>> handlersByMethodByTarget = new HashMap<>();

        private ServerRunning() throws Exception {
            server = new Server();
            ServerConnector connector = new ServerConnector(server);
            server.setConnectors(new Connector[]{connector});

            ContextHandler context = new ContextHandler();
            context.setContextPath("/");
            context.setHandler(new DefaultHandler() {
                @Override
                public Invocable.InvocationType getInvocationType() {
                    // The delegated handlers can block while consuming the request body.
                    return Invocable.InvocationType.BLOCKING;
                }

                @Override
                public boolean handle(Request request, Response response, Callback callback) throws Exception {
                    String target = request.getHttpURI().getPath();
                    Map<HttpMode, Handler> handlerByMethod = handlersByMethodByTarget.get(target);
                    if (handlerByMethod != null) {
                        Handler handler = handlerByMethod.get(HttpMode.valueOf(request.getMethod()));
                        if (handler != null) {
                            return handler.handle(request, response, callback);
                        }
                    }

                    return super.handle(request, response, callback);
                }
            });
            server.setHandler(context);

            server.start();
            port = connector.getLocalPort();
            baseURL = "http://localhost:" + port;
        }
    }
}
