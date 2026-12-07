'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  selectPrCheckRunToRerun,
  syncPrCheckRun,
} = require('./sync_pr_check.js');

const SHA = '91002141dd05da648e6bba2d7f1b78b3907c08b1';
const OTHER_SHA = '298d8f0840f84577e422dd907a3857a10ce7b568';

function makeRun(overrides = {}) {
  return {
    id: 1001,
    event: 'pull_request_target',
    head_sha: SHA,
    path: '.github/workflows/civilist-pr-quorum.yml',
    status: 'completed',
    conclusion: 'failure',
    created_at: '2026-12-06T09:43:25Z',
    pull_requests: [{ number: 38 }],
    ...overrides,
  };
}

function makeCore() {
  const logs = { info: [], warning: [] };
  return {
    logs,
    info(msg) { logs.info.push(msg); },
    warning(msg) { logs.warning.push(msg); },
  };
}

test('selectPrCheckRunToRerun selects latest failed pull_request_target run for exact SHA', () => {
  const runs = [
    makeRun({ id: 1001, created_at: '2026-12-06T09:00:00Z', conclusion: 'failure' }),
    makeRun({ id: 1005, created_at: '2026-12-06T09:43:25Z', conclusion: 'failure' }),
    makeRun({ id: 1009, event: 'workflow_dispatch', head_sha: SHA, conclusion: 'failure' }),
    makeRun({ id: 1010, head_sha: OTHER_SHA, conclusion: 'failure' }),
    makeRun({ id: 1011, pull_requests: [{ number: 99 }], conclusion: 'failure' }),
  ];

  const decision = selectPrCheckRunToRerun(runs, { prNumber: 38, headSha: SHA });
  assert.deepEqual(decision, { action: 'rerun', reason: 'failure', runId: 1005 });
});

test('selectPrCheckRunToRerun requires exact headBranch + headRepoFullName when pull_requests is empty and prefers explicit PR matches', () => {
  // Unbound empty-pull_requests run or same-SHA run from another fork/branch MUST be rejected.
  const unboundForkRuns = [
    makeRun({ id: 2000, pull_requests: [], conclusion: 'cancelled' }),
  ];
  assert.deepEqual(
    selectPrCheckRunToRerun(unboundForkRuns, { prNumber: 38, headSha: SHA }),
    { action: 'skip', reason: 'no_matching_run' }
  );

  const wrongForkRuns = [
    makeRun({
      id: 2001,
      pull_requests: [],
      head_branch: 'other-pr-branch',
      head_repository: { full_name: 'other-fork/giza-kmp' },
      conclusion: 'cancelled',
    }),
  ];
  assert.deepEqual(
    selectPrCheckRunToRerun(wrongForkRuns, {
      prNumber: 38,
      headSha: SHA,
      headBranch: 'fix/target-pr',
      headRepoFullName: 'alice-fork/giza-kmp',
    }),
    { action: 'skip', reason: 'no_matching_run' }
  );

  const boundForkRuns = [
    makeRun({
      id: 2004,
      pull_requests: [],
      head_branch: 'fix/target-pr',
      head_repository: { full_name: 'Alice-Fork/giza-kmp' },
      conclusion: 'cancelled',
    }),
  ];
  assert.deepEqual(
    selectPrCheckRunToRerun(boundForkRuns, {
      prNumber: 38,
      headSha: SHA,
      headBranch: 'fix/target-pr',
      headRepoFullName: 'alice-fork/giza-kmp',
    }),
    { action: 'rerun', reason: 'cancelled', runId: 2004 }
  );

  const mixedRuns = [
    makeRun({
      id: 2002,
      created_at: '2026-12-06T09:50:00Z',
      pull_requests: [],
      head_branch: 'fix/target-pr',
      head_repository: { full_name: 'alice-fork/giza-kmp' },
      conclusion: 'failure',
    }),
    makeRun({ id: 2003, created_at: '2026-12-06T09:40:00Z', pull_requests: [{ number: 38 }], conclusion: 'failure' }),
  ];
  assert.deepEqual(
    selectPrCheckRunToRerun(mixedRuns, {
      prNumber: 38,
      headSha: SHA,
      headBranch: 'fix/target-pr',
      headRepoFullName: 'alice-fork/giza-kmp',
    }),
    { action: 'rerun', reason: 'failure', runId: 2003 }
  );
});

test('selectPrCheckRunToRerun skips when latest run already succeeded or any run is active', () => {
  const succeeded = selectPrCheckRunToRerun(
    [
      makeRun({ id: 1001, created_at: '2026-12-06T09:00:00Z', conclusion: 'failure' }),
      makeRun({ id: 1002, created_at: '2026-12-06T09:10:00Z', conclusion: 'success' }),
    ],
    { prNumber: 38, headSha: SHA }
  );
  assert.deepEqual(succeeded, { action: 'skip', reason: 'already_succeeded', runId: 1002 });

  const inProgress = selectPrCheckRunToRerun(
    [
      makeRun({ id: 1001, status: 'completed', conclusion: 'failure' }),
      makeRun({ id: 1003, status: 'in_progress', conclusion: null }),
    ],
    { prNumber: 38, headSha: SHA }
  );
  assert.deepEqual(inProgress, { action: 'skip', reason: 'already_in_progress', runId: 1003 });
});

test('selectPrCheckRunToRerun ignores unrelated workflows and non-rerunnable conclusions', () => {
  const wrongPath = selectPrCheckRunToRerun(
    [makeRun({ id: 3001, path: '.github/workflows/other.yml', conclusion: 'failure' })],
    { prNumber: 38, headSha: SHA }
  );
  assert.deepEqual(wrongPath, { action: 'skip', reason: 'no_matching_run' });

  const skipped = selectPrCheckRunToRerun(
    [makeRun({ id: 3002, conclusion: 'skipped' })],
    { prNumber: 38, headSha: SHA }
  );
  assert.deepEqual(skipped, {
    action: 'skip',
    reason: 'not_rerunnable',
    runId: 3002,
    conclusion: 'skipped',
  });
});

test('syncPrCheckRun enforces live PR TOCTOU guard before listing or rerunning', async () => {
  const core = makeCore();
  let listed = false;
  let rerunCalls = 0;

  const github = {
    rest: {
      pulls: {
        async get() {
          return {
            data: { state: 'open', base: { ref: 'giza' }, head: { sha: OTHER_SHA } },
          };
        },
      },
      actions: {
        async listWorkflowRuns() {
          listed = true;
          return { data: { workflow_runs: [] } };
        },
        async reRunWorkflowFailedJobs() {
          rerunCalls += 1;
        },
      },
    },
  };

  const result = await syncPrCheckRun({
    github,
    core,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    defaultBranch: 'giza',
    prNumber: 38,
    headSha: SHA,
  });

  assert.deepEqual(result, { action: 'skip', reason: 'pr_changed' });
  assert.equal(listed, false);
  assert.equal(rerunCalls, 0);
});

test('syncPrCheckRun reruns failed pull_request_target run and degrades gracefully on 409 conflict', async () => {
  const core = makeCore();
  const rerunIds = [];

  const githubOk = {
    rest: {
      pulls: {
        async get() {
          return { data: { state: 'open', base: { ref: 'giza' }, head: { sha: SHA } } };
        },
      },
      actions: {
        async listWorkflowRuns(params) {
          assert.equal(params.event, 'pull_request_target');
          assert.equal(params.head_sha, SHA);
          return { data: { workflow_runs: [makeRun({ id: 47634624524 })] } };
        },
        async reRunWorkflowFailedJobs(params) {
          rerunIds.push(params.run_id);
        },
      },
    },
  };

  const okResult = await syncPrCheckRun({
    github: githubOk,
    core,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    defaultBranch: 'giza',
    prNumber: 38,
    headSha: SHA,
  });
  assert.deepEqual(okResult, { action: 'rerun', reason: 'failure', runId: 47634624524 });
  assert.deepEqual(rerunIds, [47634624524]);

  const githubConflict = {
    rest: {
      pulls: githubOk.rest.pulls,
      actions: {
        listWorkflowRuns: githubOk.rest.actions.listWorkflowRuns,
        async reRunWorkflowFailedJobs() {
          const err = new Error('This workflow run is already running');
          err.status = 409;
          throw err;
        },
      },
    },
  };

  const warnResult = await syncPrCheckRun({
    github: githubConflict,
    core,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    defaultBranch: 'giza',
    prNumber: 38,
    headSha: SHA,
  });
  assert.deepEqual(warnResult, {
    action: 'warn',
    reason: 'rerun_api_error',
    runId: 47634624524,
    status: 409,
  });
  assert.equal(core.logs.warning.length, 1);

  // Non-409 errors (e.g. 403 permission regression or 500 server error) MUST propagate instead of being swallowed.
  for (const fatalStatus of [403, 500]) {
    const githubFatal = {
      rest: {
        pulls: githubOk.rest.pulls,
        actions: {
          listWorkflowRuns: githubOk.rest.actions.listWorkflowRuns,
          async reRunWorkflowFailedJobs() {
            const err = new Error(`HTTP ${fatalStatus}`);
            err.status = fatalStatus;
            throw err;
          },
        },
      },
    };
    await assert.rejects(
      () =>
        syncPrCheckRun({
          github: githubFatal,
          core,
          owner: 'civil-ist',
          repo: 'giza-kmp',
          defaultBranch: 'giza',
          prNumber: 38,
          headSha: SHA,
        }),
      new RegExp(`HTTP ${fatalStatus}`)
    );
  }
});

test('syncPrCheckRun uses reRunWorkflow for cancelled runs', async () => {
  const core = makeCore();
  const fullRerunIds = [];
  let failedOnlyCalls = 0;

  const github = {
    rest: {
      pulls: {
        async get() {
          return { data: { state: 'open', base: { ref: 'giza' }, head: { sha: SHA } } };
        },
      },
      actions: {
        async listWorkflowRuns(params) {
          assert.equal(params.per_page, 100);
          return { data: { workflow_runs: [makeRun({ id: 55555, conclusion: 'cancelled' })] } };
        },
        async reRunWorkflow(params) {
          fullRerunIds.push(params.run_id);
        },
        async reRunWorkflowFailedJobs() {
          failedOnlyCalls += 1;
        },
      },
    },
  };

  const result = await syncPrCheckRun({
    github,
    core,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    defaultBranch: 'giza',
    prNumber: 38,
    headSha: SHA,
  });
  assert.deepEqual(result, { action: 'rerun', reason: 'cancelled', runId: 55555 });
  assert.deepEqual(fullRerunIds, [55555]);
  assert.equal(failedOnlyCalls, 0);
});

test('syncPrCheckRun paginates listWorkflowRuns across 100-run pages to find matching PR run', async () => {
  const core = makeCore();
  const requestedPages = [];
  const rerunIds = [];

  const page1 = Array.from({ length: 100 }, (_, idx) =>
    makeRun({
      id: 10_000 + idx,
      pull_requests: [{ number: 999 }],
    })
  );
  const page2 = [
    makeRun({
      id: 77777,
      pull_requests: [{ number: 46 }],
      conclusion: 'failure',
    }),
  ];

  const github = {
    rest: {
      pulls: {
        async get() {
          return { data: { state: 'open', base: { ref: 'giza' }, head: { sha: SHA } } };
        },
      },
      actions: {
        async listWorkflowRuns(params) {
          requestedPages.push(params.page);
          return {
            data: {
              workflow_runs: params.page === 1 ? page1 : page2,
            },
          };
        },
        async reRunWorkflowFailedJobs(params) {
          rerunIds.push(params.run_id);
        },
      },
    },
  };

  const result = await syncPrCheckRun({
    github,
    core,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    defaultBranch: 'giza',
    prNumber: 46,
    headSha: SHA,
  });

  assert.deepEqual(requestedPages, [1, 2]);
  assert.deepEqual(result, { action: 'rerun', reason: 'failure', runId: 77777 });
  assert.deepEqual(rerunIds, [77777]);
});
