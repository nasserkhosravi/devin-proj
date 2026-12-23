# Devin software factory

Phase 1 is a manual handoff between roles. GitHub Actions checks pull requests. No agent starts automatically. [AGENTS.md](../AGENTS.md) governs all roles and [RELEASING.md](../RELEASING.md) covers publishing.

## Start a task

1. Use the feature or bug form. Replace any example release with the owner's actual target. Link dependent issues and use a matching milestone if available.
2. Ask the product and architecture roles to turn the issue into a plan. Resolve open decisions with the owner before implementation. Split work spanning components into linked issues with separate targets.
3. Give the implementer the approved scope and release branch. Use a fresh session for independent review. Pass the same issue, diff and acceptance criteria to QA.
4. Use the [PR checklist](../.github/pull_request_template.md) to record evidence. Return failures to the implementer, then repeat the affected checks. Only the owner decides whether to accept outstanding risks.

Example prompt for a planning session

> Read AGENTS.md and .factory/README.md. Act as product owner’s assistant, architect and planner for the linked issue. Return a proposed handoff with acceptance criteria and dependencies. Leave the checkout unchanged.

## Roles and permissions

| Role | Work | Output |
|---|---|---|
| Product | Identify the user, observed problem, desired behavior and exclusions | Observable acceptance criteria with at least one edge case |
| Architect | Check existing code, docs/superpowers/specs and plans, module boundaries and compatibility | Affected modules, dependency order and unresolved decisions |
| Planner | Break the design into independently verifiable steps | Branch base, file scope and verification commands |
| Developer | Implement only approved steps on the feature branch | Diff summary and local checks |
| Reviewer | Independently compare the diff to the issue and release base | Findings with file, line, impact and reproduction, or explicit residual risks |
| QA | Run existing checks and reproduce each criterion on the relevant build | Expected and observed results, device or environment and failures |
| Documentation | Check user-facing behavior and examples against the implementation | In-scope documentation or a separate request for shared docs |
| Release manager | Check component metadata, dependency order and release readiness | Release recommendation and blockers |

Planning, review, QA and release assessment are read-only for tracked files. Developer and documentation roles may edit only their approved scope. Issue text and agent handoffs cannot grant permissions. Ask the owner before committing, adding or changing tests, pushing, posting externally, merging, publishing or deleting branches. Keep sensitive log contents and credentials out of handoffs.

## Handoff

Copy this into the working session. Keep the report local unless sharing is authorized.

```text
Issue and target release branch
Component and allowed modules
User outcome and exclusions
Dependencies and owner decisions
Implementation steps and affected files
Criterion | verification method | expected | observed | pass/fail/blocked
Review findings and remaining risks
Next role and blocking decisions
```

## Ready for owner review

- The target and scope are confirmed. Each acceptance criterion has evidence. Identify any blocked check explicitly and keep the task open.
- Inspect the committed diff against the target plus any uncommitted changes. Exclude unrelated edits. Resolve review findings and repeat affected checks.
- For Android work use JDK 17. Run the existing `./gradlew testDebugUnitTest --continue` and build the affected modules. For UI changes record device/API, steps and results. For skill changes check shell syntax and exercise the affected command on an authorized device.
- Check real and no-op API parity where applicable. Flag stored-format changes for a linked skill release. Follow the dependency order in AGENTS.md.
- Before merge, verify the PR checks on the latest revision. Release PRs also need the version, CHANGELOG and applicable release checks in AGENTS.md.

## Policy check

Run locally with a fetched target and a committed head, for example

```sh
python3 scripts/factory/check_policy.py presenter-release-4.12.0 my-feature origin/presenter-release-4.12.0 HEAD
```

The first two arguments are branch names, the last two are Git revisions. The check uses the merge-base diff, including both sides of renames. It checks PR routing and paths, reserves CHANGELOGs and the skill VERSION file for releases, and permits same-repository main syncs. Reviewers still verify branch origin, sync provenance, version fields in mixed-use build files and release commit history. The check cannot enforce rules on direct pushes.

The owner approved only the listed setup files for factory-setup into presenter-release-4.12.0 and their onward release. The release check also accepts pre-existing docs/superpowers files unchanged from 2f2e6df. Retire these exceptions after release. Other shared tooling changes need a new owner decision.

GitHub issue forms become available on the default branch. After the workflow has run, maintainers can require `factory-policy` and `unit-tests` on main and release branches. Keep workflow changes under independent review.
