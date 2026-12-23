package io.kestra.plugin.github.pulls;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.github.AbstractGithubTask;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.*;
import lombok.experimental.SuperBuilder;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHTeam;
import org.kohsuke.github.GHUser;
import org.kohsuke.github.GitHub;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import io.kestra.core.models.annotations.PluginProperty;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Create a pull request",
    description = "Creates a GitHub pull request from a head branch to a base branch. The authenticated token must be allowed to open pull requests in the target repository."
)
@Plugin(
    examples = {
        @Example(
            title = "Create a pull request in a repository.",
            full = true,
            code = """
                   id: github_pulls_create_flow
                   namespace: company.team

                   tasks:
                     - id: create_pull_request
                       type: io.kestra.plugin.github.pulls.Create
                       oauthToken: "{{ secret('GITHUB_ACCESS_TOKEN') }}"
                       repository: kestra-io/kestra
                       sourceBranch: develop
                       targetBranch: main
                       title: Merge develop to main
                       body: "Request to merge changes from develop into main"
                   """
        )
    }
)
public class Create extends AbstractGithubTask implements RunnableTask<Create.Output> {
    @Schema(
        title = "Target repository",
        description = "Repository in `owner/repo` format where the pull request will be opened"
    )
    @PluginProperty(group = "destination")
    private Property<String> repository;

    @Schema(
        title = "Source (head) branch",
        description = "Required branch with changes. For cross-repo PRs, prefix with `username:branch`."
    )
    @PluginProperty(group = "source")
    private Property<String> sourceBranch;

    @Schema(
        title = "Target (base) branch",
        description = "Required branch to merge into; must exist in the target repository."
    )
    @PluginProperty(group = "destination")
    private Property<String> targetBranch;

    @Schema(
        title = "Pull request title",
        description = "Required short summary."
    )
    @PluginProperty(group = "advanced")
    private Property<String> title;

    @Schema(
        title = "Pull request body",
        description = "Markdown description for the pull request. This value is rendered before the request is sent"
    )
    @PluginProperty(group = "main")
    private Property<String> body;

    @Schema(
        title = "Allow maintainers to modify",
        description = "If true, maintainers of the target repo can push to the source branch. Defaults to false."
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> maintainerCanModify = Property.ofValue(Boolean.FALSE);

    @Schema(
        title = "Create as draft",
        description = "If true, opens the pull request in draft state. Defaults to false."
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> draft = Property.ofValue(Boolean.FALSE);

    @Schema(
        title = "Reviewers",
        description = "GitHub usernames or team slugs to request as pull request reviewers. Prefix team slugs with `team:` (e.g. `team:backend`)."
    )
    private Property<List<String>> reviewers;

    @Override
    public Output run(RunContext runContext) throws Exception {
        GitHub gitHub = connect(runContext);

        String rRepository = runContext.render(this.repository).as(String.class).orElse(null);
        GHRepository repo = gitHub.getRepository(rRepository);

        // Don't check repo.hasPullAccess() here: the repository "permissions" field describes a user's
        // collaborator role and is always false for a GitHub App installation token. If the token can't
        // open the pull request, createPullRequest throws and the task fails.

        String head = runContext.render(this.sourceBranch).as(String.class).orElse(null);
        String base = runContext.render(this.targetBranch).as(String.class).orElse(null);

        var pullRequest = repo.createPullRequest(
            runContext.render(this.title).as(String.class).orElse(null),
            head,
            base,
            runContext.render(this.body).as(String.class).orElse(null),
            runContext.render(this.maintainerCanModify).as(Boolean.class).orElseThrow(),
            runContext.render(this.draft).as(Boolean.class).orElseThrow()
        );

        if (this.reviewers != null) {
            var rReviewers = runContext.render(this.reviewers).asList(String.class);
            if (!rReviewers.isEmpty()) {
                var users = new ArrayList<GHUser>();
                var teamSlugs = new ArrayList<String>();
                for (var entry : rReviewers) {
                    if (entry.startsWith("team:")) {
                        teamSlugs.add(entry.substring("team:".length()));
                    } else {
                        users.add(gitHub.getUser(entry));
                    }
                }
                if (!users.isEmpty()) {
                    pullRequest.requestReviewers(users);
                }
                if (!teamSlugs.isEmpty()) {
                    var org = gitHub.getOrganization(rRepository.split("/")[0]);
                    var teams = new ArrayList<GHTeam>();
                    for (var slug : teamSlugs) {
                        teams.add(org.getTeamBySlug(slug));
                    }
                    pullRequest.requestTeamReviewers(teams);
                }
            }
        }

        return Output
            .builder()
            .issueUrl(pullRequest.getIssueUrl())
            .pullRequestUrl(pullRequest.getHtmlUrl())
            .build();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(
            title = "Issue API URL",
            description = "GitHub API URL for the pull request issue resource"
        )
        private URL issueUrl;

        @Schema(
            title = "Pull request URL",
            description = "GitHub URL for the created pull request"
        )
        private URL pullRequestUrl;
    }

}
