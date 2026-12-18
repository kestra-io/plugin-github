# How to use the GitHub plugin

Use the GitHub REST API from Kestra flows to automate issues, pull requests, Actions workflows, and search. To clone a repository, including as a GitHub App, use `io.kestra.plugin.github.repositories.Clone`; `plugin-git` handles other git protocol operations like push.

## Authentication

Set `oauthToken` to a GitHub Personal Access Token (PAT) or a GitHub App installation token. Fine-grained PATs are preferred — scope them to the minimum repositories and permissions needed. Store the token in a [secret](https://kestra.io/docs/concepts/secret) and reference it with `{{ secret('GITHUB_TOKEN') }}`.

`repositories.Clone` takes its own `githubApp` object (`clientId`, `installationId` or `organization`, `privateKey`, `endpoint`) and issues a fresh installation token on each run, or `username` and `password` (PAT) like `io.kestra.plugin.git.Clone`. `githubApp` cannot be combined with `username`, `password`, `privateKey` or `cloneSubmodules: true`.

## Proxy

Every task, the `Trigger` and `AppToken` accept an optional `proxy` property. On `repositories.Clone`, only `githubApp.proxy` exists and it covers the installation token request, not the Git operations. It is active when `proxy.address` is set, and `proxy.type` must then be `HTTP` (or `SOCKS`): the default `DIRECT` with an address is rejected. Set `proxy.username` and `proxy.password` (as secrets) for Basic proxy authentication; SOCKS proxies do not support credentials.

## Tasks

`actions.RunWorkflow` dispatches a GitHub Actions workflow by name or ID — use it to trigger CI pipelines or automation jobs from a Kestra flow and optionally pass inputs. `issues.Create` and `issues.Comment` automate issue management; `pulls.Create` opens a pull request programmatically after a branch push.

Beyond dispatching, `actions.RunWorkflow` can wait for the run to finish (`wait: true`) and returns its `runId`, `htmlUrl`, `status` and `conclusion`. `actions.GetRun` and `actions.ListRuns` read runs back, including jobs, and the polling trigger `actions.Trigger` starts a flow when workflow runs complete.

For data retrieval and reporting, the `Search` tasks under `code`, `commits`, `issues`, `pulls`, `repositories`, `users`, and `topics` query the GitHub search API and return results as Kestra outputs for downstream processing. `repositories.DownloadArchive` downloads a zip or gzip-compressed tar archive for a commit, branch, or tag into Kestra internal storage. It works without a token for public repositories, under GitHub's anonymous rate limit.

`repositories.Clone` clones a repository into the working directory with the behavior of `io.kestra.plugin.git.Clone`. `url` is required. Authenticate with `githubApp` (the `githubApp.privateKey` is a secret, store it with `{{ secret('GITHUB_APP_PRIVATE_KEY') }}`), with `username` and `password` (PAT), or with an SSH `privateKey`.
