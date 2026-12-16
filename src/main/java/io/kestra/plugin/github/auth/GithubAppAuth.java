package io.kestra.plugin.github.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.github.GithubProxy;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import java.io.StringReader;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

public final class GithubAppAuth {
    public static final String DEFAULT_ENDPOINT = "https://api.github.com";
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();

    private GithubAppAuth() {
    }

    public record InstallationToken(String token, Instant expiresAt, String installationId) {
    }

    public static InstallationToken issueInstallationToken(
        RunContext runContext,
        Property<String> clientId,
        Property<String> installationId,
        Property<String> organization,
        Property<String> privateKey,
        Property<String> endpoint,
        ProxyConfiguration proxy
    ) throws Exception {
        var logger = runContext.logger();

        var rClientId = runContext.render(clientId).as(String.class).filter(value -> !value.isBlank())
            .orElseThrow(() -> new IllegalArgumentException("`clientId` rendered to an empty value. Set the GitHub App client ID."));
        var rInstallationId = rendered(runContext, installationId);
        var rOrganization = rendered(runContext, organization);
        if ((rInstallationId == null) == (rOrganization == null)) {
            throw new IllegalArgumentException("Set exactly one of `installationId` or `organization`.");
        }

        var rPrivateKey = runContext.render(privateKey).as(String.class).filter(value -> !value.isBlank())
            .orElseThrow(() -> new IllegalArgumentException("`privateKey` rendered to an empty value. Set the GitHub App PEM private key, for example with a secret."));
        var rEndpoint = runContext.render(endpoint).as(String.class).orElse(DEFAULT_ENDPOINT).replaceFirst("/+$", "");

        var jwt = signJwt(rClientId, rPrivateKey);
        logger.debug("Signed JWT for GitHub App client {}", rClientId);

        try (var http = new GithubProxy.Client(runContext, proxy, GithubProxy.httpConfiguration(runContext, proxy).build())) {
            if (rInstallationId == null) {
                rInstallationId = resolveInstallationId(runContext, proxy, http, rEndpoint, rOrganization, jwt);
                logger.info("Resolved GitHub App installation {} for organization {}", rInstallationId, rOrganization);
            }

            var req = HttpRequest.builder()
                .uri(URI.create(rEndpoint + "/app/installations/" + rInstallationId + "/access_tokens"))
                .method("POST")
                .addHeader("Authorization", "Bearer " + jwt)
                .addHeader("Accept", "application/vnd.github+json")
                .addHeader("X-GitHub-Api-Version", "2022-11-28")
                .build();

            var resp = http.request(req, String.class);

            var status = resp.getStatus().getCode();
            GithubProxy.checkStatus(runContext, proxy, status);
            if (status < 200 || status >= 300) {
                logger.debug("GitHub installation token exchange response body: {}", resp.getBody());
                throw new IllegalStateException(
                    "GitHub installation token exchange failed with HTTP " + status
                );
            }

            if (resp.getBody() == null || resp.getBody().isBlank()) {
                throw new IllegalStateException("Empty response from the GitHub installation token exchange for installation " + rInstallationId);
            }

            var body = MAPPER.readTree(resp.getBody());
            if (body.get("token") == null) {
                throw new IllegalStateException(
                    "GitHub response did not contain a `token` field."
                );
            }

            return new InstallationToken(
                body.get("token").asText(),
                body.has("expires_at") ? Instant.parse(body.get("expires_at").asText()) : null,
                rInstallationId
            );
        }
    }

    private static String resolveInstallationId(RunContext runContext, ProxyConfiguration proxy, GithubProxy.Client http, String endpoint, String organization, String jwt) throws Exception {
        var lookup = lookupInstallation(runContext, http, endpoint + "/orgs/" + encodePathSegment(organization) + "/installation", jwt);

        GithubProxy.checkStatus(runContext, proxy, lookup.status());
        if (lookup.status() == 404) {
            throw new IllegalStateException(
                "GitHub App is not installed on organization " + organization + ". Install the App on " + organization
                    + " or check the login. For a personal account, set installationId instead."
            );
        }
        if (lookup.status() < 200 || lookup.status() >= 300) {
            throw new IllegalStateException(lookupFailure(lookup.status()));
        }
        if (lookup.body() == null || lookup.body().isBlank()) {
            throw new IllegalStateException("Empty response from the GitHub installation lookup for organization " + organization);
        }

        var body = MAPPER.readTree(lookup.body());
        var id = body.get("id");
        if (id == null || id.isNull() || id.asText().isBlank()) {
            throw new IllegalStateException("GitHub response did not contain an installation `id` field.");
        }
        return id.asText();
    }

    private static InstallationLookup lookupInstallation(RunContext runContext, GithubProxy.Client http, String uri, String jwt) throws Exception {
        var req = HttpRequest.builder()
            .uri(URI.create(uri))
            .method("GET")
            .addHeader("Authorization", "Bearer " + jwt)
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("X-GitHub-Api-Version", "2022-11-28")
            .build();

        try {
            var resp = http.request(req, String.class);
            return new InstallationLookup(resp.getStatus().getCode(), resp.getBody());
        } catch (HttpClientResponseException e) {
            // The client throws on non-2xx statuses instead of returning them, and a 404 here means the App is not installed
            if (e.getResponse() == null || e.getResponse().getStatus() == null) {
                throw e;
            }
            var status = e.getResponse().getStatus().getCode();
            if (status != 404) {
                runContext.logger().debug("GitHub installation lookup failed: {}", e.getMessage());
            }
            return new InstallationLookup(status, null);
        }
    }

    private static String lookupFailure(int status) {
        return switch (status) {
            case 401 -> "GitHub installation lookup failed with HTTP 401: the App JWT was rejected, check clientId and privateKey.";
            case 403 -> "GitHub installation lookup failed with HTTP 403: the request was forbidden, likely because the App lacks access to this organization or GitHub rate-limited it. Check the App installation, or set installationId.";
            default -> "GitHub installation lookup failed with HTTP " + status + ". Check clientId, privateKey, and the organization login.";
        };
    }

    private record InstallationLookup(int status, String body) {
    }

    private static String rendered(RunContext runContext, Property<String> property) throws Exception {
        if (property == null) {
            return null;
        }
        return runContext.render(property).as(String.class).filter(value -> !value.isBlank()).orElse(null);
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String signJwt(String clientId, String pem) throws Exception {
        // iat is set 60 seconds in the past to tolerate clock skew between the worker and GitHub's
        // auth servers. exp is set 530 seconds in the future, keeping the total signed window under
        // GitHub's 600-second cap with a 10-second buffer for boundary-case rejection.
        var now = System.currentTimeMillis() / 1000L;
        var headerJson = "{\"alg\":\"RS256\",\"typ\":\"JWT\"}";
        var payloadJson = MAPPER.writeValueAsString(Map.of(
            "iat", now - 60,
            "exp", now + 530,
            "iss", clientId
        ));

        var header = base64UrlEncode(headerJson.getBytes(StandardCharsets.UTF_8));
        var payload = base64UrlEncode(payloadJson.getBytes(StandardCharsets.UTF_8));
        var signingInput = header + "." + payload;

        var signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(parsePrivateKey(pem));
        signer.update(signingInput.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + base64UrlEncode(signer.sign());
    }

    private static RSAPrivateKey parsePrivateKey(String pem) throws Exception {
        // BouncyCastle's PEMParser reads both PKCS#1 (`-----BEGIN RSA PRIVATE KEY-----`,
        // the default GitHub emits) and PKCS#8 (`-----BEGIN PRIVATE KEY-----`) transparently.
        try (var reader = new PEMParser(new StringReader(pem))) {
            var obj = reader.readObject();
            PrivateKeyInfo keyInfo = switch (obj) {
                case PEMKeyPair pair -> pair.getPrivateKeyInfo();
                case PrivateKeyInfo info -> info;
                case null -> throw new IllegalArgumentException("Empty or unreadable PEM input.");
                default -> throw new IllegalArgumentException("Unsupported PEM object: " + obj.getClass().getName());
            };
            return (RSAPrivateKey) new JcaPEMKeyConverter().getPrivateKey(keyInfo);
        }
    }

    private static String base64UrlEncode(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }
}
