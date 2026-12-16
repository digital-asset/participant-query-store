# Release process

## How to create a snapshot release

Snapshot versions are continuously published by the CI, after each merge to `main` or release branches (e.g. `release-line-3.5`).

## How to create a stable release

Stable releases must be triggered exclusively from the release branches (e.g. `release-line-3.5`).

In preparation for the release, open a PR to update the Canton and daml versions to their latest stable versions,
in the [build configuration](mill-build/src/millbuild/package.scala), and the [matrix compatibility tests](modules/compatibility/parameters.csv).

Once the PR is merged into the release branch, wait for the `build-ship` workflow to run successfully.

To trigger the stable release, create a Github release from the Github UI:
- Go to https://github.com/digital-asset/participant-query-store/releases
- Click on `Draft a new release`
- Open the `Select tag` drop-down
    - Click on `Create a new tag`
    - Type the tag of the form `v3.5.1`, where `3.5` is the target release line and `1` is the next available increment.
- Open the `Target` drop-down and select the corresponding release branch. To release `v3.5.1` you should select `release-line-3.5`.
- As release title, use the tag version: `v3.5.1`
- Click on `Generate release notes`. Verify that the previous tag is correct. You should see something like:
```
**Full Changelog**: https://github.com/digital-asset/participant-query-store/compare/v3.5.0...v3.5.1
```
- For a backport release, uncheck the `Set as the latest release` box
- Submit the release by clicking on `Publish release`

Github creates the version tag on the release branch.
It triggers the `tagged-release` workflow, on that branch, which will publish the PQS Docker image and dpm component. 

## How to create a release branch

Before updating the base version of the main branch, create a release branch for the current base version.

Create the release branch from main and push it.
```
git fetch origin
git checkout -b release-line-3.5 origin/main
git push origin -u HEAD
```

Create the `backport-X.Y` label for it, see [How to backport a change](#how-to-backport-a-change).

Check every base version passed as argument to `_gen_build_version`, the component tag in [Makefile](Makefile),
the `daml` and `canton` version in [mill-build/src/deps/package.scala](mill-build/src/millbuild/package.scala).
They should match the base version of the release.
If that's not the case, update them as described below.

## How to backport a change

To backport a PR to a release line, add the label `backport-X.Y` (for example `backport-3.8`) to the PR
against `main` before merging it. After the merge, the [backport](.github/workflows/backport.yml) workflow
cherry-picks the squashed commit onto `release-line-X.Y` and opens a PR titled `[X.Y] <original title>`,
with the original author as reviewer and `no-release-note` copied if the original had it. Several
`backport-X.Y` labels give one PR each. CI on a backport PR starts only after someone with write access clicks
"Approve workflows to run" on it, because the PR is opened with `GITHUB_TOKEN`.

If the cherry-pick conflicts, the workflow pushes nothing and comments on the original PR with the
conflicting files and the commands to backport by hand. Other failures are also reported in a comment, except
an invalid PR number or version in a manual run. To retry, or to backport a PR that was merged without the
label or came from a fork, run the workflow manually (Actions > Backport > Run workflow) with the PR number
and the version.

The repository setting "Allow GitHub Actions to create and approve pull requests" must be enabled.

Known limitations:
- Conflicts are never resolved automatically. PRs that change `UNRELEASED.md` usually conflict, because the
  file differs between release lines.
- Only labels present when the PR is merged are read. Use the manual run for later ones.
- PRs from forks are not backported automatically, because the `pull_request` event gives them a read-only
  token. The run fails without a comment.
- Only squash merges are supported.
- Backports that change `.github/workflows/` fail, because `GITHUB_TOKEN` can't modify workflows.
- The copied `no-release-note` label doesn't trigger `check-unreleased`. If that check fails on the backport
  PR, remove the label and add it again.
- Not supported yet: draft PRs with the conflict committed, auto-merge and AI conflict resolution. The
  [korthout/backport-action](https://github.com/korthout/backport-action) offers the first two. It was not
  used here to avoid a third-party action holding a write token and because the first version only needs
  cherry-pick, fail and comment.

## How to update the base version

Soon after creating a release branch, you should increment the base version of the main branch.

For example, to update the base version from 3.6 to 3.7, create a PR with the following changes:
- update the BASE_VERSION in [_gen_build_version](.scaffold/bin),
[docker/images/pqs/Makefile](docker/images/pqs/Makefile),

```diff
-BASE_VERSION=3.6
+BASE_VERSION=3.7
```
- update the dpm component tag in [Makefile](Makefile)
```diff
-    --extra-tags 3.6 \
+    --extra-tags 3.7 \
```
- update the `damlc` and `canton` versions in [mill-build/src/deps/package.scala](mill-build/src/millbuild/package.scala)
```diff
-    val damlc = "3.6.0-snapshot.20260501.14683.0.v4cff1caf"
+    val damlc = "3.7.0-snapshot.20261020.14344.0.vac465d36"

-    val canton = "3.6.0-snapshot.20260501.14683.0.v4cff1caf"
+    val canton = "3.7.0-snapshot.20261020.14344.0.vac465d36"
```
- update the `PQS_DAMLSDKVERSION` and `PQS_CANTONVERSION` versions in the [matrix compatibility tests](modules/compatibility/parameters.csv)
- register the new release branch in [.github/workflows/blackduck.yaml](.github/workflows/blackduck.yaml)
```diff
- echo 'branches=["main", "release-line-3.5", "release-line-3.6"]' >> "$GITHUB_OUTPUT"
+ echo 'branches=["main", "release-line-3.6", "release-line-3.7"]' >> "$GITHUB_OUTPUT"
```
