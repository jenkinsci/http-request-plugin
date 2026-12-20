package jenkins.plugins.http_request;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Serial;
import java.io.Serializable;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.io.Closer;
import org.jenkinsci.plugins.scriptsecurity.sandbox.whitelists.Whitelisted;

import org.apache.commons.io.IOUtils;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.remoting.Channel;
import hudson.remoting.ChannelClosedException;
import hudson.remoting.RemoteInputStream;

/**
 * A container for the Http Response.
 * <p>
 * The container is returned as is to the Pipeline.
 * For the normal plugin, the container is consumed internally (since it cannot be returned).
 *
 * @author Martin d'Anjou
 */
public class ResponseContentSupplier implements Serializable, AutoCloseable {

    @Serial
    private static final long serialVersionUID = 1L;

    private final int status;
    private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private String charset;

    private ResponseHandle responseHandle;
    private String content;
    @SuppressFBWarnings("SE_TRANSIENT_FIELD_NOT_RESTORED")
    private transient InputStream contentStream;
    @SuppressFBWarnings("SE_TRANSIENT_FIELD_NOT_RESTORED")
    private transient CloseableHttpClient httpclient;

    public ResponseContentSupplier(String content, int status) {
        this.content = content;
        this.status = status;
    }

    public ResponseContentSupplier(ResponseHandle responseHandle, CloseableHttpResponse response) {
        this.status = response.getCode();
        this.responseHandle = responseHandle;
        readHeaders(response);
        readCharset(response);

        try {
            HttpEntity entity = response.getEntity();
            InputStream entityContent = entity != null ? entity.getContent() : null;

            if (responseHandle == ResponseHandle.STRING && entityContent != null) {
                byte[] bytes = IOUtils.toByteArray(entityContent);
                contentStream = new ByteArrayInputStream(bytes);
                content = new String(bytes, charset == null || charset.isEmpty() ?
                        Charset.defaultCharset().name() : charset);
            } else {
                contentStream = entityContent;
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Whitelisted
    public int getStatus() {
        return this.status;
    }

    @Whitelisted
    public Map<String, List<String>> getHeaders() {
        return this.headers;
    }

    /**
     * Returns the first value of a response header, ignoring case, or null if absent.
     */
    @Whitelisted
    public String getHeader(String name) {
        List<String> values = name == null ? null : headers.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    @Whitelisted
    public String getCharset() {
        return charset;
    }

    @Whitelisted
    public String getContent() {
        if (responseHandle == ResponseHandle.STRING) {
            return content;
        }
        if (content != null) {
            return content;
        }
        if (contentStream == null) {
            return null;
        }

        Charset responseCharset = charset == null || charset.isEmpty() ? Charset.defaultCharset() : Charset.forName(charset);
        try (InputStreamReader in = new InputStreamReader(contentStream, responseCharset)) {
            content = IOUtils.toString(in);
            return content;
        } catch (IOException e) {
            throw new IllegalStateException("Error reading response. " +
                    "If you are reading the content in pipeline you should pass responseHandle: 'LEAVE_OPEN' and " +
                    "close the response(response.close()) after consume it.", e);
        }
    }

    @Whitelisted
    public InputStream getContentStream() {
        return contentStream;
    }

    private void readCharset(ClassicHttpResponse response) {
        Charset charset = null;

        Header contentTypeHeader = response.getFirstHeader(HttpHeaders.CONTENT_TYPE);
        ContentType contentType;
        try {
            contentType = ContentType.parse(response.getEntity() != null ?
                    response.getEntity().getContentType() :
                    (contentTypeHeader != null ? contentTypeHeader.getValue() : null));
        } catch (UnsupportedCharsetException e) {
            if (responseHandle == ResponseHandle.STRING) {
                throw e;
            }
            // Raw downloads and streams do not need a decoder. Keep the declaration for later text reads.
            this.charset = e.getCharsetName();
            return;
        } catch (IllegalCharsetNameException e) {
            if (responseHandle == ResponseHandle.STRING) {
                throw e;
            }
            this.charset = e.getCharsetName();
            return;
        }
        if (contentType != null) {
            charset = contentType.getCharset();
            if (charset == null) {
                ContentType defaultContentType = ContentType.create(contentType.getMimeType());
                charset = defaultContentType.getCharset();
            }
        }
        if (charset != null) {
            this.charset = charset.name();
        }
    }

    private void readHeaders(HttpResponse response) {
        Header[] respHeaders = response.getHeaders();
        for (Header respHeader : respHeaders) {
            List<String> hs = headers.computeIfAbsent(respHeader.getName(), k -> new ArrayList<>());
            hs.add(respHeader.getValue());
        }
    }

    @Serial
    private Object writeReplace() {
        Channel channel = Channel.current();
        if (httpclient == null || contentStream == null || channel == null) {
            return this;
        }

        RemoteInputStream stream = new RemoteInputStream(
                new ChannelOwnedStream(channel, contentStream, httpclient),
                RemoteInputStream.Flag.NOT_GREEDY, RemoteInputStream.Flag.MANUAL_UNEXPORT);
        return new StreamedResponse(status, headers, charset, stream);
    }

    private static final class ChannelOwnedStream extends FilterInputStream {
        private final Channel channel;
        private final ForkJoinPool cleanupExecutor;
        private final ForkJoinTask<?> cleanup;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Channel.Listener listener = new Channel.Listener() {
            @Override
            public void onClosed(Channel ignored, IOException cause) {
                ChannelOwnedStream.this.close();
            }
        };

        ChannelOwnedStream(Channel channel, InputStream stream, CloseableHttpClient client) {
            super(stream);
            this.channel = channel;
            cleanupExecutor = ForkJoinPool.commonPool();
            // Resolve HttpCore's socket closer and the close mode while the channel can still load classes.
            BiConsumer<CloseableHttpClient, CloseMode> closeClient = Closer::close;
            CloseMode mode = CloseMode.IMMEDIATE;
            // Abandon the connection without draining an unfinished HTTP entity.
            cleanup = ForkJoinTask.adapt(() -> closeClient.accept(client, mode));
            channel.addListener(listener);
            if (channel.isClosingOrClosed()) {
                close();
            }
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                channel.removeListener(listener);
                // Submit the prepared cleanup without linking or closing the client on the reader thread.
                cleanupExecutor.execute(cleanup);
            }
        }
    }

    // Rebuild the response with a transient stream so Pipeline persistence keeps only its metadata.
    private record StreamedResponse(int status, Map<String, List<String>> headers, String charset,
                                    RemoteInputStream stream) implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;

        @Serial
        private Object readResolve() {
            ResponseContentSupplier response = new ResponseContentSupplier(null, status);
            response.headers.putAll(headers);
            response.charset = charset;
            response.responseHandle = ResponseHandle.LEAVE_OPEN;
            response.contentStream = stream;
            return response;
        }
    }

    @Override
    public String toString() {
        return "Status: " + this.status;
    }

    @Override
    public void close() throws IOException {
        if (httpclient != null) {
            httpclient.close();
        }
        InputStream stream = contentStream;
        if (stream != null) {
            try {
                stream.close();
            } catch (ChannelClosedException e) {
                if (!(stream instanceof RemoteInputStream)) {
                    throw e;
                }
                // The agent's channel listener owns cleanup after disconnect.
                contentStream = null;
            }
        }
    }

    void setHttpClient(CloseableHttpClient httpclient) {
        this.httpclient = httpclient;
    }

    void discardContentStream() {
        contentStream = null;
    }
}
