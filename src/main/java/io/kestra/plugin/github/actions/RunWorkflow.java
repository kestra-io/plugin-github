package io.kestra.plugin.github.actions;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.github.AbstractGithubTask;
import io.kestra.plugin.github.GithubProxy;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.kohsuke.github.GHEvent;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHWorkflow;
import org.kohsuke.github.GHWorkflowRun;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.kestra.plugin.github.actions.RunUtils.lower;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Dispatch a workflow run",
    description = "Triggers a `workflow_dispatch` event for a workflow in the target repository. The authenticated token must be allowed to read the repository and run workflows on the selected ref. Outputs the id and URL of the created run. With `wait: true`, polls until the run completes and fails the task when the conclusion is not `success`. The run id comes from the dispatch response (`return_run_details`). When GitHub does not return it (older GitHub Enterprise Server), the created run is detected as the newest `workflow_dispatch` run of this workflow on the ref, so two executions dispatching the same workflow and ref at the same moment can report each other's run."
)
@Plugin(
    examples = {
        @Example(
            title = "Trigger a GitHub Action workflow manually.",
            full = true,
            code = """
                id: run_github_action_workflow_flow
                namespace: company.team

                tasks:
                  - id: run_workflow
                    type: io.kestra.plugin.github.actions.RunWorkflow
                    oauthToken: "{{ secret('GITHUB_ACCESS_TOKEN') }}"
                    repository: your_owner/your_repository
                    workflowId: your_workflow_id
                    ref: your_branch_or_tag_name
                    inputs:
                      foo:bar
                """
        ),
        @Example(
            title = "Run a workflow and wait for the result.",
            full = true,
            code = """
                id: github_actions_run_and_wait
                namespace: company.team

                tasks:
                  - id: run_workflow
                    type: io.kestra.plugin.github.actions.RunWorkflow
                    oauthToken: "{{ secret('GITHUB_ACCESS_TOKEN') }}"
                    repository: my-org/my-repo
                    workflowId: ci.yml
                    ref: main
                    wait: true
                    waitTimeout: PT30M

                  - id: log_result
                    type: io.kestra.plugin.core.log.Log
                    message: "Run {{ outputs.run_workflow.runId }} ended with {{ outputs.run_workflow.conclusion }}: {{ outputs.run_workflow.htmlUrl }}"
                """
        )
    }
)
public class RunWorkflow extends AbstractGithubTask implements RunnableTask<RunWorkflow.Output> {
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson(false);
    private static final String DEFAULT_ENDPOINT = "https://api.github.com";
    private static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration LOOKUP_INTERVAL = Duration.ofSeconds(2);

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final AtomicReference<Runnable> killable = new AtomicReference<>();

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final AtomicBoolean isKilled = new AtomicBoolean(false);

    @Schema(
        title = "Target repository",
        description = "Repository in `owner/repo` format containing the workflow. The authenticated token must have access to this repository."
    )
    @PluginProperty(group = "destination")
    private Property<String> repository;

    @Schema(
        title = "Workflow ID or filename",
        description = "Workflow identifier accepted by the GitHub API such as a numeric ID or a workflow filename like `build.yml`"
    )
    @PluginProperty(group = "advanced")
    private Property<String> workflowId;

    @Schema(
        title = "Workflow ref",
        description = "Branch or tag name used to resolve the workflow file. This ref must exist in the target repository."
    )
    @PluginProperty(group = "advanced")
    private Property<String> ref;

    @Schema(
        title = "Workflow inputs map",
        description = "Key/value payload passed to workflow `inputs`. Property values are rendered before the dispatch request is sent",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED
    )
    @PluginProperty(group = "source")
    private Property<Map<String, Object>> inputs;

    @Schema(
        title = "Wait for completion",
        description = """
            When `true`, polls the created run until it is completed. When `false` (default), the task returns as soon as the created run is found, without waiting for it to complete.

            When the dispatch returned a run id, the task retries for up to 30 seconds while GitHub does not expose the run yet, then fails if it is still not visible. \
            When the dispatch returned no run id (older GitHub Enterprise Server), `wait: true` looks for the newest matching run for up to 30 seconds, \
            while `wait: false` looks only once and returns empty outputs if the run is not visible yet."""
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Boolean> wait = Property.ofValue(false);

    @Schema(
        title = "Poll interval",
        description = "Delay between two status checks when `wait` is `true`."
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Duration> pollInterval = Property.ofValue(Duration.ofSeconds(5));

    @Schema(
        title = "Wait timeout",
        description = "Maximum time to wait for the run to complete when `wait` is `true`. Separate from the task-level `timeout`, which stops the task on the worker."
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<Duration> waitTimeout = Property.ofValue(Duration.ofHours(1));

    @Schema(
        title = "Cancel the run on timeout",
        description = "When `true`, cancels the GitHub run if the wait timeout is reached."
    )
    @Builder.Default
    @PluginProperty(group = "reliability")
    private Property<Boolean> cancelOnTimeout = Property.ofValue(false);

    @Schema(
        title = "Fail on unsuccessful conclusion",
        description = "When `true` (default), the task fails if the finished run's conclusion is not `success`, which includes `skipped` and `neutral`. Only used when `wait` is `true`."
    )
    @Builder.Default
    @PluginProperty(group = "reliability")
    private Property<Boolean> failOnConclusion = Property.ofValue(true);

    @Override
    public Output run(RunContext runContext) throws Exception {
        var logger = runContext.logger();
        var gitHub = connect(runContext);

        var repo = gitHub.getRepository(runContext.render(repository).as(String.class).orElse(null));
        var workflow = repo.getWorkflow(runContext.render(workflowId).as(String.class).orElse(null));
        var rRef = runContext.render(ref).as(String.class).orElse(null);
        var rWait = runContext.render(wait).as(Boolean.class).orElse(false);

        var lastKnownRunId = 0L;
        var canTrackRun = true;
        try {
            lastKnownRunId = latestRunId(repo, workflow, rRef);
        } catch (IOException | RuntimeException e) {
            canTrackRun = false;
            logger.warn("Unable to read existing workflow runs, the run id will not be available: {}", e.getMessage());
        }

        var rRepository = runContext.render(repository).as(String.class).orElse(null);
        var dispatchedRunId = dispatch(runContext, rRepository, workflow, rRef);

        GHWorkflowRun run;
        if (dispatchedRunId.isPresent()) {
            var dispatchedId = dispatchedRunId.get();
            logger.debug("Run id {} taken from the dispatch response (return_run_details)", dispatchedId);
            killable.set(() -> cancelRun(repo, dispatchedId, logger));
            run = getVisibleRun(repo, dispatchedId, logger, LOOKUP_TIMEOUT, LOOKUP_INTERVAL);
        } else {
            logger.debug("The dispatch response had no run id, falling back to the lookup of the newest workflow_dispatch run");
            if (!canTrackRun) {
                if (rWait) {
                    throw new IllegalStateException("Cannot wait for the workflow run because its runs could not be listed");
                }
                return Output.builder().build();
            }

            run = findNewRun(repo, workflow, rRef, lastKnownRunId, rWait ? LOOKUP_TIMEOUT : Duration.ZERO);
            if (run == null) {
                if (rWait) {
                    throw new IllegalStateException("The dispatched workflow run was not found after " + LOOKUP_TIMEOUT);
                }
                logger.warn("The dispatched workflow run is not visible on GitHub yet, returning without run details");
                return Output.builder().build();
            }
            if (rWait) {
                var foundRunId = run.getId();
                killable.set(() -> cancelRun(repo, foundRunId, logger));
            }
        }

        logger.info("Workflow run {} started: {}", run.getId(), run.getHtmlUrl());

        if (killable.get() != null && isKilled.get()) {
            cancelRun(repo, run.getId(), logger);
            throw new IllegalStateException("The execution was killed, workflow run " + run.getId() + " was cancelled");
        }

        if (!rWait) {
            return toOutput(run);
        }

        return toOutput(waitForCompletion(runContext, run, repo));
    }

    private Optional<Long> dispatch(RunContext runContext, String rRepository, GHWorkflow workflow, String rRef) throws Exception {
        var body = new LinkedHashMap<String, Object>();
        body.put("ref", rRef);
        var rInputs = runContext.render(inputs).asMap(String.class, Object.class);
        if (!rInputs.isEmpty()) {
            body.put("inputs", rInputs);
        }
        body.put("return_run_details", true);

        var rEndpoint = runContext.render(getEndpoint()).as(String.class)
            .orElse(DEFAULT_ENDPOINT)
            .replaceFirst("/+$", "");
        var url = "%s/repos/%s/actions/workflows/%d/dispatches".formatted(rEndpoint, rRepository, workflow.getId());

        var httpConfig = GithubProxy.httpConfiguration(runContext, getProxy()).allowFailed(Property.ofValue(true)).build();
        try (var client = new GithubProxy.Client(runContext, getProxy(), httpConfig)) {
            var request = HttpRequest.builder()
                .uri(URI.create(url))
                .method("POST")
                .body(HttpRequest.StringRequestBody.builder().content(MAPPER.writeValueAsString(body)).build())
                .addHeader("Authorization", "Bearer " + resolveToken(runContext))
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/vnd.github+json")
                .build();
            var response = client.request(request, String.class);
            var status = response.getStatus().getCode();
            GithubProxy.checkStatus(runContext, getProxy(), status);

            if (status == 204) {
                return Optional.empty();
            }
            var responseBody = response.getBody();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException(
                    "Failed to dispatch workflow %d of %s (HTTP %d): %s".formatted(workflow.getId(), rRepository, status, responseBody)
                );
            }
            if (responseBody == null || responseBody.isBlank()) {
                return Optional.empty();
            }
            var runId = MAPPER.readTree(responseBody).path("workflow_run_id").asLong(0);
            return runId > 0 ? Optional.of(runId) : Optional.empty();
        }
    }

    @Override
    public void kill() {
        if (isKilled.compareAndSet(false, true)) {
            Optional.ofNullable(killable.get()).ifPresent(Runnable::run);
        }
    }

    private static boolean cancelRun(GHRepository repo, long runId, Logger logger) {
        try {
            repo.getWorkflowRun(runId).cancel();
            logger.warn("Execution killed, cancelled workflow run {}", runId);
            return true;
        } catch (Exception e) {
            logger.warn("Unable to cancel workflow run {}: {}", runId, e.getMessage());
            return false;
        }
    }

    private GHWorkflowRun latestRun(GHRepository repo, GHWorkflow workflow, String rRef) throws IOException {
        var seen = 0;
        for (var candidate : repo.queryWorkflowRuns().event(GHEvent.WORKFLOW_DISPATCH).branch(rRef).list().withPageSize(30)) {
            if (candidate.getWorkflowId() == workflow.getId()) {
                return candidate;
            }
            if (++seen >= 100) {
                break;
            }
        }
        return null;
    }

    private long latestRunId(GHRepository repo, GHWorkflow workflow, String rRef) throws IOException {
        var latest = latestRun(repo, workflow, rRef);
        return latest == null ? 0 : latest.getId();
    }

    private GHWorkflowRun findNewRun(GHRepository repo, GHWorkflow workflow, String rRef, long lastKnownRunId, Duration lookupTimeout) throws Exception {
        var deadline = Instant.now().plus(lookupTimeout);
        while (true) {
            var candidate = latestRun(repo, workflow, rRef);
            if (candidate != null && candidate.getId() > lastKnownRunId) {
                return candidate;
            }
            if (!Instant.now().plus(LOOKUP_INTERVAL).isBefore(deadline)) {
                return null;
            }
            Thread.sleep(LOOKUP_INTERVAL.toMillis());
        }
    }

    // GitHub is eventually consistent: a run id returned by the dispatch can answer 404 for a few seconds.
    GHWorkflowRun getVisibleRun(GHRepository repo, long runId, Logger logger, Duration lookupTimeout, Duration lookupInterval) throws Exception {
        var deadline = Instant.now().plus(lookupTimeout);
        while (true) {
            try {
                return repo.getWorkflowRun(runId);
            } catch (GHFileNotFoundException e) {
                var killed = isKilled.get();
                // kill() makes a single attempt on its own thread; keep trying here, on the task thread, until the run is visible
                if (killed && cancelRun(repo, runId, logger)) {
                    throw new IllegalStateException("The execution was killed, workflow run " + runId + " was cancelled", e);
                }
                if (!Instant.now().plus(lookupInterval).isBefore(deadline)) {
                    throw new IllegalStateException(
                        killed
                            ? "The execution was killed but workflow run " + runId + " on " + repo.getFullName() + " could not be cancelled within " + lookupTimeout
                                + ", cancel it manually on GitHub"
                            : "Workflow run " + runId + " dispatched on " + repo.getFullName() + " is still not visible after " + lookupTimeout
                                + ", check the run on GitHub and retry", e);
                }
                logger.debug("Workflow run {} is not visible yet (404), retrying in {}", runId, lookupInterval);
                Thread.sleep(lookupInterval.toMillis());
            }
        }
    }

    private GHWorkflowRun waitForCompletion(RunContext runContext, GHWorkflowRun run, GHRepository repo) throws Exception {
        var logger = runContext.logger();
        var rPollInterval = runContext.render(pollInterval).as(Duration.class).orElse(Duration.ofSeconds(5));
        var rWaitTimeout = runContext.render(waitTimeout).as(Duration.class).orElse(Duration.ofHours(1));
        if (rPollInterval.isZero() || rPollInterval.isNegative() || rWaitTimeout.isZero() || rWaitTimeout.isNegative()) {
            throw new IllegalArgumentException("`pollInterval` and `waitTimeout` must be positive durations, got " + rPollInterval + " and " + rWaitTimeout);
        }
        var deadline = Instant.now().plus(rWaitTimeout);

        while (run.getStatus() != GHWorkflowRun.Status.COMPLETED) {
            if (Instant.now().isAfter(deadline)) {
                if (runContext.render(cancelOnTimeout).as(Boolean.class).orElse(false)) {
                    logger.warn("Wait timeout reached, cancelling workflow run {}", run.getId());
                    try {
                        run.cancel();
                    } catch (Exception e) {
                        logger.warn("Unable to cancel workflow run {}: {}", run.getId(), e.getMessage());
                    }
                }
                throw new IllegalStateException("Workflow run " + run.getId() + " did not complete within " + rWaitTimeout);
            }
            Thread.sleep(rPollInterval.toMillis());
            run = getVisibleRun(repo, run.getId(), logger, LOOKUP_TIMEOUT, LOOKUP_INTERVAL);
            logger.debug("Workflow run {} status: {}", run.getId(), run.getStatus());
        }

        var failOnError = runContext.render(failOnConclusion).as(Boolean.class).orElse(true);
        if (failOnError && run.getConclusion() != GHWorkflowRun.Conclusion.SUCCESS) {
            throw new IllegalStateException(
                "Workflow run " + run.getId() + " ended with conclusion '" + lower(run.getConclusion()) + "': " + run.getHtmlUrl()
            );
        }

        return run;
    }

    private Output toOutput(GHWorkflowRun run) throws IOException {
        var url = run.getHtmlUrl();
        return Output.builder()
            .runId(run.getId())
            .htmlUrl(url == null ? null : url.toString())
            .status(lower(run.getStatus()))
            .conclusion(lower(run.getConclusion()))
            .build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Run ID", description = "Id of the workflow run created by the dispatch. Empty if the run could not be found.")
        private final Long runId;

        @Schema(title = "Run URL", description = "URL of the workflow run on GitHub.")
        private final String htmlUrl;

        @Schema(title = "Run status", description = "Status of the run when the task ended, for example `queued`, `in_progress` or `completed`.")
        private final String status;

        @Schema(title = "Run conclusion", description = "Conclusion of the run such as `success` or `failure`. Only set when the run is completed.")
        private final String conclusion;
    }
}
