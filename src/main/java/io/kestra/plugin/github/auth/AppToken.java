package io.kestra.plugin.github.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.github.GithubProxy;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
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

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Issue a GitHub App installation access token",
    description = "Signs an RS256 JWT with a GitHub App's RSA private key and exchanges it at the GitHub Apps API for a 1-hour installation token. Use the returned `token` as the `appInstallationToken` input on downstream `io.kestra.plugin.github.*` tasks, or as the `Authorization: Bearer ...` value on raw HTTP requests."
)
@Plugin(
    examples = {
        @Example(
            title = "Issue an installation token and reuse it for an issue comment.",
            full = true,
            code = """
                   id: github_app_token_flow
                   namespace: company.team

                   tasks:
                     - id: token
                       type: io.kestra.plugin.github.auth.AppToken
                       clientId: "{{ secret('GITHUB_APP_CLIENT_ID') }}"
                       installationId: "52068731"
                       privateKey: "{{ secret('GITHUB_APP_PRIVATE_KEY') }}"

                     - id: comment
                       type: io.kestra.plugin.github.issues.Comment
                       appInstallationToken: "{{ outputs.token.token }}"
                       repository: kestra-io/kestra
                       issueNumber: 1347
                       body: "Triaged automatically. Execution: {{ execution.id }}"
                   """
        ),
        @Example(
            title = "Resolve the installation from an organization login.",
            full = true,
            code = """
                   id: github_app_token_organization
                   namespace: company.team

                   tasks:
                     - id: token
                       type: io.kestra.plugin.github.auth.AppToken
                       clientId: "{{ secret('GITHUB_APP_CLIENT_ID') }}"
                       organization: kestra-io
                       privateKey: "{{ secret('GITHUB_APP_PRIVATE_KEY') }}"
                   """
        ),
        @Example(
            title = "Issue an installation token through an authenticated HTTP proxy.",
            full = true,
            code = """
                   id: github_app_token_proxy
                   namespace: company.team

                   tasks:
                     - id: token
                       type: io.kestra.plugin.github.auth.AppToken
                       clientId: "{{ secret('GITHUB_APP_CLIENT_ID') }}"
                       installationId: "52068731"
                       privateKey: "{{ secret('GITHUB_APP_PRIVATE_KEY') }}"
                       proxy:
                         type: HTTP
                         address: proxy.acme.com
                         port: 3128
                         username: "{{ secret('PROXY_USERNAME') }}"
                         password: "{{ secret('PROXY_PASSWORD') }}"
                   """
        )
    }
)
public class AppToken extends Task implements RunnableTask<AppToken.Output> {
    private static final String DEFAULT_ENDPOINT = "https://api.github.com";
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();

    @Schema(
        title = "GitHub App client ID",
        description = "The fine-grained client identifier (`Iv23...`) or the numeric App ID. Used as the JWT `iss` claim when signing."
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> clientId;

    @Schema(
        title = "GitHub App installation ID",
        description = """
            Numeric installation identifier under the target user or organization. \
            Find it under Settings → Integrations → Applications → Installed GitHub Apps → Configure (the number at the end of the URL). \
            Optional when `organization` is set; exactly one of `installationId` or `organization` is required."""
    )
    @PluginProperty(group = "main")
    private Property<String> installationId;

    @Schema(
        title = "GitHub organization",
        description = """
            Organization login whose GitHub App installation should be resolved via `GET /orgs/{org}/installation` using the App JWT. \
            Lets one GitHub App installed across several organizations issue tokens without mapping each organization to an installation ID. \
            Only organizations are supported; for an App installed on a personal account, set `installationId` instead. \
            Mutually exclusive with `installationId`; exactly one of the two is required."""
    )
    @PluginProperty(group = "main")
    private Property<String> organization;

    @Schema(
        title = "GitHub App private key",
        description = "PEM-encoded RSA private key for the GitHub App. Both PKCS#1 (`-----BEGIN RSA PRIVATE KEY-----`, the default GitHub emits when you generate a key) and PKCS#8 (`-----BEGIN PRIVATE KEY-----`) formats are accepted."
    )
    @NotNull
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<String> privateKey;

    @Schema(
        title = "GitHub API endpoint",
        description = "GitHub or GitHub Enterprise API base URL such as `https://api.github.com` or `https://ghe.acme.com/api/v3`. Defaults to `https://api.github.com` when unset."
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<String> endpoint = Property.ofValue(DEFAULT_ENDPOINT);

    @Schema(
        title = "Proxy configuration",
        description = GithubProxy.PROXY_PROPERTY_DESCRIPTION
    )
    @PluginProperty(group = "connection")
    private ProxyConfiguration proxy;

    @Override
    public AppToken.Output run(RunContext runContext) throws Exception {
        var logger = runContext.logger();

        var rClientId = runContext.render(this.clientId).as(String.class).orElseThrow();
        var rInstallationId = rendered(runContext, this.installationId);
        var rOrganization = rendered(runContext, this.organization);
        if ((rInstallationId == null) == (rOrganization == null)) {
            throw new IllegalArgumentException("Set exactly one of `installationId` or `organization`.");
        }

        var rPrivateKey = runContext.render(this.privateKey).as(String.class).orElseThrow();
        var rEndpoint = runContext.render(this.endpoint).as(String.class).orElse(DEFAULT_ENDPOINT).replaceFirst("/+$", "");

        var jwt = signJwt(rClientId, rPrivateKey);
        logger.debug("Signed JWT for GitHub App client {}", rClientId);

        try (var http = new GithubProxy.Client(runContext, this.proxy, GithubProxy.httpConfiguration(runContext, this.proxy).build())) {
            if (rInstallationId == null) {
                rInstallationId = resolveInstallationId(runContext, http, rEndpoint, rOrganization, jwt);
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
            GithubProxy.checkStatus(runContext, this.proxy, status);
            if (status < 200 || status >= 300) {
                logger.debug("GitHub installation token exchange response body: {}", resp.getBody());
                throw new IllegalStateException(
                    "GitHub installation token exchange failed with HTTP " + status
                );
            }

            var body = MAPPER.readTree(resp.getBody());
            if (body.get("token") == null) {
                throw new IllegalStateException(
                    "GitHub response did not contain a `token` field."
                );
            }

            return Output.builder()
                .token(body.get("token").asText())
                .expiresAt(body.has("expires_at") ? Instant.parse(body.get("expires_at").asText()) : null)
                .installationId(rInstallationId)
                .build();
        }
    }

    private String resolveInstallationId(RunContext runContext, GithubProxy.Client http, String endpoint, String organization, String jwt) throws Exception {
        var lookup = lookupInstallation(runContext, http, endpoint + "/orgs/" + encodePathSegment(organization) + "/installation", jwt);

        GithubProxy.checkStatus(runContext, this.proxy, lookup.status());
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

    private InstallationLookup lookupInstallation(RunContext runContext, GithubProxy.Client http, String uri, String jwt) throws Exception {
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

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(
            title = "Installation access token",
            description = "Bearer token valid for one hour from issuance. Pass as `appInstallationToken` to downstream `io.kestra.plugin.github.*` tasks, or as `Authorization: Bearer ...` for raw HTTP requests."
        )
        private final String token;

        @Schema(
            title = "Expiration timestamp",
            description = "Instant at which GitHub will reject the token, parsed from the API response."
        )
        private final Instant expiresAt;

        @Schema(
            title = "GitHub App installation ID",
            description = """
                Installation id used to issue the token: the provided `installationId`, or the id resolved from `organization`."""
        )
        private final String installationId;
    }
}
