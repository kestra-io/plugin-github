# How to use the GitHub plugin

Use the GitHub REST API from Kestra flows to automate issues, pull requests, Actions workflows, and search. To clone a repository, including as a GitHub App, use `io.kestra.plugin.github.repositories.Clone`; `plugin-git` handles other git protocol operations like push.

## Authentication

Set `oauthToken` to a GitHub Personal Access Token (PAT) or a GitHub App installation token. Fine-grained PATs are preferred — scope them to the minimum repositories and permissions needed. Store the token in a [secret](https://kestra.io/docs/concepts/secret) and reference it with `{{ secret('GITHUB_TOKEN') }}`. The `cli.CLI` task uses the same `oauthToken` and exports it to the `gh` command line as `GH_TOKEN`. For GitHub Enterprise Server, set `GH_HOST` in `env`, because `cli.CLI` has no `endpoint` property: the token is then also exported as `GH_ENTERPRISE_TOKEN`. Values set in the task's `env` override them.

`repositories.Clone` takes its own `githubApp` object (`clientId`, `installationId` or `organization`, `privateKey`, `endpoint`) and issues a fresh installation token on each run, or `username` and `password` (PAT) like `io.kestra.plugin.git.Clone`. `githubApp` cannot be combined with `username`, `password`, `privateKey` or `cloneSubmodules: true`.

## Proxy

Every task, the `Trigger` and `AppToken` accept an optional `proxy` property. On `repositories.Clone`, only `githubApp.proxy` exists and it covers the installation token request, not the Git operations. It is active when `proxy.address` is set, and `proxy.type` must then be `HTTP` (or `SOCKS`): the default `DIRECT` with an address is rejected. Set `proxy.username` and `proxy.password` (as secrets) for Basic proxy authentication; SOCKS proxies do not support credentials.

## Tasks

`actions.RunWorkflow` dispatches a GitHub Actions workflow by name or ID — use it to trigger CI pipelines or automation jobs from a Kestra flow and optionally pass inputs. `issues.Create` and `issues.Comment` automate issue management; `pulls.Create` opens a pull request programmatically after a branch push.

Beyond dispatching, `actions.RunWorkflow` can wait for the run to finish (`wait: true`) and returns its `runId`, `htmlUrl`, `status` and `conclusion`. `actions.GetRun` and `actions.ListRuns` read runs back, including jobs, and the polling trigger `actions.Trigger` starts a flow when workflow runs complete.

For data retrieval and reporting, the `Search` tasks under `code`, `commits`, `issues`, `pulls`, `repositories`, `users`, and `topics` query the GitHub search API and return results as Kestra outputs for downstream processing. `repositories.DownloadArchive` downloads a zip or gzip-compressed tar archive for a commit, branch, or tag into Kestra internal storage. It works without a token for public repositories, under GitHub's anonymous rate limit.

`repositories.Clone` clones a repository into the working directory with the behavior of `io.kestra.plugin.git.Clone`. `url` is required. Authenticate with `githubApp` (the `githubApp.privateKey` is a secret, store it with `{{ secret('GITHUB_APP_PRIVATE_KEY') }}`), with `username` and `password` (PAT), or with an SSH `privateKey`.

`cli.CLI` runs `gh` (GitHub CLI) commands in a task runner, Docker by default, for features that have no dedicated task, such as `gh api`, `gh release`, `gh run` or `gh` extensions. The default image is `ghcr.io/kestra-io/ghcli`, published by Kestra. Set `containerImage` to use another one: it receives your token, so choose a source you trust. The default image is Alpine-based and has no `bash`, so `gh` extensions written as bash scripts, such as `gh-secure`, need `apk add --no-cache bash` in `beforeCommands`. Use `outputFiles` to keep a result, for example `gh api repos/kestra-io/kestra/releases > releases.json`.