'use strict';

/**
 * Post-approval PR CheckRun synchronization helper for `civilist-pr-quorum.yml`.
 *
 * Why this exists:
 * - On PR open/push, `pull_request_target` attaches the `verify-quorum` CheckRun to the PR's
 *   `headSha` and fails until 3-of-3 FROST approval is published.
 * - When `workflow_dispatch` or `issue_comment` later verifies FROST quorum and posts the formal
 *   APPROVE review, GitHub attaches those runs to the default branch HEAD rather than the PR's
 *   `headSha`, leaving the PR list showing a stale red `0/1` check.
 * - After verifying live PR state/base/head (TOCTOU guard), this helper locates the latest
 *   failed/cancelled/timed-out `pull_request_target` run for that exact `headSha` and requests
 *   a rerun (`reRunWorkflowFailedJobs` for failed runs, `reRunWorkflow` for cancelled/timed-out
 *   runs) so the PR's own `verify-quorum` check turns green automatically.
 */

const WORKFLOW_FILE = 'civilist-pr-quorum.yml';
const WORKFLOW_PATH = `.github/workflows/${WORKFLOW_FILE}`;
const RERUNNABLE_CONCLUSIONS = new Set(['failure', 'cancelled', 'timed_out']);
const TRANSIENT_RERUN_CONFLICT_STATUSES = new Set([409]);
const WORKFLOW_RUNS_PAGE_SIZE = 100;
const MAX_WORKFLOW_RUN_PAGES = 5;
const HEX_40_RE = /^[0-9a-f]{40}$/;

function normalizeHeadSha(raw) {
  const sha = String(raw || '').trim().toLowerCase();
  if (!HEX_40_RE.test(sha)) {
    throw new Error(`Invalid 40-char hex head_sha: ${sha}`);
  }
  return sha;
}

function parsePrNumber(raw) {
  const num = Number(String(raw || '').trim());
  if (!Number.isSafeInteger(num) || num <= 0) {
    throw new Error(`Invalid pull request number: ${raw}`);
  }
  return num;
}

function matchesPullRequestRun(
  run,
  { prNumber, headSha, headBranch = null, headRepoFullName = null, workflowPath = WORKFLOW_PATH }
) {
  if (!run || typeof run !== 'object') return false;
  if (!Number.isSafeInteger(run.id) || run.id <= 0) return false;
  if (run.event !== 'pull_request_target') return false;
  if (String(run.head_sha || '').trim().toLowerCase() !== headSha) return false;
  if (typeof run.path === 'string' && run.path.trim() && run.path.trim() !== workflowPath) {
    return false;
  }
  if (Array.isArray(run.pull_requests) && run.pull_requests.length > 0) {
    return run.pull_requests.some((pr) => pr && Number(pr.number) === prNumber);
  }
  // When GitHub omits `pull_requests` (e.g. fork PRs), require explicit head branch AND head
  // repository full_name match against the verified live PR so a same-SHA run belonging to
  // another PR/branch/fork can never be selected.
  const expectedBranch = typeof headBranch === 'string' ? headBranch.trim() : '';
  const expectedRepo =
    typeof headRepoFullName === 'string' ? headRepoFullName.trim().toLowerCase() : '';
  if (!expectedBranch || !expectedRepo) {
    return false;
  }
  const runBranch = typeof run.head_branch === 'string' ? run.head_branch.trim() : '';
  const runRepo =
    run.head_repository && typeof run.head_repository.full_name === 'string'
      ? run.head_repository.full_name.trim().toLowerCase()
      : '';
  return runBranch === expectedBranch && runRepo === expectedRepo;
}

function compareRunsNewestFirst(a, b) {
  const ta = Date.parse(a.created_at || '') || 0;
  const tb = Date.parse(b.created_at || '') || 0;
  if (tb !== ta) return tb - ta;
  return (Number(b.id) || 0) - (Number(a.id) || 0);
}

function explicitlyMatchesPr(run, prNumber) {
  return (
    Array.isArray(run.pull_requests) &&
    run.pull_requests.some((pr) => pr && Number(pr.number) === prNumber)
  );
}

/**
 * Pure decision function selecting whether a `pull_request_target` run for `(prNumber, headSha)`
 * should be re-run to refresh the PR's CheckRun status.
 */
function selectPrCheckRunToRerun(
  runs,
  { prNumber, headSha, headBranch = null, headRepoFullName = null, workflowPath = WORKFLOW_PATH }
) {
  const normSha = normalizeHeadSha(headSha);
  const normPr = parsePrNumber(prNumber);
  const matching = (Array.isArray(runs) ? runs : []).filter((r) =>
    matchesPullRequestRun(r, {
      prNumber: normPr,
      headSha: normSha,
      headBranch,
      headRepoFullName,
      workflowPath,
    })
  );

  if (matching.length === 0) {
    return { action: 'skip', reason: 'no_matching_run' };
  }

  // Prefer runs that explicitly reference prNumber over fork/closed-PR runs with empty pull_requests.
  const explicitMatches = matching.filter((r) => explicitlyMatchesPr(r, normPr));
  const candidates = explicitMatches.length > 0 ? explicitMatches : matching;

  const active = candidates.find((r) => r.status !== 'completed');
  if (active) {
    return { action: 'skip', reason: 'already_in_progress', runId: active.id };
  }

  const sorted = [...candidates].sort(compareRunsNewestFirst);
  const latest = sorted[0];

  if (latest.conclusion === 'success') {
    return { action: 'skip', reason: 'already_succeeded', runId: latest.id };
  }
  if (RERUNNABLE_CONCLUSIONS.has(latest.conclusion)) {
    return { action: 'rerun', reason: latest.conclusion, runId: latest.id };
  }
  return {
    action: 'skip',
    reason: 'not_rerunnable',
    runId: latest.id,
    conclusion: latest.conclusion || null,
  };
}

/**
 * Re-verifies live PR eligibility and triggers `reRunWorkflowFailedJobs` for the latest failed
 * `pull_request_target` run on `headSha`. Non-fatal on transient rerun API errors (403/409).
 */
async function syncPrCheckRun({
  github,
  core,
  owner,
  repo,
  defaultBranch,
  prNumber,
  headSha,
  workflowFile = WORKFLOW_FILE,
}) {
  const normPr = parsePrNumber(prNumber);
  const normSha = normalizeHeadSha(headSha);
  const workflowPath = `.github/workflows/${workflowFile}`;

  // Live TOCTOU guard: only refresh check runs if the PR is still open on the same base and head.
  const { data: livePr } = await github.rest.pulls.get({
    owner,
    repo,
    pull_number: normPr,
  });
  if (
    !livePr ||
    livePr.state !== 'open' ||
    !livePr.base ||
    livePr.base.ref !== defaultBranch ||
    !livePr.head ||
    String(livePr.head.sha || '').toLowerCase() !== normSha
  ) {
    core.info(
      `Skipping PR check sync for ${owner}/${repo}#${normPr}@${normSha}: ` +
        `live PR changed (state=${livePr && livePr.state}, base=${livePr && livePr.base && livePr.base.ref}, ` +
        `head=${livePr && livePr.head && livePr.head.sha})`
    );
    return { action: 'skip', reason: 'pr_changed' };
  }

  const headBranch = typeof livePr.head.ref === 'string' ? livePr.head.ref.trim() : null;
  const headRepoFullName =
    livePr.head.repo && typeof livePr.head.repo.full_name === 'string'
      ? livePr.head.repo.full_name.trim()
      : null;

  const allWorkflowRuns = [];
  for (let page = 1; page <= MAX_WORKFLOW_RUN_PAGES; page += 1) {
    const { data } = await github.rest.actions.listWorkflowRuns({
      owner,
      repo,
      workflow_id: workflowFile,
      event: 'pull_request_target',
      head_sha: normSha,
      per_page: WORKFLOW_RUNS_PAGE_SIZE,
      page,
    });
    const pageRuns = data && Array.isArray(data.workflow_runs) ? data.workflow_runs : [];
    allWorkflowRuns.push(...pageRuns);
    if (pageRuns.length < WORKFLOW_RUNS_PAGE_SIZE) {
      break;
    }
  }

  const decision = selectPrCheckRunToRerun(allWorkflowRuns, {
    prNumber: normPr,
    headSha: normSha,
    headBranch,
    headRepoFullName,
    workflowPath,
  });

  if (decision.action !== 'rerun') {
    core.info(
      `No pull_request_target rerun needed for ${owner}/${repo}#${normPr}@${normSha} ` +
        `(reason=${decision.reason}${decision.runId ? `, run_id=${decision.runId}` : ''})`
    );
    return decision;
  }

  const useFailedJobsOnly = decision.reason === 'failure';
  try {
    if (useFailedJobsOnly) {
      await github.rest.actions.reRunWorkflowFailedJobs({
        owner,
        repo,
        run_id: decision.runId,
      });
    } else {
      await github.rest.actions.reRunWorkflow({
        owner,
        repo,
        run_id: decision.runId,
      });
    }
    core.info(
      `Triggered pull_request_target rerun (run_id=${decision.runId}, previous=${decision.reason}, ` +
        `method=${useFailedJobsOnly ? 'reRunWorkflowFailedJobs' : 'reRunWorkflow'}) ` +
        `to sync verify-quorum CheckRun for ${owner}/${repo}#${normPr}@${normSha}`
    );
    return decision;
  } catch (err) {
    const status = Number(err && (err.status || (err.response && err.response.status))) || null;
    if (status !== null && TRANSIENT_RERUN_CONFLICT_STATUSES.has(status)) {
      core.warning(
        `Could not rerun pull_request_target run ${decision.runId} for ${owner}/${repo}#${normPr}@${normSha} ` +
          `(status=${status}): ${err && err.message ? err.message : String(err)}`
      );
      return { action: 'warn', reason: 'rerun_api_error', runId: decision.runId, status };
    }
    throw err;
  }
}

module.exports = {
  WORKFLOW_FILE,
  WORKFLOW_PATH,
  RERUNNABLE_CONCLUSIONS,
  normalizeHeadSha,
  parsePrNumber,
  matchesPullRequestRun,
  selectPrCheckRunToRerun,
  syncPrCheckRun,
};
