package io.kestra.plugin.github.cli;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.scripts.exec.AbstractExecScript;
import io.kestra.plugin.scripts.exec.scripts.models.DockerOptions;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;
import io.kestra.plugin.scripts.runner.docker.Docker;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString(callSuper = false)
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Run GitHub CLI commands in a task runner",
    description = """
        Executes one or more `gh` commands via the configured task runner (Docker by default).
        The `oauthToken` is exported as `GH_TOKEN`, and also as `GH_ENTERPRISE_TOKEN` when `env` sets `GH_HOST`. Values set in `env` override them.
        """
)
@Plugin(
    examples = {
        @Example(
            full = true,
            title = "Preview the security baseline of a repository with gh-secure",
            code = """
                id: github_secure_repo
                namespace: company.team

                tasks:
                  - id: gh_secure
                    type: io.kestra.plugin.github.cli.CLI
                    oauthToken: "{{ secret('GITHUB_TOKEN') }}"
                    # The default image is Alpine and gh-secure is a bash script, so install bash first.
                    beforeCommands:
                      - apk add --no-cache bash
                    commands:
                      - gh extension install GitHubSecurityLab/gh-secure
                      # --repo is required because the task starts in an empty folder, --yes avoids the interactive prompt.
                      # Remove --dry-run to apply the changes; the token needs admin rights on the repository.
                      - gh secure --yes --dry-run --repo my-org/my-repo
                """
        ),
        @Example(
            full = true,
            title = "Call the API and keep the result as an output file",
            code = """
                id: github_cli_api
                namespace: company.team

                tasks:
                  - id: gh_api
                    type: io.kestra.plugin.github.cli.CLI
                    oauthToken: "{{ secret('GITHUB_TOKEN') }}"
                    outputFiles:
                      - releases.json
                    commands:
                      - gh api repos/kestra-io/kestra/releases > releases.json
                """
        )
    }
)
public class CLI extends AbstractExecScript implements RunnableTask<ScriptOutput> {
    private static final String DEFAULT_IMAGE = "ghcr.io/kestra-io/ghcli";

    @Schema(
        title = "GitHub OAuth token",
        description = """
            GitHub personal access token or app installation token, exported as `GH_TOKEN`.
            For GitHub Enterprise Server, set `GH_HOST` in `env`: the token is then also exported as `GH_ENTERPRISE_TOKEN`, which `gh` reads for that host. Values set in `env` override them.
            """
    )
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    protected Property<String> oauthToken;

    @Schema(
        title = "Commands",
        description = """
        Shell commands executed through the `interpreter` (`/bin/sh -c` by default), rendered before execution.
        """
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<List<String>> commands;

    @Schema(
        title = "Task runner",
        description = """
            Runner plugin configuration; defaults to Docker.
            """
    )
    @PluginProperty(group = "execution")
    @Builder.Default
    @Valid
    private TaskRunner<?> taskRunner = Docker.instance();

    @Schema(
        title = "Container image",
        description = """
            Used when the task runner is container-based. Defaults to `ghcr.io/kestra-io/ghcli`, the GitHub CLI image published by Kestra.
            The image receives your GitHub token, so if you set your own image, use a source you trust.
            """
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<String> containerImage = Property.ofValue(DEFAULT_IMAGE);

    @Override
    public ScriptOutput run(RunContext runContext) throws Exception {
        var commands = this.commands(runContext)
            .withInterpreter(this.getInterpreter())
            .withBeforeCommands(this.getBeforeCommands())
            .withBeforeCommandsWithOptions(true)
            .withCommands(this.commands);

        return commands
            .withEnv(this.getEnv(runContext))
            .run();
    }

    @Override
    protected DockerOptions injectDefaults(RunContext runContext, DockerOptions original) {
        return original;
    }

    private Map<String, String> getEnv(RunContext runContext) throws IllegalVariableEvaluationException {
        var envs = new HashMap<String, String>();
        var rEnv = runContext.render(this.env).asMap(String.class, String.class);

        runContext.render(this.oauthToken).as(String.class)
            .filter(rToken -> !rToken.isBlank())
            .ifPresent(rToken -> {
                envs.put("GH_TOKEN", rToken);
                // gh reads GH_ENTERPRISE_TOKEN for GitHub Enterprise Server, which is selected with GH_HOST
                if (rEnv.containsKey("GH_HOST")) {
                    envs.put("GH_ENTERPRISE_TOKEN", rToken);
                }
            });

        // The user env goes last, so it overrides both token variables
        envs.putAll(rEnv);

        return envs;
    }
}