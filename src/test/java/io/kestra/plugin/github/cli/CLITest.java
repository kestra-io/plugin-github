package io.kestra.plugin.github.cli;

import java.util.List;
import java.util.Map;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTaskException;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.core.runner.Process;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class CLITest {
    @Inject
    private RunContextFactory runContextFactory;

    @Test
    void shouldInjectTokenAsGhToken() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofValue("fake-token"))
            .commands(Property.ofValue(List.of("test \"$GH_TOKEN\" = \"fake-token\"")))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var output = task.run(runContext);

        assertThat(output.getExitCode()).isEqualTo(0);
    }

    @Test
    void userEnvOverridesToken() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofValue("from-token"))
            .env(Property.ofValue(Map.of("GH_TOKEN", "from-env")))
            .commands(Property.ofValue(List.of("test \"$GH_TOKEN\" = \"from-env\"")))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var output = task.run(runContext);

        assertThat(output.getExitCode()).isEqualTo(0);
    }

    @Test
    void failingCommandShouldFailTheTask() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofValue("fake-token"))
            .commands(Property.ofValue(List.of("exit 1")))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var exception = assertThrows(RunnableTaskException.class, () -> task.run(runContext));
        var output = (ScriptOutput) exception.getOutput();

        assertThat(output.getExitCode()).isEqualTo(1);
    }

    @Test
    void outputFileShouldBeCaptured() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofValue("fake-token"))
            .outputFiles(Property.ofValue(List.of("result.txt")))
            .commands(Property.ofValue(List.of("echo hello > result.txt")))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var output = task.run(runContext);

        assertThat(output.getExitCode()).isEqualTo(0);
        assertThat(output.getOutputFiles()).containsKey("result.txt");

        try (var file = runContext.storage().getFile(output.getOutputFiles().get("result.txt"))) {
            assertThat(new String(file.readAllBytes()).trim()).isEqualTo("hello");
        }
    }

    @Test
    void defaultDockerRunnerShouldRunGh() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .oauthToken(Property.ofValue("fake-token"))
            .commands(Property.ofValue(List.of(
                "gh --version",
                "test \"$GH_TOKEN\" = \"fake-token\""
            )))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var output = task.run(runContext);

        assertThat(output.getExitCode()).isEqualTo(0);
    }

    @Test
    void toStringShouldNotExposeSecrets() {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .oauthToken(Property.ofValue("super-secret-token"))
            .env(Property.ofValue(Map.of("SECRET_KEY", "super-secret-value")))
            .commands(Property.ofValue(List.of("gh --version")))
            .build();

        assertThat(task.toString()).doesNotContain("super-secret-token");
        assertThat(task.toString()).doesNotContain("super-secret-value");
    }

    @Test
    void firstFailingCommandShouldStopTheRunByDefault() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .commands(Property.ofValue(List.of("false", "echo should-not-run")))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThrows(RunnableTaskException.class, () -> task.run(runContext));
    }

    @Test
    void expressionsShouldBeRenderedBeforeReachingTheProcess() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofExpression("{{ inputs.token }}"))
            .commands(Property.ofExpression("[\"test $GH_TOKEN = rendered-token\", \"test {{ inputs.word }} = hello\"]"))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of("token", "rendered-token", "word", "hello"));

        assertThat(task.run(runContext).getExitCode()).isEqualTo(0);
    }

    @Test
    void enterpriseTokenShouldNotBeExportedWithoutGhHost() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofValue("fake-token"))
            .commands(Property.ofValue(List.of(
                "test \"$GH_TOKEN\" = \"fake-token\"",
                "test -z \"$GH_ENTERPRISE_TOKEN\""
            )))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThat(task.run(runContext).getExitCode()).isEqualTo(0);
    }

    @Test
    void tokenShouldAlsoBeExportedForGitHubEnterpriseServer() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofValue("fake-token"))
            .env(Property.ofValue(Map.of("GH_HOST", "github.example.com")))
            .commands(Property.ofValue(List.of(
                "test \"$GH_TOKEN\" = \"fake-token\"",
                "test \"$GH_ENTERPRISE_TOKEN\" = \"fake-token\""
            )))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThat(task.run(runContext).getExitCode()).isEqualTo(0);
    }

    @Test
    void blankGhHostShouldNotExportEnterpriseToken() throws Exception {
        var task = CLI.builder()
            .id(IdUtils.create())
            .type(CLI.class.getName())
            .taskRunner(Process.instance())
            .oauthToken(Property.ofValue("fake-token"))
            .env(Property.ofValue(Map.of("GH_HOST", "")))
            .commands(Property.ofValue(List.of(
                "test \"$GH_TOKEN\" = \"fake-token\"",
                "test -z \"$GH_ENTERPRISE_TOKEN\""
            )))
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThat(task.run(runContext).getExitCode()).isEqualTo(0);
    }
}