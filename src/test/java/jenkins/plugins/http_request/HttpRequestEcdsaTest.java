package jenkins.plugins.http_request;

import static java.util.concurrent.TimeUnit.SECONDS;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SecretBytes;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.CertificateCredentialsImpl;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import hudson.model.Result;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class HttpRequestEcdsaTest {
    private static final String HOST = "127.0.0.1";

    private enum ServerCertificate {
        TRUSTED, UNTRUSTED, EXPIRED, WRONG_HOST
    }

    @ParameterizedTest
    @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
    void pipelineConnectsToEcdsaServer(String protocol, JenkinsRule j) throws Exception {
        j.assertBuildStatusSuccess(request(j, protocol, ServerCertificate.TRUSTED));
    }

    @Test
    void rejectsUntrustedIssuer(JenkinsRule j) throws Exception {
        assertRejected(j, ServerCertificate.UNTRUSTED, "CertPathBuilderException");
    }

    @Test
    void rejectsExpiredCertificate(JenkinsRule j) throws Exception {
        assertRejected(j, ServerCertificate.EXPIRED, "CertificateExpiredException");
    }

    @Test
    void rejectsHostnameMismatch(JenkinsRule j) throws Exception {
        assertRejected(j, ServerCertificate.WRONG_HOST, "SSLPeerUnverifiedException");
    }

    private static void assertRejected(JenkinsRule j, ServerCertificate scenario, String expectedCause) throws Exception {
        WorkflowRun run = request(j, "TLSv1.3", scenario);
        j.assertBuildStatus(Result.FAILURE, run);
        // Pipeline can wrap the original TLS exceptions in a ProxyException.
        j.assertLogContains(expectedCause, run);
    }

    private static WorkflowRun request(JenkinsRule j, String protocol, ServerCertificate scenario) throws Exception {
        SSLContext context = createServerContext(scenario);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(HOST, 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters parameters) {
                var settings = context.getDefaultSSLParameters();
                settings.setProtocols(new String[] {protocol});
                parameters.setSSLParameters(settings);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange) {
                String negotiated = ((HttpsExchange) exchange).getSSLSession().getProtocol();
                byte[] body = negotiated.getBytes(StandardCharsets.US_ASCII);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            WorkflowJob job = j.createProject(WorkflowJob.class);
            String auth = scenario == ServerCertificate.UNTRUSTED ? "" : "authentication: 'ecdsa', ";
            job.setDefinition(new CpsFlowDefinition("""
                    def r = httpRequest url: 'https://%s:%d/', %stimeout: 15
                    assert r.status == 200
                    assert r.content == '%s'
                    """.formatted(HOST, server.getAddress().getPort(), auth, protocol), true));
            return job.scheduleBuild2(0).get(60, SECONDS);
        } finally {
            server.stop(0);
        }
    }

    private static SSLContext createServerContext(ServerCertificate scenario) throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        // Trust the issuer so Java checks the server certificate's validity period.
        Instant now = Instant.now();
        var issuer = new X500Principal("CN=Test CA");
        var caKeys = generator.generateKeyPair();
        var caBuilder = new JcaX509v3CertificateBuilder(issuer, BigInteger.ONE,
                Date.from(now.minusSeconds(86400)), Date.from(now.plusSeconds(86400)), issuer, caKeys.getPublic());
        caBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        var signer = new JcaContentSignerBuilder("SHA256withECDSA");
        var converter = new JcaX509CertificateConverter();
        var ca = converter.getCertificate(caBuilder.build(signer.build(caKeys.getPrivate())));

        var pair = generator.generateKeyPair();
        Instant expires = scenario == ServerCertificate.EXPIRED ? now.minusSeconds(3600) : now.plusSeconds(3600);
        String address = scenario == ServerCertificate.WRONG_HOST ? "127.0.0.2" : HOST;
        var builder = new JcaX509v3CertificateBuilder(issuer, BigInteger.TWO,
                Date.from(now.minusSeconds(7200)), Date.from(expires), new X500Principal("CN=localhost"), pair.getPublic());
        builder.addExtension(Extension.subjectAlternativeName, false,
                new GeneralNames(new GeneralName(GeneralName.iPAddress, address)));
        var certificate = converter.getCertificate(builder.build(signer.build(caKeys.getPrivate())));

        String password = "test-password";
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("ca", ca);
        var bytes = new ByteArrayOutputStream();
        trust.store(bytes, password.toCharArray());
        var source = new CertificateCredentialsImpl.UploadedKeyStoreSource(
                null, SecretBytes.fromRawBytes(bytes.toByteArray()));
        var credential = new CertificateCredentialsImpl(CredentialsScope.GLOBAL, "ecdsa", null, password, source);
        SystemCredentialsProvider.getInstance().setDomainCredentialsMap(Map.of(Domain.global(), List.of(credential)));

        KeyStore server = KeyStore.getInstance("PKCS12");
        server.load(null, null);
        server.setKeyEntry("server", pair.getPrivate(), password.toCharArray(), new Certificate[] {certificate, ca});
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(server, password.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }
}
