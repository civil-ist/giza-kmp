'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const {
  MAX_COMMENT_BODY_CHARS,
  MAX_RAW_COMMENT_PAGES,
  MAX_REVIEW_PAGES,
  MAX_TRUSTED_COMMENTS,
  collectTrustedPrComments,
  findBotReviewTrailComment,
  hasBotApprovedCommit,
  isCommentForPullRequest,
  isExpectedBotAuthor,
  parsePositiveCommentId,
} = require('./collect_pr_comments');

function makeGraphqlMock(pagesNewestFirst) {
  let calls = 0;
  return {
    get calls() {
      return calls;
    },
    async graphql(_query, variables) {
      calls += 1;
      const pageIndex = variables.before === null ? 0 : Number(variables.before.replace('cursor-', ''));
      const nodes = pagesNewestFirst[pageIndex] || [];
      const hasPreviousPage = pageIndex + 1 < pagesNewestFirst.length;
      return {
        repository: {
          pullRequest: {
            comments: {
              pageInfo: {
                hasPreviousPage,
                startCursor: hasPreviousPage ? `cursor-${pageIndex + 1}` : null,
              },
              nodes,
            },
          },
        },
      };
    },
    rest: {
      issues: {
        async getComment() {
          throw new Error('Unexpected getComment call');
        },
      },
    },
  };
}

test('R9 - continues bounded pagination past 200 untrusted comments to recover older trusted attestation', async () => {
  // 4 raw pages (400 raw comments): newest 350 are untrusted NONE/CONTRIBUTOR,
  // while comment #42 on page 4 (index 3) is a trusted OWNER attestation.
  const untrustedPage = (startId) =>
    Array.from({ length: 100 }, (_, i) => ({
      databaseId: startId + i,
      authorAssociation: i % 2 === 0 ? 'NONE' : 'CONTRIBUTOR',
      body: `untrusted spam ${startId + i}`,
    }));

  const oldestPage = [
    ...Array.from({ length: 49 }, (_, i) => ({
      databaseId: 1 + i,
      authorAssociation: 'NONE',
      body: `older noise ${i}`,
    })),
    {
      databaseId: 42,
      authorAssociation: 'OWNER',
      body: '```civilist-pr-quorum\n{"kind":31980,"marker":"trusted-attestation"}\n```',
    },
    ...Array.from({ length: 50 }, (_, i) => ({
      databaseId: 50 + i,
      authorAssociation: 'NONE',
      body: `mid noise ${i}`,
    })),
  ];

  const github = makeGraphqlMock([
    untrustedPage(300),
    untrustedPage(200),
    untrustedPage(100),
    oldestPage,
  ]);

  const result = await collectTrustedPrComments({
    github,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
    eventName: 'pull_request_target',
  });

  assert.equal(result.rawPagesScanned, 4);
  assert.equal(github.calls, 4);
  assert.equal(result.comments.length, 1);
  assert.equal(result.comments[0].id, 42);
  assert.equal(result.comments[0].author_association, 'OWNER');
  assert.match(result.comments[0].body, /trusted-attestation/);
});

test('R9 - enforces raw-page ceiling and trusted-comment cap independently', async () => {
  // 25 raw pages of untrusted comments: must stop at MAX_RAW_COMMENT_PAGES (20).
  const spamPages = Array.from({ length: 25 }, (_, p) =>
    Array.from({ length: 100 }, (_, i) => ({
      databaseId: (25 - p) * 100 + i,
      authorAssociation: 'NONE',
      body: 'spam',
    }))
  );
  const spamGithub = makeGraphqlMock(spamPages);
  const spamResult = await collectTrustedPrComments({
    github: spamGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
  });
  assert.equal(spamResult.rawPagesScanned, MAX_RAW_COMMENT_PAGES);
  assert.equal(spamGithub.calls, MAX_RAW_COMMENT_PAGES);
  assert.equal(spamResult.comments.length, 0);

  // 3 pages of 100 trusted comments each: must stop once MAX_TRUSTED_COMMENTS (200)
  // are collected, scanning only 2 pages and keeping the 200 newest in oldest->newest order.
  const trustedPages = [
    Array.from({ length: 100 }, (_, i) => ({
      databaseId: 201 + i,
      authorAssociation: 'COLLABORATOR',
      body: `trusted-${201 + i}`,
    })),
    Array.from({ length: 100 }, (_, i) => ({
      databaseId: 101 + i,
      authorAssociation: 'MEMBER',
      body: `trusted-${101 + i}`,
    })),
    Array.from({ length: 100 }, (_, i) => ({
      databaseId: 1 + i,
      authorAssociation: 'OWNER',
      body: `trusted-${1 + i}`,
    })),
  ];
  const trustedGithub = makeGraphqlMock(trustedPages);
  const trustedResult = await collectTrustedPrComments({
    github: trustedGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
  });
  assert.equal(trustedResult.rawPagesScanned, 2);
  assert.equal(trustedResult.comments.length, MAX_TRUSTED_COMMENTS);
  assert.equal(trustedResult.comments[0].id, 101);
  assert.equal(trustedResult.comments[trustedResult.comments.length - 1].id, 300);
});

test('R9 - explicit workflow_dispatch comment_id bypasses comment flood and fails closed on untrusted or foreign comments', async () => {
  const validComment = {
    id: 987654321,
    issue_url: 'https://api.github.com/repos/civil-ist/giza-kmp/issues/37',
    author_association: 'OWNER',
    body: 'x'.repeat(MAX_COMMENT_BODY_CHARS + 500),
  };

  let graphqlCalled = false;
  const okGithub = {
    async graphql() {
      graphqlCalled = true;
      throw new Error('Should not paginate GraphQL when explicit comment_id is given');
    },
    rest: {
      issues: {
        async getComment({ comment_id }) {
          assert.equal(comment_id, 987654321);
          return { data: validComment };
        },
      },
    },
  };

  const okResult = await collectTrustedPrComments({
    github: okGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
    eventName: 'workflow_dispatch',
    explicitCommentId: ' 987654321 ',
  });
  assert.equal(graphqlCalled, false);
  assert.equal(okResult.explicitCommentUsed, true);
  assert.equal(okResult.rawPagesScanned, 0);
  assert.equal(okResult.comments.length, 1);
  assert.equal(okResult.comments[0].id, 987654321);
  assert.equal(okResult.comments[0].body.length, MAX_COMMENT_BODY_CHARS);

  // Untrusted comment author fails closed.
  const untrustedGithub = {
    rest: {
      issues: {
        async getComment() {
          return {
            data: {
              id: 111,
              issue_url: 'https://api.github.com/repos/civil-ist/giza-kmp/issues/37',
              author_association: 'FIRST_TIME_CONTRIBUTOR',
              body: 'forged',
            },
          };
        },
      },
    },
  };
  await assert.rejects(
    collectTrustedPrComments({
      github: untrustedGithub,
      owner: 'civil-ist',
      repo: 'giza-kmp',
      prNumber: 37,
      eventName: 'workflow_dispatch',
      explicitCommentId: '111',
    }),
    /not from a trusted maintainer/
  );

  // Comment belonging to a different PR or different repo fails closed.
  for (const foreignUrl of [
    'https://api.github.com/repos/civil-ist/giza-kmp/issues/38',
    'https://api.github.com/repos/evil/giza-kmp/issues/37',
    'https://api.github.com/repos/evil/civil-ist/giza-kmp/issues/37',
  ]) {
    const foreignGithub = {
      rest: {
        issues: {
          async getComment() {
            return {
              data: {
                id: 222,
                issue_url: foreignUrl,
                author_association: 'OWNER',
                body: 'cross-pr',
              },
            };
          },
        },
      },
    };
    await assert.rejects(
      collectTrustedPrComments({
        github: foreignGithub,
        owner: 'civil-ist',
        repo: 'giza-kmp',
        prNumber: 37,
        eventName: 'workflow_dispatch',
        explicitCommentId: '222',
      }),
      /does not belong to civil-ist\/giza-kmp#37/
    );
  }

  // Invalid comment_id formats fail closed.
  for (const bad of ['0', '-5', '12.3', 'abc', '0123', '99999999999999999999']) {
    assert.throws(() => parsePositiveCommentId(bad), /Invalid comment_id/);
  }
  assert.equal(isCommentForPullRequest('https://ghe.internal/api/v3/repos/Civil-ist/Giza-Kmp/issues/37', 'civil-ist', 'giza-kmp', 37), true);
  assert.equal(isCommentForPullRequest('not-a-url', 'civil-ist', 'giza-kmp', 37), false);
});

test('R9 - issue_comment pins live-verified triggering comment last (deduplicated) and drops revoked/deleted trigger', async () => {
  const baseGithub = makeGraphqlMock([
    [
      { databaseId: 500, authorAssociation: 'OWNER', body: 'edited-trigger' },
      { databaseId: 501, authorAssociation: 'MEMBER', body: 'newer-other' },
    ],
  ]);
  baseGithub.rest.issues.getComment = async ({ comment_id }) => ({
    data: {
      id: comment_id,
      issue_url: 'https://api.github.com/repos/civil-ist/giza-kmp/issues/37',
      author_association: 'OWNER',
      body: 'live-edited-trigger',
    },
  });

  const pinnedRes = await collectTrustedPrComments({
    github: baseGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
    eventName: 'issue_comment',
    triggeringCommentId: 500,
  });
  assert.deepEqual(
    pinnedRes.comments.map((c) => [c.id, c.body]),
    [
      [501, 'newer-other'],
      [500, 'live-edited-trigger'],
    ]
  );

  // Deleted triggering comment (404) falls back cleanly to pagination.
  const deletedGithub = makeGraphqlMock([
    [{ databaseId: 600, authorAssociation: 'OWNER', body: 'fallback-owner' }],
  ]);
  deletedGithub.rest.issues.getComment = async () => {
    const err = new Error('Not Found');
    err.status = 404;
    throw err;
  };
  const deletedRes = await collectTrustedPrComments({
    github: deletedGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
    eventName: 'issue_comment',
    triggeringCommentId: 599,
  });
  assert.deepEqual(deletedRes.comments.map((c) => c.id), [600]);

  // Triggering comment whose author was revoked to NONE is NOT pinned.
  const revokedGithub = makeGraphqlMock([
    [{ databaseId: 700, authorAssociation: 'OWNER', body: 'still-trusted' }],
  ]);
  revokedGithub.rest.issues.getComment = async ({ comment_id }) => ({
    data: {
      id: comment_id,
      issue_url: 'https://api.github.com/repos/civil-ist/giza-kmp/issues/37',
      author_association: 'NONE',
      body: 'revoked-user',
    },
  });
  const revokedRes = await collectTrustedPrComments({
    github: revokedGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
    eventName: 'issue_comment',
    triggeringCommentId: 701,
  });
  assert.deepEqual(revokedRes.comments.map((c) => c.id), [700]);
});

test('R9 - breaks immediately if GraphQL returns a repeated cursor', async () => {
  let calls = 0;
  const loopingGithub = {
    async graphql() {
      calls += 1;
      return {
        repository: {
          pullRequest: {
            comments: {
              pageInfo: { hasPreviousPage: true, startCursor: 'stuck-cursor' },
              nodes: [{ databaseId: calls, authorAssociation: 'NONE', body: 'noise' }],
            },
          },
        },
      };
    },
  };
  const res = await collectTrustedPrComments({
    github: loopingGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
  });
  assert.equal(calls, 2);
  assert.equal(res.rawPagesScanned, 2);
});

test('R9 - end-to-end with verify_pr_quorum.py verifies valid FROST approval buried behind 300 untrusted comments', async () => {
  const scriptsDir = __dirname;
  // Generate a real BIP-340 signed kind:31980 approval via test_verify_pr_quorum.py helper.
  const pyEnv = { ...process.env, PYTHONDONTWRITEBYTECODE: '1' };
  const fixtureJson = execFileSync(
    'python3',
    [
      '-B',
      '-c',
      `import json, sys; sys.path.insert(0, ${JSON.stringify(scriptsDir)}); ` +
        `from test_verify_pr_quorum import make_signed_approval; ` +
        `pub, ev = make_signed_approval(privkey_int=23, pr=37, head_sha="a"*40); ` +
        `print(json.dumps({"pub": pub, "ev": ev}))`,
    ],
    { encoding: 'utf8', env: pyEnv }
  );
  const { pub, ev } = JSON.parse(fixtureJson);

  const untrustedPage = (base) =>
    Array.from({ length: 100 }, (_, i) => ({
      databaseId: base + i,
      authorAssociation: 'NONE',
      body: '```civilist-pr-quorum\n{"kind":31980,"id":"' + '0'.repeat(64) + '"}\n```',
    }));

  const github = makeGraphqlMock([
    untrustedPage(400),
    untrustedPage(300),
    untrustedPage(200),
    [
      {
        databaseId: 10,
        authorAssociation: 'OWNER',
        body: `Fallback approval:\n\n\`\`\`civilist-pr-quorum\n${JSON.stringify(ev)}\n\`\`\``,
      },
    ],
  ]);

  const { comments } = await collectTrustedPrComments({
    github,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 37,
    eventName: 'pull_request_target',
  });

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'civilist-quorum-r9-'));
  try {
    const commentsPath = path.join(tmpDir, 'pr-comments.json');
    fs.writeFileSync(commentsPath, JSON.stringify(comments), 'utf8');
    const out = execFileSync(
      'python3',
      [
        path.join(scriptsDir, 'verify_pr_quorum.py'),
        '--mode',
        'quorum',
        '--group-pubkey',
        pub,
        '--repo',
        'civil-ist/giza-kmp',
        '--pr',
        '37',
        '--head-sha',
        'a'.repeat(40),
        '--event-file',
        commentsPath,
      ],
      { encoding: 'utf8' }
    );
    assert.match(out, /VERIFIED FROST PR quorum approval/);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('Low-5 - reports truncated=true when raw-page cap is hit with older comments remaining', async () => {
  const spamPages = Array.from({ length: MAX_RAW_COMMENT_PAGES + 3 }, (_, p) =>
    Array.from({ length: 100 }, (_, i) => ({
      databaseId: (MAX_RAW_COMMENT_PAGES + 3 - p) * 100 + i,
      authorAssociation: 'NONE',
      body: 'spam',
    }))
  );
  const res = await collectTrustedPrComments({
    github: makeGraphqlMock(spamPages),
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 41,
  });
  assert.equal(res.rawPagesScanned, MAX_RAW_COMMENT_PAGES);
  assert.equal(res.truncated, true);

  const shortRes = await collectTrustedPrComments({
    github: makeGraphqlMock(spamPages.slice(0, 2)),
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 41,
  });
  assert.equal(shortRes.rawPagesScanned, 2);
  assert.equal(shortRes.truncated, false);
});

test('M8 - findBotReviewTrailComment is bounded, ignores spoofed humans, and matches GraphQL Bot author', async () => {
  assert.equal(isExpectedBotAuthor({ __typename: 'Bot', login: 'civilist-quorum-bot' }, 'civilist-quorum-bot'), true);
  assert.equal(isExpectedBotAuthor({ __typename: 'Bot', login: 'civilist-quorum-bot[bot]' }, 'civilist-quorum-bot'), true);
  assert.equal(isExpectedBotAuthor({ __typename: 'User', login: 'civilist-quorum-bot' }, 'civilist-quorum-bot'), false);

  const marker = '<!-- civilist-pr-review:' + 'a'.repeat(40) + ' -->';
  const spoofedAndNoise = [
    {
      databaseId: 500,
      author: { __typename: 'User', login: 'civilist-quorum-bot' },
      body: `${marker}\nspoofed human comment`,
    },
    {
      databaseId: 501,
      author: { __typename: 'Bot', login: 'other-bot' },
      body: `${marker}\nwrong bot`,
    },
  ];
  const botPage = [
    {
      databaseId: 42,
      author: { __typename: 'Bot', login: 'civilist-quorum-bot' },
      body: `${marker}\nreal bot summary`,
    },
  ];

  const foundGithub = makeGraphqlMock([spoofedAndNoise, botPage]);
  const found = await findBotReviewTrailComment({
    github: foundGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 41,
    appSlug: 'civilist-quorum-bot',
    marker,
  });
  assert.equal(found.rawPagesScanned, 2);
  assert.equal(found.truncated, false);
  assert.deepEqual(found.comment, { id: 42, body: `${marker}\nreal bot summary` });

  // External comment flood exceeding MAX_RAW_COMMENT_PAGES must stop cleanly at the cap.
  const floodPages = Array.from({ length: MAX_RAW_COMMENT_PAGES + 5 }, (_, p) => [
    {
      databaseId: 10000 - p,
      author: { __typename: 'User', login: 'spammer' },
      body: 'flood',
    },
  ]);
  const floodGithub = makeGraphqlMock(floodPages);
  const floodRes = await findBotReviewTrailComment({
    github: floodGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 41,
    appSlug: 'civilist-quorum-bot',
    marker,
  });
  assert.equal(floodRes.comment, null);
  assert.equal(floodRes.rawPagesScanned, MAX_RAW_COMMENT_PAGES);
  assert.equal(floodGithub.calls, MAX_RAW_COMMENT_PAGES);
  assert.equal(floodRes.truncated, true);
});

test('M8 - hasBotApprovedCommit is bounded and pins exact bot identity and head SHA', async () => {
  const headSha = 'b'.repeat(40);
  const otherSha = 'c'.repeat(40);

  function makeReviewsGraphqlMock(pagesNewestFirst) {
    let calls = 0;
    return {
      get calls() {
        return calls;
      },
      async graphql(_query, variables) {
        calls += 1;
        const pageIndex = variables.before === null ? 0 : Number(variables.before.replace('rcursor-', ''));
        const nodes = pagesNewestFirst[pageIndex] || [];
        const hasPreviousPage = pageIndex + 1 < pagesNewestFirst.length;
        return {
          repository: {
            pullRequest: {
              reviews: {
                pageInfo: {
                  hasPreviousPage,
                  startCursor: hasPreviousPage ? `rcursor-${pageIndex + 1}` : null,
                },
                nodes,
              },
            },
          },
        };
      },
    };
  }

  const github = makeReviewsGraphqlMock([
    [
      { state: 'APPROVED', commit: { oid: headSha }, author: { __typename: 'User', login: 'civilist-quorum-bot' } },
      { state: 'APPROVED', commit: { oid: otherSha }, author: { __typename: 'Bot', login: 'civilist-quorum-bot' } },
      { state: 'COMMENTED', commit: { oid: headSha }, author: { __typename: 'Bot', login: 'civilist-quorum-bot' } },
    ],
    [
      { state: 'APPROVED', commit: { oid: headSha.toUpperCase() }, author: { __typename: 'Bot', login: 'civilist-quorum-bot' } },
    ],
  ]);

  const hit = await hasBotApprovedCommit({
    github,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 41,
    appSlug: 'civilist-quorum-bot',
    headSha,
  });
  assert.equal(hit.approved, true);
  assert.equal(hit.rawPagesScanned, 2);
  assert.equal(hit.truncated, false);

  const floodReviews = Array.from({ length: MAX_REVIEW_PAGES + 4 }, () => [
    { state: 'COMMENTED', commit: { oid: headSha }, author: { __typename: 'User', login: 'reviewer' } },
  ]);
  const floodGithub = makeReviewsGraphqlMock(floodReviews);
  const miss = await hasBotApprovedCommit({
    github: floodGithub,
    owner: 'civil-ist',
    repo: 'giza-kmp',
    prNumber: 41,
    appSlug: 'civilist-quorum-bot',
    headSha,
  });
  assert.equal(miss.approved, false);
  assert.equal(miss.rawPagesScanned, MAX_REVIEW_PAGES);
  assert.equal(floodGithub.calls, MAX_REVIEW_PAGES);
  assert.equal(miss.truncated, true);
});
