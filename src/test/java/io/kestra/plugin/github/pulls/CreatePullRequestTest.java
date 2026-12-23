package io.kestra.plugin.github.pulls;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.github.AbstractGithubClientTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.HttpException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@KestraTest
public class CreatePullRequestTest extends AbstractGithubClientTest {
    @Inject
    private RunContextFactory runContextFactory;

    @Test
    void run() throws Exception {
        var runContext = runContextFactory.of();

        var task = Create.builder()
            .oauthToken(Property.ofValue(""))
            .endpoint(Property.ofValue(embeddedServer.getURI().toString()))
            .repository(Property.ofValue("kestra-io/mock-kestra"))
            .sourceBranch(Property.ofValue("dev"))
            .targetBranch(Property.ofValue("test"))
            .title(Property.ofValue("Test Kestra Github plugin"))
            .body(Property.ofValue("This is a test for creating a new pull request in repository by oauth token"))
            .maintainerCanModify(Property.ofValue(true))
            .build();

        Create.Output run = task.run(runContext);

        assertThat(run.getIssueUrl()).isNotNull();
        assertThat(run.getPullRequestUrl()).isNotNull();
    }

    @Test
    void runWithAppInstallationToken() throws Exception {
        var runContext = runContextFactory.of();

        var task = Create.builder()
            .appInstallationToken(Property.ofValue("dummy"))
            .endpoint(Property.ofValue(embeddedServer.getURI().toString()))
            .repository(Property.ofValue("kestra-io/mock-kestra-app"))
            .sourceBranch(Property.ofValue("dev"))
            .targetBranch(Property.ofValue("test"))
            .title(Property.ofValue("Test Kestra Github plugin"))
            .body(Property.ofValue("The repository permissions are all false, as with a GitHub App installation token"))
            .build();

        Create.Output run = task.run(runContext);

        assertThat(run.getPullRequestUrl()).hasToString("https://github.com/kestra-io/mock-kestra-app/pull/11");
        assertThat(run.getIssueUrl()).isNotNull();
    }

    @Test
    void failsWhenTokenCannotCreatePullRequest() {
        var runContext = runContextFactory.of();

        var task = Create.builder()
            .oauthToken(Property.ofValue(""))
            .endpoint(Property.ofValue(embeddedServer.getURI().toString()))
            .repository(Property.ofValue("kestra-io/mock-kestra-forbidden"))
            .sourceBranch(Property.ofValue("dev"))
            .targetBranch(Property.ofValue("test"))
            .title(Property.ofValue("Test Kestra Github plugin"))
            .build();

        assertThatThrownBy(() -> task.run(runContext))
            .isInstanceOf(HttpException.class)
            .hasMessageContaining("Resource not accessible by integration");
    }
}
