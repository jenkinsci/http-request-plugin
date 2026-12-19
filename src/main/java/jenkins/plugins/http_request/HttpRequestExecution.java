package jenkins.plugins.http_request;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.Serial;
import java.io.Serializable;
import java.net.ConnectException;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

import org.apache.commons.io.IOUtils;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.ChainElement;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.socket.ConnectionSocketFactory;
import org.apache.hc.client5.http.socket.PlainConnectionSocketFactory;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactory;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.config.Registry;
import org.apache.hc.core5.http.config.RegistryBuilder;
import org.apache.hc.core5.http.io.entity.FileEntity;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import org.apache.hc.core5.io.CloseMode;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.apache.hc.client5.http.entity.mime.HttpMultipartMode;
import org.apache.hc.client5.http.entity.mime.MultipartEntityBuilder;
import org.apache.hc.client5.http.entity.mime.FileBody;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardCertificateCredentials;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import com.cloudbees.plugins.credentials.domains.URIRequirementBuilder;

import hudson.AbortException;
import hudson.CloseProofOutputStream;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.model.AbstractBuild;
import hudson.model.Item;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.remoting.RemoteOutputStream;
import hudson.security.ACL;
import jenkins.security.MasterToSlaveCallable;

import jenkins.plugins.http_request.HttpRequest.DescriptorImpl;
import jenkins.plugins.http_request.HttpRequestStep.Execution;
import jenkins.plugins.http_request.auth.Authenticator;
import jenkins.plugins.http_request.auth.CertificateAuthentication;
import jenkins.plugins.http_request.auth.CredentialBasicAuthentication;
import jenkins.plugins.http_request.auth.CredentialNtlmAuthentication;
import jenkins.plugins.http_request.util.BackWardCompatibleRedirectStrategy;
import jenkins.plugins.http_request.util.EnvironmentProxyRoutePlanner;
import jenkins.plugins.http_request.util.HttpClientUtil;
import jenkins.plugins.http_request.util.HttpRequestCredentialHeader;
import jenkins.plugins.http_request.util.HttpRequestFormDataPart;
import jenkins.plugins.http_request.util.HttpRequestNameValuePair;
import jenkins.plugins.http_request.util.IgnoreContentEncodingNoneExec;
import jenkins.plugins.http_request.util.RequestAction;

/**
 * @author Janario Oliveira
 */
public class HttpRequestExecution extends MasterToSlaveCallable<ResponseContentSupplier, IOException> {

    @Serial
    private static final long serialVersionUID = -2066857816168989599L;
    static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private final String url;
    private final HttpMode httpMode;
    private final boolean ignoreSslErrors;
    private final HttpHost httpProxy;
    private final StandardUsernamePasswordCredentials proxyCredentials;

    private final String body;
    private final List<HttpRequestNameValuePair> headers;
    private final List<ResolvedCredentialHeader> credentialHeaders;
    private final List<HttpRequestFormDataPart> formData;

    private final FilePath uploadFile;
    private final String multipartName;
    private final boolean wrapAsMultipart;

    private final boolean useNtlm;
    private final boolean useSystemProperties;
    private final boolean useEnvironmentProxy;
    // A missing field in a serialized execution preserves the default of following redirects.
    private final boolean disableRedirects;
    private final String validResponseCodes;
    private final String validResponseContent;
    private final FilePath outputFile;
    private final boolean writeOutputFileOnInvalidStatus;
    private final int timeout;
    private final boolean consoleLogResponseBody;
    private final ResponseHandle responseHandle;

    private final Authenticator authenticator;

    private final OutputStream remoteLogger;
    private transient PrintStream localLogger;

    static HttpRequestExecution from(HttpRequest http,
                                     EnvVars envVars, AbstractBuild<?, ?> build, TaskListener taskListener) throws AbortException {
        try {
            String url = http.resolveUrl(envVars, build, taskListener);
            String body = http.resolveBody(envVars, build, taskListener);
            List<HttpRequestNameValuePair> headers = http.resolveHeaders(envVars);

            FilePath outputFile = http.resolveOutputFile(envVars, build);
            FilePath uploadFile = http.resolveUploadFile(envVars, build);
            Item project = build.getProject();
            Run<?, ?> run = build;
            List<ResolvedCredentialHeader> credentialHeaders =
                    resolveCredentialHeaders(http.getCredentialHeaders(), http.getAuthentication(), url, headers, run);

            List<HttpRequestFormDataPart> formData = http.resolveFormDataParts(envVars, build);

            return new HttpRequestExecution(
                    url, http.getHttpMode(), http.getIgnoreSslErrors(),
                    http.getHttpProxy(), http.getProxyAuthentication(),
                    body, headers, credentialHeaders, http.getTimeout(),
                    uploadFile, http.getMultipartName(), http.getWrapAsMultipart(),
                    http.getAuthentication(), http.isUseNtlm(), http.getUseSystemProperties(), http.isUseEnvironmentProxy(),
                    http.isFollowRedirects(), formData,

                    http.getValidResponseCodes(), http.getValidResponseContent(),
                    http.getConsoleLogResponseBody(), outputFile, http.isWriteOutputFileOnInvalidStatus(),
                    ResponseHandle.NONE,

                    project,
                    run,
                    taskListener.getLogger());
        } catch (AbortException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static HttpRequestExecution from(HttpRequestStep step, TaskListener taskListener, Execution execution)
            throws IOException, InterruptedException, URISyntaxException {
        List<HttpRequestNameValuePair> headers = step.resolveHeaders();
        FilePath outputFile = execution.resolveOutputFile();
        FilePath uploadFile = execution.resolveUploadFile();
        List<HttpRequestFormDataPart> formData = execution.resolveFormDataParts();

        // TODO: resolveFormDataParts missing
        Item project = execution.getProject();
        Run<?, ?> run = execution.getContext().get(Run.class);
        List<ResolvedCredentialHeader> credentialHeaders = resolveCredentialHeaders(
                step.getCredentialHeaders(), step.getAuthentication(), step.getUrl(), headers, run);

        return new HttpRequestExecution(
                step.resolveUrl(), step.getHttpMode(), step.isIgnoreSslErrors(),
                step.getHttpProxy(), step.getProxyAuthentication(),
                step.getRequestBody(), headers, credentialHeaders, step.getTimeout(),
                uploadFile, step.getMultipartName(), step.isWrapAsMultipart(),
                step.getAuthentication(), step.isUseNtlm(), step.getUseSystemProperties(), step.isUseEnvironmentProxy(),
                step.isFollowRedirects(), formData,

                step.getValidResponseCodes(), step.getValidResponseContent(),
                step.getConsoleLogResponseBody(), outputFile, step.isWriteOutputFileOnInvalidStatus(),
                step.getResponseHandle(),
                project, run, taskListener.getLogger());
    }

    private static List<ResolvedCredentialHeader> resolveCredentialHeaders(
            List<HttpRequestCredentialHeader> configured, String authentication, String url,
            List<HttpRequestNameValuePair> headers, Run<?, ?> run) throws AbortException {
        if (configured == null || configured.isEmpty()) {
            return List.of();
        }

        Set<String> headerNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (HttpRequestNameValuePair header : headers) {
            headerNames.add(header.getName());
        }
        if (authentication != null && !authentication.isEmpty()) {
            headerNames.add(HttpHeaders.AUTHORIZATION);
        }

        var requirements = URIRequirementBuilder.fromUri(url).build();
        List<ResolvedCredentialHeader> resolved = new ArrayList<>(configured.size());
        for (HttpRequestCredentialHeader header : configured) {
            String name = header.getName();
            if (!HEADER_NAME.matcher(name).matches()) {
                throw new AbortException("Invalid credential-backed header name");
            }
            if (HttpHeaders.HOST.equalsIgnoreCase(name) || HttpHeaders.PROXY_AUTHORIZATION.equalsIgnoreCase(name)) {
                throw new AbortException("Header '" + name + "' cannot be credential-backed");
            }
            if (!headerNames.add(name)) {
                throw new AbortException("Conflicting header '" + name + "'");
            }
            String credentialsId = header.getCredentialsId();
            if (credentialsId.isBlank()) {
                throw new AbortException("A Secret text credential ID is required for header '" + name + "'");
            }
            StringCredentials credential = CredentialsProvider.findCredentialById(
                    credentialsId, StringCredentials.class, run, requirements);
            if (credential == null) {
                throw new AbortException("Secret text credential '" + credentialsId + "' is unavailable for header '" + name + "'");
            }
            CredentialsProvider.trackAll(run, credential);
            resolved.add(new ResolvedCredentialHeader(name, header.getPrefix(), CredentialsProvider.snapshot(credential)));
        }
        return resolved;
    }

    private record ResolvedCredentialHeader(String name, String prefix, StringCredentials credential)
            implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    private static <C extends StandardCredentials> C findCredential(
            Class<C> type, Item project, String address, String credentialsId) {
        return CredentialsMatchers.firstOrNull(
                CredentialsProvider.lookupCredentialsInItem(
                        type, project, ACL.SYSTEM2, URIRequirementBuilder.fromUri(address).build()),
                CredentialsMatchers.withId(credentialsId));
    }

    private HttpRequestExecution(
            String url, HttpMode httpMode, boolean ignoreSslErrors,
            String httpProxy, String proxyAuthentication, String body,
            List<HttpRequestNameValuePair> headers, List<ResolvedCredentialHeader> credentialHeaders, Integer timeout,
            FilePath uploadFile, String multipartName, boolean wrapAsMultipart,
            String authentication, boolean useNtlm, boolean useSystemProperties, boolean useEnvironmentProxy, boolean followRedirects,
            List<HttpRequestFormDataPart> formData,

            String validResponseCodes, String validResponseContent,
            Boolean consoleLogResponseBody, FilePath outputFile, boolean writeOutputFileOnInvalidStatus,
            ResponseHandle responseHandle,

            Item project, Run<?, ?> run, PrintStream logger
    ) {
        this.url = url;
        this.httpMode = httpMode;
        this.ignoreSslErrors = ignoreSslErrors;

		if (httpProxy != null && !httpProxy.isBlank()) {
			this.httpProxy = HttpHost.create(URI.create(httpProxy));
			if (proxyAuthentication != null && !proxyAuthentication.isBlank()) {

                StandardUsernamePasswordCredentials credential = findCredential(
                        StandardUsernamePasswordCredentials.class, project, httpProxy, proxyAuthentication);
                if (credential == null) {
                    // Keep existing jobs that selected the proxy credential from the destination domain working.
                    credential = findCredential(
                            StandardUsernamePasswordCredentials.class, project, url, proxyAuthentication);
                }

                CredentialsProvider.trackAll(run, credential);

                if (credential != null) {
                    // create snapshot of credentials because it needs to be serialized to the agent
                    this.proxyCredentials = CredentialsProvider.snapshot(credential);
                } else {
                    this.proxyCredentials = null;
                    throw new IllegalStateException("Proxy authentication '" + proxyAuthentication + "' doesn't exist anymore or is not a username/password credential type");
                }
            } else {
                this.proxyCredentials = null;
            }
        } else {
            this.httpProxy = null;
            this.proxyCredentials = null;
        }

        this.body = body;
        this.headers = headers;
        this.credentialHeaders = credentialHeaders;
        this.formData = formData;
        this.timeout = timeout != null ? timeout : -1;
        this.useNtlm = useNtlm;
        if (authentication != null && !authentication.isEmpty()) {
            Authenticator auth = HttpRequestGlobalConfig.get().getAuthentication(authentication);
            String unsupportedType = null;
            boolean secretText = false;

            if (auth == null) {
                StandardCredentials credential = findCredential(
                        StandardCredentials.class, project, url, authentication);

                CredentialsProvider.trackAll(run, credential);

                if (credential != null) {
                    // create snapshot of credential because it needs to be serialized to the agent
                    credential = CredentialsProvider.snapshot(credential);
                    if (credential instanceof StandardUsernamePasswordCredentials standardUsernamePasswordCredentials) {
                        if (this.useNtlm) {
                            auth = new CredentialNtlmAuthentication(standardUsernamePasswordCredentials);
                        } else {
                            auth = new CredentialBasicAuthentication(standardUsernamePasswordCredentials);
                        }
                    }
                    if (credential instanceof StandardCertificateCredentials standardCertificateCredentials) {
                        auth = new CertificateAuthentication(standardCertificateCredentials, this.ignoreSslErrors);
                    }
                    if (auth == null) {
                        unsupportedType = credential.getDescriptor().getDisplayName();
                        secretText = credential instanceof StringCredentials;
                    }
                }
            }


            if (auth == null) {
                if (unsupportedType != null) {
                    // the credential exists, so it must not be reported as missing
                    throw new IllegalStateException("Authentication '" + authentication
                            + "' is of the credential type '" + unsupportedType + "', which is not supported. "
                            + "Use a Username with password or a Certificate credential."
                            + (secretText ? " For Secret text, configure credentialHeaders to supply a request header." : ""));
                }
                throw new IllegalStateException("Authentication '" + authentication + "' doesn't exist anymore");
            }
            authenticator = auth;
        } else {
            authenticator = null;
        }

        this.uploadFile = uploadFile;
        this.multipartName = multipartName;
        this.wrapAsMultipart = wrapAsMultipart;
        this.useSystemProperties = useSystemProperties;
        this.useEnvironmentProxy = useEnvironmentProxy;
        this.disableRedirects = !followRedirects;
        this.validResponseCodes = validResponseCodes;
        this.validResponseContent = validResponseContent != null ? validResponseContent : "";
        this.consoleLogResponseBody = Boolean.TRUE.equals(consoleLogResponseBody);
        this.responseHandle = this.consoleLogResponseBody || !this.validResponseContent.isEmpty() ?
                ResponseHandle.STRING : responseHandle;
        this.outputFile = outputFile;
        this.writeOutputFileOnInvalidStatus = writeOutputFileOnInvalidStatus;

        this.localLogger = logger;
        this.remoteLogger = new RemoteOutputStream(new CloseProofOutputStream(logger));
    }

    @Override
    public ResponseContentSupplier call() throws IOException {
        logger().println("HttpMethod: " + httpMode);
        logger().println("URL: " + url);
        for (HttpRequestNameValuePair header : headers) {
            logger().print(header.getName() + ": ");
            logger().println(header.getMaskValue() ? "*****" : header.getValue());
        }

        try (RequestCancellation cancellation = new RequestCancellation()) {
            return authAndRequest(cancellation);
        } catch (InterruptedException | NoSuchAlgorithmException | KeyManagementException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Pipeline cancellation interrupts the callable on either the controller or an agent.
     * Blocking classic HTTP I/O also needs its active request to be cancelled.
     */
    private static final class RequestCancellation implements AutoCloseable {
        private Thread execution = Thread.currentThread();
        private final CountDownLatch completed = new CountDownLatch(1);
        private HttpUriRequestBase activeRequest;
        private boolean cancelled;

        RequestCancellation() {
            Thread monitor = new Thread(this::watch, "HTTP Request cancellation monitor");
            monitor.setDaemon(true);
            monitor.start();
        }

        private void watch() {
            try {
                while (!completed.await(50, TimeUnit.MILLISECONDS)) {
                    HttpUriRequestBase request;
                    synchronized (this) {
                        if (completed.getCount() == 0) {
                            return;
                        }
                        if (!execution.isInterrupted()) {
                            continue;
                        }
                        cancelled = true;
                        request = activeRequest;
                    }
                    if (request != null) {
                        request.cancel();
                    }
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        void register(HttpUriRequestBase request) {
            boolean cancel;
            synchronized (this) {
                activeRequest = request;
                cancel = isCancelled();
                cancelled = cancel;
            }
            if (cancel) {
                request.cancel();
            }
        }

        synchronized boolean isCancelled() {
            return cancelled || execution != null && execution.isInterrupted();
        }

        synchronized void check() throws InterruptedException {
            if (isCancelled()) {
                cancelled = true;
                throw new InterruptedException("HTTP Request was cancelled");
            }
        }

        synchronized void finish() throws InterruptedException {
            check();
            close();
        }

        @Override
        public synchronized void close() {
            completed.countDown();
            activeRequest = null;
            execution = null;
        }
    }

    private PrintStream logger() {
        if (localLogger == null) {
            localLogger = new PrintStream(remoteLogger, true, StandardCharsets.UTF_8);
        }
        return localLogger;
    }

    private ResponseContentSupplier authAndRequest(RequestCancellation cancellation)
            throws IOException, InterruptedException, NoSuchAlgorithmException, KeyManagementException {
        //only leave open if no error happen
        ResponseHandle responseHandle = ResponseHandle.NONE;
        CloseableHttpClient httpclient = null;
        try {
            cancellation.check();
            HttpClientBuilder clientBuilder = HttpClientBuilder.create();
			clientBuilder.disableAutomaticRetries();
			clientBuilder.setRedirectStrategy(new BackWardCompatibleRedirectStrategy());
			clientBuilder.addExecInterceptorFirst("cancel-interrupted-request", (request, scope, chain) -> {
			    if (scope.originalRequest instanceof HttpUriRequestBase original) {
			        cancellation.register(original);
			    }
			    return chain.proceed(request, scope);
			});
			clientBuilder.addExecInterceptorAfter(ChainElement.COMPRESS.name(), "ignore-content-encoding-none",
					new IgnoreContentEncodingNoneExec());

            if (useSystemProperties) {
                clientBuilder.useSystemProperties();
            }

            RequestConfig defaultRequestConfig = configureTimeoutAndSsl(clientBuilder);
            if (this.httpProxy != null) {
                clientBuilder.setProxy(this.httpProxy);
            } else if (useEnvironmentProxy) {
                clientBuilder.setRoutePlanner(new EnvironmentProxyRoutePlanner(
                        System.getenv(), useSystemProperties ? ProxySelector.getDefault() : null));
            }

            HttpClientUtil clientUtil = new HttpClientUtil();
            // Create the simple body, this is the most frequent operation. It will be overridden
            // later, if a more complex payload descriptor is set.
            HttpUriRequestBase httpRequestBase = clientUtil.createRequestBase(new RequestAction(new URL(url), httpMode, body, null, headers));

            if (formData != null && !formData.isEmpty() && httpMode == HttpMode.POST) {
                // multipart/form-data builder mode
                MultipartEntityBuilder builder = MultipartEntityBuilder.create();

                for (HttpRequestFormDataPart part : formData) {
                    if (part.getFileName() == null || part.getFileName().isEmpty()) {
                        ContentType textContentType = textContentType(part);
                        // addTextBody would encode the text as US-ASCII when the content type has no charset
                        builder.addBinaryBody(part.getName(), encodeText(part, textContentType), textContentType, null);
                    } else {
                        ContentType fileContentType = part.getContentType() == null || part.getContentType().isEmpty()
                                ? ContentType.APPLICATION_OCTET_STREAM
                                : ContentType.parse(part.getContentType());
                        builder.addBinaryBody(part.getName(),
                                new File(part.getResolvedUploadFile().getRemote()),
                                fileContentType, part.getFileName());
                    }
                }

                HttpEntity mimeBody = builder.build();
                httpRequestBase.setEntity(mimeBody);
            } else if (uploadFile != null && (httpMode == HttpMode.POST || httpMode == HttpMode.PUT)) {
                // No form-data, but a singular uploadFile is set.
                ContentType contentType = ContentType.APPLICATION_OCTET_STREAM;
                for (HttpRequestNameValuePair header : headers) {
                    if (HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(header.getName())) {
                        contentType = ContentType.parse(header.getValue());
                        break;
                    }
                }

                HttpEntity entity;
                if (wrapAsMultipart) {
                    // set as multipart/form-data entity for file upload
                    MultipartEntityBuilder builder = MultipartEntityBuilder.create();
                    builder.setMode(HttpMultipartMode.LEGACY);

                    FileBody fileBody = new FileBody(new File(uploadFile.getRemote()), contentType);
                    entity = builder.addPart(multipartName, fileBody).build();
                    // A custom header describes the file, but it would apply to the whole multipart body, which is not encoded.
                    httpRequestBase.removeHeaders(HttpHeaders.CONTENT_ENCODING);
                } else {
                    // set as direct entity for file upload
                    entity = new FileEntity(new File(uploadFile.getRemote()), contentType);
                }

                // File upload overrides requestBody.
                httpRequestBase.setEntity(entity);
                httpRequestBase.setHeader(HttpHeaders.CONTENT_TYPE, entity.getContentType());
            }

            HttpClientContext context = HttpClientContext.create();
            context.setRequestConfig(defaultRequestConfig);
            httpclient = auth(clientBuilder, httpRequestBase, context);
            if (disableRedirects) {
                // Apply the opt-out after any form authentication requests finish.
                RequestConfig authConfig = context.getRequestConfig();
                httpRequestBase.setConfig(RequestConfig.copy(authConfig != null ? authConfig : defaultRequestConfig)
                        .setRedirectsEnabled(false)
                        .build());
            }
            addCredentialHeaders(httpRequestBase);

            ResponseContentSupplier response = executeRequest(httpclient, clientUtil, httpRequestBase, context);
            processResponse(response, httpRequestBase);
            cancellation.finish();

            if (this.responseHandle == ResponseHandle.LEAVE_OPEN && outputFile == null
                    && response.getContentStream() != null) {
                response.setHttpClient(httpclient);
                responseHandle = ResponseHandle.LEAVE_OPEN;
            } else if (this.responseHandle == ResponseHandle.NONE) {
                response.discardContentStream();
            }
            return response;
        } finally {
            if (responseHandle != ResponseHandle.LEAVE_OPEN) {
                if (httpclient != null) {
                    if (cancellation.isCancelled()) {
                        httpclient.close(CloseMode.IMMEDIATE);
                    } else {
                        httpclient.close();
                    }
                }
            }
        }
    }

    private static ContentType textContentType(HttpRequestFormDataPart part) {
        ContentType contentType = part.getContentType() == null || part.getContentType().isEmpty()
                ? ContentType.create("text/plain")
                : ContentType.parse(part.getContentType());
        // Without a charset, the receiver may read plain text as US-ASCII.
        return contentType.getCharset() == null && ContentType.TEXT_PLAIN.isSameMimeType(contentType)
                ? contentType.withParameters(new BasicNameValuePair("charset", StandardCharsets.UTF_8.name()))
                : contentType;
    }

    private static byte[] encodeText(HttpRequestFormDataPart part, ContentType contentType) throws AbortException {
        Charset charset = contentType.getCharset(StandardCharsets.UTF_8);
        if (!charset.canEncode() || !charset.newEncoder().canEncode(part.getBody())) {
            throw new AbortException("The text of the form data part '" + part.getName()
                    + "' cannot be encoded as " + charset.name());
        }
        return part.getBody().getBytes(charset);
    }

    private void addCredentialHeaders(HttpUriRequestBase request) throws AbortException {
        if (credentialHeaders == null) {
            return;
        }
        for (ResolvedCredentialHeader header : credentialHeaders) {
            String value = header.prefix() + header.credential().getSecret().getPlainText();
            if (value.chars().anyMatch(Character::isISOControl)) {
                throw new AbortException("Invalid value for credential-backed header '" + header.name() + "'");
            }
            // HttpClient's redirect strategy checks the sensitivity flag before replaying a header.
            request.setHeader(new BasicHeader(header.name(), value, true));
            logger().println(header.name() + ": *****");
        }
    }

    private RequestConfig configureTimeoutAndSsl(HttpClientBuilder clientBuilder) throws NoSuchAlgorithmException, KeyManagementException {
        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();

        //Ignore SSL errors
        if (ignoreSslErrors) {
            SSLContext sc = SSLContext.getInstance("SSL");
            sc.init(null, new TrustManager[]{new NoopTrustManager()}, new SecureRandom());
            SSLConnectionSocketFactory sslsf = new SSLConnectionSocketFactory(sc, NoopHostnameVerifier.INSTANCE);
            Registry<ConnectionSocketFactory> socketFactoryRegistry = RegistryBuilder.<ConnectionSocketFactory> create()
                    .register("https", sslsf)
                    .register("http", new PlainConnectionSocketFactory())
                    .build();
            connectionManager = new PoolingHttpClientConnectionManager(socketFactoryRegistry);
        }

        //timeout
        RequestConfig config;
        if (timeout > 0) {
            config = RequestConfig.custom()
                    .setResponseTimeout(timeout, TimeUnit.SECONDS)
                    .setConnectionRequestTimeout(timeout, TimeUnit.SECONDS)
                    .build();

            ConnectionConfig connectionConfig = ConnectionConfig.custom()
                    .setConnectTimeout(timeout, TimeUnit.SECONDS)
                    .build();
            connectionManager.setDefaultConnectionConfig(connectionConfig);
        } else {
            // timeout is 0 or not provided, meaning "no timeout" per documentation
            // Explicitly set to DISABLED to prevent httpclient5 from using its 5-minute default
            config = RequestConfig.custom()
                .setResponseTimeout(org.apache.hc.core5.util.Timeout.DISABLED)
                .setConnectionRequestTimeout(org.apache.hc.core5.util.Timeout.DISABLED)
                .build();

            ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setConnectTimeout(org.apache.hc.core5.util.Timeout.DISABLED)
                .build();
            connectionManager.setDefaultConnectionConfig(connectionConfig);
        }

        clientBuilder.setConnectionManager(connectionManager);
        clientBuilder.setDefaultRequestConfig(config);
        return config;
    }

    private CloseableHttpClient auth(
            HttpClientBuilder clientBuilder, HttpUriRequestBase httpRequestBase,
            HttpClientContext context) throws IOException, InterruptedException {

        if (proxyCredentials != null) {
            logger().println("Using proxy authentication: " + proxyCredentials.getId());
            if (authenticator instanceof CredentialBasicAuthentication credentialBasicAuthentication) {
                credentialBasicAuthentication.addCredentials(httpProxy, proxyCredentials);
            } else {
                new CredentialBasicAuthentication(proxyCredentials)
                        .prepare(clientBuilder, context, httpProxy);
            }
        }

        if (authenticator == null) {
            return clientBuilder.build();
        }

        logger().println("Using authentication: " + authenticator.getKeyName());
        return authenticator.authenticate(clientBuilder, context, httpRequestBase, logger());
    }

    private ResponseContentSupplier executeRequest(
            CloseableHttpClient httpclient, HttpClientUtil clientUtil, HttpUriRequestBase httpRequestBase,
            HttpClientContext context) throws IOException {
        try {
            final HttpResponse response = clientUtil.execute(httpclient, context, httpRequestBase, logger());
            // The HttpEntity is consumed by the ResponseContentSupplier
            return new ResponseContentSupplier(responseHandle, (CloseableHttpResponse) response);
        } catch (UnknownHostException uhe) {
            throw new AbortException("Fail: Host does not exist or could not be resolved: " + uhe.getMessage() + " while calling " + url);
        } catch (SocketTimeoutException | ConnectException ce) {
            throw new AbortException("Fail: Connection failed or timed out: " + ce.getMessage() + " while calling " + url);
        }
    }

    private void responseCodeIsValid(ResponseContentSupplier response, HttpUriRequestBase request)
            throws AbortException, InterruptedException {
        List<IntStream> ranges = DescriptorImpl.parseToRange(validResponseCodes);
        for (IntStream range : ranges) {
            if (range.anyMatch(status -> status == response.getStatus())) {
                logger().println("Success: Status code " + response.getStatus() + " is in the accepted range: " + validResponseCodes);
                return;
            }
        }
        AbortException statusFailure = new AbortException("Fail: Status code " + response.getStatus()
                + " is not in the accepted range: " + validResponseCodes + " while calling " + url);
        if (writeOutputFileOnInvalidStatus && outputFile != null) {
            // Save the stream before fallback logging can consume it.
            try {
                saveResponseBody(response, request);
            } catch (IOException e) {
                logger().println("Unable to save response body to " + outputFile + ": " + e.getMessage());
                statusFailure.addSuppressed(e);
            }
        } else if (!consoleLogResponseBody) {
            // Log the body to help debug REST API errors when it was not already logged.
            try {
                String content = response.getContent();
                if (content != null && !content.isEmpty()) {
                    logger().println("Response: \n" + maskCredentialHeaderValues(content));
                }
            } catch (Exception e) {
                // Ignore errors when trying to read response content
                logger().println("Unable to read response body: " + e.getMessage());
            }
        }
        throw statusFailure;
    }

    private void processResponse(ResponseContentSupplier response, HttpUriRequestBase request)
            throws IOException, InterruptedException {
        //logs
        if (consoleLogResponseBody) {
            logger().println("Response: \n" + maskCredentialHeaderValues(response.getContent()));
        }

        //validate status code
        responseCodeIsValid(response, request);

        //validate content
        if (!validResponseContent.isEmpty()) {
            String content = response.getContent();
            if (content == null || !content.contains(validResponseContent)) {
                throw new AbortException("Fail: Response doesn't contain expected content '" + validResponseContent + "'" + " while calling " + url);
            }
        }

        if (outputFile != null) {
            saveResponseBody(response, request);
        }
    }

    private void saveResponseBody(ResponseContentSupplier response, HttpUriRequestBase request)
            throws IOException, InterruptedException {
        logger().println("Saving response body to " + outputFile);
        try (InputStream in = response.getContentStream()) {
            if (in == null) {
                return;
            }
            try (OutputStream out = outputFile.write()) {
                IOUtils.copy(in, out);
            } catch (IOException | InterruptedException | RuntimeException | Error failure) {
                // Abandon the exchange before closing a stream that may still have an unfinished body.
                try {
                    request.cancel();
                } catch (RuntimeException | Error cancellationFailure) {
                    failure.addSuppressed(cancellationFailure);
                }
                throw failure;
            }
        }
    }

    private String maskCredentialHeaderValues(String body) {
        if (body == null || credentialHeaders == null || credentialHeaders.isEmpty()) {
            return body;
        }
        String pattern = credentialHeaders.stream()
                .map(header -> header.credential().getSecret().getPlainText())
                .filter(secret -> !secret.isEmpty())
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(Pattern::quote)
                .collect(Collectors.joining("|"));
        return pattern.isEmpty() ? body : body.replaceAll(pattern, "*****");
    }

    private static class NoopTrustManager extends X509ExtendedTrustManager {

        @Override
        public void checkClientTrusted(X509Certificate[] arg0, String arg1) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }
    }
}
