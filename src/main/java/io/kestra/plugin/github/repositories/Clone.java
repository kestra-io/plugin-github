package io.kestra.plugin.github.repositories;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.git.shared.AbstractClone;
import io.kestra.plugin.git.shared.services.CloneService;
import io.kestra.plugin.github.GithubProxy;
import io.kestra.plugin.github.auth.GithubAppAuth;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.extern.jackson.Jacksonized;
import lombok.experimental.SuperBuilder;
import org.eclipse.jgit.errors.TransportException;

import java.util.ArrayList;
import java.util.Locale;

@SuperBuilder(toBuilder = true)
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Clone a GitHub repository",
    description = """
        Clones a repository with the same behavior as `io.kestra.plugin.git.Clone`, and can authenticate as a GitHub App. \
        When `githubApp` is set, a fresh installation access token is issued on every run and used as the HTTP password \
        with the `x-access-token` username. The token is passed to Git through a credentials provider only: it is never \
        written in the repository URL nor in the cached `.git/config`. \
        `cloneSubmodules` is not supported with `githubApp`. \
        Without `githubApp`, use `username` and `password` (personal access token) or `privateKey` (SSH) as with `io.kestra.plugin.git.Clone`."""
)
@Plugin(
    examples = {
        @Example(
            title = "Clone a private repository as a GitHub App.",
            full = true,
            code = """
                   id: github_clone_app
                   namespace: company.team

                   tasks:
                     - id: clone
                       type: io.kestra.plugin.github.repositories.Clone
                       url: https://github.com/kestra-io/kestra
                       branch: develop
                       githubApp:
                         clientId: "{{ secret('GITHUB_APP_CLIENT_ID') }}"
                         organization: kestra-io
                         privateKey: "{{ secret('GITHUB_APP_PRIVATE_KEY') }}"

                     - id: list
                       type: io.kestra.plugin.core.log.Log
                       message: "Cloned into {{ outputs.clone.directory }}"
                   """
        ),
        @Example(
            title = "Clone a repository with a personal access token.",
            full = true,
            code = """
                   id: github_clone_pat
                   namespace: company.team

                   tasks:
                     - id: clone
                       type: io.kestra.plugin.github.repositories.Clone
                       url: https://github.com/kestra-io/kestra
                       branch: develop
                       username: "{{ secret('GITHUB_USERNAME') }}"
                       password: "{{ secret('GITHUB_PAT') }}"
                   """
        )
    }
)
public class Clone extends AbstractClone {
    private static final String TOKEN_USERNAME = "x-access-token";

    @Schema(
        title = "GitHub App credentials",
        description = """
            Authenticates the clone as a GitHub App installation instead of a user. The App must be installed on the repository to clone. \
            Mutually exclusive with `username`, `password`, `privateKey` and `cloneSubmodules: true`."""
    )
    @Valid
    @PluginProperty(group = "connection")
    private GithubApp githubApp;

    @Override
    public AbstractClone.Output run(RunContext runContext) throws Exception {
        if (this.githubApp == null) {
            return super.run(runContext);
        }

        var withToken = withInstallationToken(runContext);
        try {
            return withToken.run(runContext);
        } catch (Exception e) {
            if (isAccessDenied(e)) {
                throw new IllegalStateException(
                    "GitHub refused access to the repository. Check that the GitHub App is installed on this repository "
                        + "(or its organization) with Contents read permission, and that the URL is correct. Cause: "
                        + CloneService.redactUserInfo(e.getMessage())
                );
            }
            throw e;
        }
    }

    // The token lives only on this copy so a retry of the task mints a new one.
    Clone withInstallationToken(RunContext runContext) throws Exception {
        rejectConflictingCredentials();
        rejectSubmodules(runContext);

        var installationToken = GithubAppAuth.issueInstallationToken(
            runContext,
            this.githubApp.getClientId(),
            this.githubApp.getInstallationId(),
            this.githubApp.getOrganization(),
            this.githubApp.getPrivateKey(),
            this.githubApp.getEndpoint(),
            this.githubApp.getProxy()
        );

        return this.toBuilder()
            .githubApp(null)
            .username(Property.ofValue(TOKEN_USERNAME))
            .password(Property.ofValue(installationToken.token()))
            .build();
    }

    // The parent reuses the HTTP credentials for every submodule remote, so the token would reach any submodule host.
    private void rejectSubmodules(RunContext runContext) throws Exception {
        if (this.cloneSubmodules != null && runContext.render(this.cloneSubmodules).as(Boolean.class).orElse(false)) {
            throw new IllegalArgumentException(
                "`githubApp` cannot be combined with `cloneSubmodules: true`, because the installation token would be sent to every submodule host. "
                    + "Use a personal access token with `username` and `password`, or chain `io.kestra.plugin.github.auth.AppToken` for submodules."
            );
        }
    }

    private void rejectConflictingCredentials() {
        var conflicts = new ArrayList<String>();
        if (this.username != null) {
            conflicts.add("`username`");
        }
        if (this.password != null) {
            conflicts.add("`password`");
        }
        if (this.privateKey != null) {
            conflicts.add("`privateKey`");
        }
        if (!conflicts.isEmpty()) {
            throw new IllegalArgumentException(
                "`githubApp` cannot be combined with " + String.join(", ", conflicts) + ". Remove them, or remove `githubApp`."
            );
        }
    }

    private static boolean isAccessDenied(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof TransportException && cause.getMessage() != null) {
                var message = cause.getMessage().toLowerCase(Locale.ROOT);
                if (message.contains("not authorized") || message.contains("authentication")
                    || message.contains("not found") || message.contains("403") || message.contains("401")) {
                    return true;
                }
            }
        }
        return false;
    }

    @Builder
    @Getter
    @ToString
    @Jacksonized
    public static class GithubApp {
        @Schema(
            title = "GitHub App client ID",
            description = """
                The fine-grained client identifier (`Iv23...`) or the numeric App ID. \
                Used as the JWT `iss` claim when signing."""
        )
        @NotNull
        @PluginProperty(group = "connection")
        private Property<String> clientId;

        @Schema(
            title = "GitHub App installation ID",
            description = """
                Numeric installation identifier. \
                Optional when `organization` is set; exactly one of `installationId` or `organization` is required."""
        )
        @PluginProperty(group = "connection")
        private Property<String> installationId;

        @Schema(
            title = "GitHub organization",
            description = """
                Organization login whose App installation is resolved with the App JWT. \
                Only organizations are supported; for a personal account set `installationId`. \
                Mutually exclusive with `installationId`."""
        )
        @PluginProperty(group = "connection")
        private Property<String> organization;

        @Schema(
            title = "GitHub App private key",
            description = """
                PEM-encoded RSA private key of the GitHub App, in PKCS#1 or PKCS#8 format."""
        )
        @NotNull
        @PluginProperty(group = "connection", secret = true)
        @ToString.Exclude
        private Property<String> privateKey;

        @Schema(
            title = "GitHub API endpoint",
            description = """
                GitHub or GitHub Enterprise Server API base URL used to issue the token, such as `https://ghe.acme.com/api/v3`. \
                Defaults to `https://api.github.com`."""
        )
        @Builder.Default
        @PluginProperty(group = "connection")
        private Property<String> endpoint = Property.ofValue(GithubAppAuth.DEFAULT_ENDPOINT);

        @Schema(
            title = "Proxy configuration",
            description = GithubProxy.PROXY_PROPERTY_DESCRIPTION + " Applies to the installation token request only, not to the Git operations."
        )
        @PluginProperty(group = "connection")
        private ProxyConfiguration proxy;
    }
}
