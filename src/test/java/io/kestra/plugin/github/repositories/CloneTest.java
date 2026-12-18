package io.kestra.plugin.github.repositories;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.github.AbstractGithubClientTest;
import io.kestra.plugin.github.MockController;
import jakarta.inject.Inject;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@KestraTest
class CloneTest extends AbstractGithubClientTest {
    private static final String TOKEN = "ghs_mocktoken_for_installation_52068731";

    @Inject
    private RunContextFactory runContextFactory;

    @TempDir
    Path tempDir;

    @Test
    void mintsTokenAndAuthenticatesGitCommandsWithIt() throws Exception {
        var runContext = runContextFactory.of();
        var task = appClone("file:///unused", Property.ofValue("52068731"), null);

        var copy = task.withInstallationToken(runContext);

        assertThat(MockController.lastPath).isEqualTo("/app/installations/52068731/access_tokens");
        assertThat(copy.getGithubApp()).isNull();
        assertThat(task.getGithubApp()).isNotNull();
        assertThat(task.getUsername()).isNull();
        assertThat(task.getPassword()).isNull();

        var repo = createSourceRepo();
        try (var git = Git.open(repo.toFile())) {
            var provider = credentialsProvider(copy.authentified(git.fetch(), runContext));
            var username = new CredentialItem.Username();
            var password = new CredentialItem.Password();

            assertThat(provider.get(new URIish("https://github.com/kestra-io/kestra"), username, password)).isTrue();
            assertThat(username.getValue()).isEqualTo("x-access-token");
            assertThat(new String(password.getValue())).isEqualTo(TOKEN);
        }
    }

    @Test
    void resolvesInstallationFromOrganization() throws Exception {
        var copy = appClone("file:///unused", null, Property.ofValue("kestra-io")).withInstallationToken(runContextFactory.of());

        assertThat(MockController.lastPath).isEqualTo("/app/installations/52068731/access_tokens");
        assertThat(copy).isNotNull();
    }

    @Test
    void clonesLocalRepositoryWithGithubApp() throws Exception {
        var repo = createSourceRepo();
        var runContext = runContextFactory.of();

        var output = appClone(repo.toUri().toString(), Property.ofValue("52068731"), null).run(runContext);

        assertThat(output.getDirectory()).isNotNull();
        assertThat(Files.readString(runContext.workingDir().path().resolve("hello.txt"))).isEqualTo("hello");
    }

    @Test
    void cachedCloneNeverStoresTheTokenInGitConfig() throws Exception {
        var repo = createSourceRepo();
        var runContext = runContextFactory.of();

        var task = appClone(repo.toUri().toString(), Property.ofValue("52068731"), null).toBuilder()
            .cache(Property.ofValue(true))
            .build();
        task.run(runContext);

        var config = Files.readString(runContext.workingDir().path().resolve(".git/config"));
        assertThat(config).doesNotContain(TOKEN).doesNotContain("x-access-token");
    }

    @Test
    void behavesLikeGitCloneWithoutGithubApp() throws Exception {
        var repo = createSourceRepo();
        var runContext = runContextFactory.of();

        var task = Clone.builder().id("clone").type(Clone.class.getName()).url(Property.ofValue(repo.toUri().toString())).build();
        task.run(runContext);

        assertThat(Files.readString(runContext.workingDir().path().resolve("hello.txt"))).isEqualTo("hello");
        assertThat(MockController.lastPath).isNull();
    }

    @Test
    void rejectsGithubAppWithUsernameAndPassword() throws Exception {
        var task = appClone("file:///unused", Property.ofValue("52068731"), null).toBuilder()
            .username(Property.ofValue("me"))
            .password(Property.ofValue("secret-pat"))
            .build();

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("`username`")
            .hasMessageContaining("`password`")
            .hasMessageNotContaining("secret-pat");
        assertThat(MockController.lastPath).isNull();
    }

    @Test
    void rejectsGithubAppWithSshPrivateKey() {
        var task = appClone("file:///unused", Property.ofValue("52068731"), null).toBuilder()
            .privateKey(Property.ofValue("ssh-key"))
            .build();

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("`privateKey`");
    }

    @Test
    void rejectsGithubAppWithSubmodules() {
        var task = appClone("file:///unused", Property.ofValue("52068731"), null).toBuilder()
            .cloneSubmodules(Property.ofValue(true))
            .build();

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("`cloneSubmodules: true`");
        assertThat(MockController.lastPath).isNull();
    }

    @Test
    void githubAppProxyIsUsedForTheTokenRequest() {
        var base = appClone("file:///unused", Property.ofValue("52068731"), null);
        var app = base.getGithubApp();
        var task = base.toBuilder()
            .githubApp(Clone.GithubApp.builder()
                .clientId(app.getClientId())
                .installationId(app.getInstallationId())
                .privateKey(app.getPrivateKey())
                .endpoint(app.getEndpoint())
                .proxy(ProxyConfiguration.builder().address(Property.ofValue("proxy.acme.com")).port(Property.ofValue(3128)).build())
                .build())
            .build();

        // an address with the default DIRECT type is rejected by the proxy helper, which proves the proxy reaches the token call
        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("proxy.type");
        assertThat(MockController.lastPath).isNull();
    }

    @Test
    void requiresInstallationIdOrOrganization() {
        var task = appClone("file:///unused", null, null);

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Set exactly one of `installationId` or `organization`.");
    }

    @Test
    void emptyPrivateKeyNamesTheField() {
        var base = appClone("file:///unused", Property.ofValue("52068731"), null);
        var task = base.toBuilder()
            .githubApp(Clone.GithubApp.builder()
                .clientId(Property.ofValue("Iv23liccgbXX6rx5d4gV"))
                .installationId(Property.ofValue("52068731"))
                .privateKey(Property.ofValue(""))
                .build())
            .build();

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("`privateKey`");
    }

    @Test
    void unknownOrganizationSurfacesAppTokenMessage() {
        var task = appClone("file:///unused", null, Property.ofValue("missing-org"));

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("GitHub App is not installed on organization missing-org.")
            .hasMessageNotContaining(TOKEN);
    }

    @Test
    void rejectedJwtSurfacesAppTokenMessage() {
        var task = appClone("file:///unused", null, Property.ofValue("unauthorized-org"));

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("GitHub installation lookup failed with HTTP 401: the App JWT was rejected, check clientId and privateKey.");
    }

    @Test
    void repositoryAccessDeniedHintsAtAppInstallation() throws Exception {
        var url = embeddedServer.getURI() + "/kestra-io/not-installed.git";
        var task = appClone(url, Property.ofValue("52068731"), null);

        assertThatThrownBy(() -> task.run(runContextFactory.of()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("GitHub App is installed on this repository")
            .hasMessageNotContaining(TOKEN);
    }

    private Clone appClone(String url, Property<String> installationId, Property<String> organization) {
        try {
            var key = KeyPairGenerator.getInstance("RSA");
            key.initialize(2048);
            var pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(key.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";

            return Clone.builder()
                .id("clone")
                .type(Clone.class.getName())
                .url(Property.ofValue(url))
                .githubApp(Clone.GithubApp.builder()
                    .clientId(Property.ofValue("Iv23liccgbXX6rx5d4gV"))
                    .installationId(installationId)
                    .organization(organization)
                    .privateKey(Property.ofValue(pem))
                    .endpoint(Property.ofValue(embeddedServer.getURI().toString()))
                    .build())
                .build();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Path createSourceRepo() throws Exception {
        var repo = Files.createDirectory(tempDir.resolve("source-" + System.nanoTime()));
        try (var git = Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call()) {
            Files.writeString(repo.resolve("hello.txt"), "hello");
            git.add().addFilepattern("hello.txt").call();
            git.commit().setMessage("init").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").setSign(false).call();
        }
        return repo;
    }

    // TransportCommand exposes no getter for its credentials provider, and a file:// clone never calls it
    private static CredentialsProvider credentialsProvider(TransportCommand<?, ?> command) throws Exception {
        var field = TransportCommand.class.getDeclaredField("credentialsProvider");
        field.setAccessible(true);
        return (CredentialsProvider) field.get(command);
    }
}
