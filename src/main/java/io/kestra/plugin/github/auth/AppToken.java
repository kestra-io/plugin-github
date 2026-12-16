package io.kestra.plugin.github.auth;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.github.GithubProxy;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import java.time.Instant;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Issue a GitHub App installation access token",
    description = """
        Signs an RS256 JWT with a GitHub App's RSA private key and exchanges it at the GitHub Apps API for a 1-hour installation token. \
        Use the returned `token` as the `appInstallationToken` input on downstream `io.kestra.plugin.github.*` tasks, or as the `Authorization: Bearer ...` value on raw HTTP requests. \
        To clone a repository with a GitHub App, use `io.kestra.plugin.github.repositories.Clone` with `githubApp`, which issues the token itself."""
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
    private Property<String> endpoint = Property.ofValue(GithubAppAuth.DEFAULT_ENDPOINT);

    @Schema(
        title = "Proxy configuration",
        description = GithubProxy.PROXY_PROPERTY_DESCRIPTION
    )
    @PluginProperty(group = "connection")
    private ProxyConfiguration proxy;

    @Override
    public AppToken.Output run(RunContext runContext) throws Exception {
        var result = GithubAppAuth.issueInstallationToken(
            runContext, this.clientId, this.installationId, this.organization, this.privateKey, this.endpoint, this.proxy
        );

        return Output.builder()
            .token(result.token())
            .expiresAt(result.expiresAt())
            .installationId(result.installationId())
            .build();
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
