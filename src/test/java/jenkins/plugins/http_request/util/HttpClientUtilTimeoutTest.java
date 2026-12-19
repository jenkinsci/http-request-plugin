package jenkins.plugins.http_request.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicReference;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpClientUtilTimeoutTest {
    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1, 30})
    void configuresConnectionAndHandshakeTimeouts(int seconds) {
        AtomicReference<ConnectionConfig> connection = new AtomicReference<>();
        AtomicReference<TlsConfig> tls = new AtomicReference<>();
        try (var manager = new PoolingHttpClientConnectionManager() {
            @Override
            public void setDefaultConnectionConfig(ConnectionConfig config) {
                super.setDefaultConnectionConfig(config);
                connection.set(config);
            }

            @Override
            public void setDefaultTlsConfig(TlsConfig config) {
                super.setDefaultTlsConfig(config);
                tls.set(config);
            }
        }) {
            HttpClientUtil.configureConnectionTimeout(manager, seconds);
            Timeout expected = seconds > 0 ? Timeout.ofSeconds(seconds) : Timeout.DISABLED;
            assertEquals(expected, connection.get().getConnectTimeout());
            assertEquals(expected, tls.get().getHandshakeTimeout());
        }
    }
}
