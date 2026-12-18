package jenkins.plugins.http_request.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.net.InetAddressUtils;

public final class EnvironmentProxyRoutePlanner extends SystemDefaultRoutePlanner {

    private static final Pattern BYPASS_PORT = Pattern.compile("(\\[[^\\]]+\\]|[^:]+):([0-9]{1,5})");

    private final ProxyVariable httpProxy;
    private final ProxyVariable httpsProxy;
    private final List<String> bypassEntries;
    private final boolean useJvmProxy;

    public EnvironmentProxyRoutePlanner(Map<String, String> environment, ProxySelector jvmProxySelector) {
        super(jvmProxySelector);
        this.useJvmProxy = jvmProxySelector != null;
        this.httpProxy = ProxyVariable.read(environment, "HTTP_PROXY");
        this.httpsProxy = ProxyVariable.read(environment, "HTTPS_PROXY");
        ProxyVariable noProxy = ProxyVariable.read(environment, "NO_PROXY");
        this.bypassEntries = noProxy == null ? List.of() : Arrays.stream(noProxy.value().split(","))
                .map(String::strip)
                .filter(entry -> !entry.isEmpty())
                .toList();
    }

    @Override
    protected HttpHost determineProxy(HttpHost target, HttpContext context) throws HttpException {
        if (bypassesProxy(target)) {
            return null;
        }
        ProxyVariable variable = switch (target.getSchemeName()) {
            case "http" -> httpProxy;
            case "https" -> httpsProxy;
            default -> null;
        };
        if (variable != null) {
            return variable.proxyHost();
        }
        return useJvmProxy ? super.determineProxy(target, context) : null;
    }

    private boolean bypassesProxy(HttpHost target) throws HttpException {
        if (bypassEntries.isEmpty()) {
            return false;
        }

        String targetHost = normalizeHost(target.getHostName());
        boolean addressLiteral = InetAddressUtils.isIPv4Address(targetHost) || targetHost.indexOf(':') >= 0;
        int targetPort = DefaultSchemePortResolver.INSTANCE.resolve(target);
        for (String entry : bypassEntries) {
            if ("*".equals(entry)) {
                return true;
            }

            Matcher port = BYPASS_PORT.matcher(entry);
            String host = entry;
            if (port.matches()) {
                if (Integer.parseInt(port.group(2)) != targetPort) {
                    continue;
                }
                host = port.group(1);
            }
            if (host.startsWith(".")) {
                host = host.substring(1);
            }
            host = normalizeHost(host);
            if (!host.isEmpty() && (targetHost.equals(host) || (!addressLiteral && targetHost.endsWith("." + host)))) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeHost(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        } else if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.indexOf(':') >= 0 && host.indexOf('%') < 0) {
            try {
                // Brackets require a numeric IPv6 literal and avoid a hostname lookup.
                InetAddress address = InetAddress.getByName("[" + host + "]");
                if (address instanceof Inet4Address) {
                    // Java parses IPv4-mapped IPv6 literals as IPv4 addresses. Keep them distinct from plain IPv4.
                    return "::ffff:" + address.getHostAddress();
                }
                return address.getHostAddress();
            } catch (UnknownHostException ignored) {
                // Keep the input spelling if Java cannot parse the literal.
            }
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private record ProxyVariable(String name, String value) {
        private static ProxyVariable read(Map<String, String> environment, String name) {
            String value = environment.get(name);
            if (value == null || value.isBlank()) {
                name = name.toLowerCase(Locale.ROOT);
                value = environment.get(name);
            }
            return value == null || value.isBlank() ? null : new ProxyVariable(name, value.strip());
        }

        private HttpHost proxyHost() throws HttpException {
            URI uri;
            try {
                uri = new URI(value.contains("://") ? value : "http://" + value);
            } catch (URISyntaxException e) {
                // The address may contain credentials. Do not expose it in the build log.
                throw new HttpException("Invalid HTTP proxy address in " + name);
            }
            String path = uri.getRawPath();
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (path != null && !path.isEmpty() && !"/".equals(path))
                    || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new HttpException("Invalid HTTP proxy address in " + name);
            }
            return new HttpHost("http", uri.getHost(), uri.getPort());
        }
    }
}
