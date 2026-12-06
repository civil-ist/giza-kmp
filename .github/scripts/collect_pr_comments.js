'use strict';

/**
 * Bounded, trust-filtered PR comment collector for Civilist FROST PR quorum fallback.
 *
 * Security invariants:
 * - Only collects comments authored by OWNER / MEMBER / COLLABORATOR.
 * - Separates the target trusted-comment count (MAX_TRUSTED_COMMENTS) from the raw GraphQL
 *   page work ceiling (MAX_RAW_COMMENT_PAGES) so bursts of untrusted comments do not crowd
 *   out a valid fallback attestation.
 * - Supports an explicit trusted comment reference (`explicitCommentId` on workflow_dispatch)
 *   verified against live PR ownership (`issue_url`) and live `author_association`.
 * - On `issue_comment` triggers, re-fetches the triggering comment live and appends it last
 *   (deduplicated) so `verify_pr_quorum.py` scans it first.
 */

const TRUSTED_ASSOCIATIONS = new Set(['OWNER', 'MEMBER', 'COLLABORATOR']);
const MAX_TRUSTED_COMMENTS = 200;
const MAX_RAW_COMMENT_PAGES = 20;
const MAX_REVIEW_PAGES = 10;
const MAX_COMMENT_BODY_CHARS = 32768;

const COMMENTS_PAGE_QUERY = `
  query($owner: String!, $repo: String!, $prNumber: Int!, $before: String) {
    repository(owner: $owner, name: $repo) {
      pullRequest(number: $prNumber) {
        comments(last: 100, before: $before) {
          pageInfo {
            hasPreviousPage
            startCursor
          }
          nodes {
            databaseId
            authorAssociation
            body
          }
        }
      }
    }
  }
`;

const BOT_COMMENTS_PAGE_QUERY = `
  query($owner: String!, $repo: String!, $prNumber: Int!, $before: String) {
    repository(owner: $owner, name: $repo) {
      pullRequest(number: $prNumber) {
        comments(last: 100, before: $before) {
          pageInfo {
            hasPreviousPage
            startCursor
          }
          nodes {
            databaseId
            author {
              __typename
              login
            }
            body
          }
        }
      }
    }
  }
`;

const PR_REVIEWS_PAGE_QUERY = `
  query($owner: String!, $repo: String!, $prNumber: Int!, $before: String) {
    repository(owner: $owner, name: $repo) {
      pullRequest(number: $prNumber) {
        reviews(last: 100, before: $before) {
          pageInfo {
            hasPreviousPage
            startCursor
          }
          nodes {
            state
            commit {
              oid
            }
            author {
              __typename
              login
            }
          }
        }
      }
    }
  }
`;

function parsePositiveCommentId(raw) {
  if (raw === undefined || raw === null) return null;
  const trimmed = String(raw).trim();
  if (!trimmed) return null;
  if (!/^[1-9][0-9]{0,15}$/.test(trimmed)) {
    throw new Error(`Invalid comment_id: ${trimmed}`);
  }
  const parsed = Number(trimmed);
  if (!Number.isSafeInteger(parsed) || parsed <= 0) {
    throw new Error(`Invalid comment_id: ${trimmed}`);
  }
  return parsed;
}

function isCommentForPullRequest(issueUrl, owner, repo, prNumber) {
  if (typeof issueUrl !== 'string' || !issueUrl) return false;
  let pathname;
  try {
    pathname = new URL(issueUrl).pathname;
  } catch {
    return false;
  }
  const expectedSuffix = `/repos/${owner}/${repo}/issues/${prNumber}`.toLowerCase();
  const normalized = pathname.replace(/\/+$/, '').toLowerCase();
  return normalized === expectedSuffix || normalized === `/api/v3${expectedSuffix}`;
}

function truncateBody(body, maxBodyChars = MAX_COMMENT_BODY_CHARS) {
  return typeof body === 'string' ? body.slice(0, maxBodyChars) : '';
}

function normalizeRestComment(comment, maxBodyChars = MAX_COMMENT_BODY_CHARS) {
  return {
    id: comment.id,
    author_association: comment.author_association,
    body: truncateBody(comment.body, maxBodyChars),
  };
}

async function fetchExplicitTrustedComment({
  github,
  owner,
  repo,
  prNumber,
  commentId,
  maxBodyChars = MAX_COMMENT_BODY_CHARS,
}) {
  const { data: comment } = await github.rest.issues.getComment({
    owner,
    repo,
    comment_id: commentId,
  });
  if (!comment || comment.id !== commentId || !isCommentForPullRequest(comment.issue_url, owner, repo, prNumber)) {
    throw new Error(`Comment ${commentId} does not belong to ${owner}/${repo}#${prNumber}`);
  }
  if (!TRUSTED_ASSOCIATIONS.has(comment.author_association)) {
    throw new Error(
      `Comment ${commentId} is not from a trusted maintainer (author_association=${comment.author_association || 'NONE'})`
    );
  }
  return normalizeRestComment(comment, maxBodyChars);
}

async function fetchLiveTriggeringTrustedComment({
  github,
  owner,
  repo,
  prNumber,
  commentId,
  maxBodyChars = MAX_COMMENT_BODY_CHARS,
}) {
  let comment;
  try {
    const resp = await github.rest.issues.getComment({
      owner,
      repo,
      comment_id: commentId,
    });
    comment = resp?.data;
  } catch (err) {
    if (err && (err.status === 404 || err.statusCode === 404)) {
      return null;
    }
    throw err;
  }
  if (!comment || comment.id !== commentId || !isCommentForPullRequest(comment.issue_url, owner, repo, prNumber)) {
    return null;
  }
  if (!TRUSTED_ASSOCIATIONS.has(comment.author_association)) {
    return null;
  }
  return normalizeRestComment(comment, maxBodyChars);
}

/**
 * Collect trusted PR comments for quorum fallback verification.
 *
 * Returns comments in oldest-to-newest order, with any pinned comment (explicit `comment_id`
 * or live-verified triggering `issue_comment`) placed LAST so `verify_pr_quorum.py`'s reverse
 * scan inspects it first.
 */
async function collectTrustedPrComments({
  github,
  owner,
  repo,
  prNumber,
  eventName = '',
  explicitCommentId = '',
  triggeringCommentId = null,
  maxTrustedComments = MAX_TRUSTED_COMMENTS,
  maxRawPages = MAX_RAW_COMMENT_PAGES,
  maxBodyChars = MAX_COMMENT_BODY_CHARS,
}) {
  if (!Number.isInteger(prNumber) || prNumber <= 0) {
    throw new Error(`Invalid pull request number: ${prNumber}`);
  }
  if (!Number.isInteger(maxTrustedComments) || maxTrustedComments <= 0) {
    return {
      comments: [],
      rawPagesScanned: 0,
      explicitCommentUsed: false,
      truncated: false,
    };
  }

  const parsedExplicitId = eventName === 'workflow_dispatch'
    ? parsePositiveCommentId(explicitCommentId)
    : null;
  if (parsedExplicitId !== null) {
    const pinned = await fetchExplicitTrustedComment({
      github,
      owner,
      repo,
      prNumber,
      commentId: parsedExplicitId,
      maxBodyChars,
    });
    return {
      comments: [pinned],
      rawPagesScanned: 0,
      explicitCommentUsed: true,
      truncated: false,
    };
  }

  let pinnedComment = null;
  if (eventName === 'issue_comment' && triggeringCommentId !== null && triggeringCommentId !== undefined) {
    const parsedTriggerId = parsePositiveCommentId(triggeringCommentId);
    if (parsedTriggerId !== null) {
      pinnedComment = await fetchLiveTriggeringTrustedComment({
        github,
        owner,
        repo,
        prNumber,
        commentId: parsedTriggerId,
        maxBodyChars,
      });
    }
  }

  const paginatedLimit = pinnedComment ? Math.max(0, maxTrustedComments - 1) : maxTrustedComments;
  const seenIds = new Set();
  if (pinnedComment && pinnedComment.id !== undefined && pinnedComment.id !== null) {
    seenIds.add(pinnedComment.id);
  }
  const seenCursors = new Set();
  const trustedNewestFirst = [];
  let beforeCursor = null;
  let rawPagesScanned = 0;
  let truncated = false;

  while (rawPagesScanned < maxRawPages && trustedNewestFirst.length < paginatedLimit) {
    const resp = await github.graphql(COMMENTS_PAGE_QUERY, {
      owner,
      repo,
      prNumber,
      before: beforeCursor,
    });
    rawPagesScanned += 1;

    const conn = resp?.repository?.pullRequest?.comments;
    const nodes = Array.isArray(conn?.nodes) ? conn.nodes : [];
    if (nodes.length === 0) break;

    for (let i = nodes.length - 1; i >= 0; i--) {
      const node = nodes[i];
      if (!node || !TRUSTED_ASSOCIATIONS.has(node.authorAssociation)) continue;
      const id = node.databaseId;
      if (id !== undefined && id !== null) {
        if (seenIds.has(id)) continue;
        seenIds.add(id);
      }
      trustedNewestFirst.push({
        id,
        author_association: node.authorAssociation,
        body: truncateBody(node.body, maxBodyChars),
      });
      if (trustedNewestFirst.length >= paginatedLimit) break;
    }

    if (trustedNewestFirst.length >= paginatedLimit) break;
    const hasPreviousPage = Boolean(conn?.pageInfo?.hasPreviousPage);
    const startCursor = conn?.pageInfo?.startCursor;
    if (!hasPreviousPage || typeof startCursor !== 'string' || !startCursor || seenCursors.has(startCursor)) {
      break;
    }
    if (rawPagesScanned >= maxRawPages) {
      truncated = true;
      break;
    }
    seenCursors.add(startCursor);
    beforeCursor = startCursor;
  }

  const comments = trustedNewestFirst.reverse();
  if (pinnedComment) {
    comments.push(pinnedComment);
  }
  return {
    comments,
    rawPagesScanned,
    explicitCommentUsed: false,
    truncated,
  };
}

function isExpectedBotAuthor(author, appSlug) {
  if (!author || author.__typename !== 'Bot' || typeof author.login !== 'string') {
    return false;
  }
  const normalizedSlug = String(appSlug || '').trim().toLowerCase().replace(/\[bot\]$/, '');
  if (!normalizedSlug) return false;
  const login = author.login.trim().toLowerCase();
  return login === normalizedSlug || login === `${normalizedSlug}[bot]`;
}

/**
 * Bounded reverse-paginated lookup for the bot's existing review-trail comment for `marker`.
 * Prevents an unbounded PR comment scan from exhausting API/time budgets before formal APPROVE.
 */
async function findBotReviewTrailComment({
  github,
  owner,
  repo,
  prNumber,
  appSlug,
  marker,
  maxRawPages = MAX_RAW_COMMENT_PAGES,
}) {
  if (!Number.isInteger(prNumber) || prNumber <= 0) {
    throw new Error(`Invalid pull request number: ${prNumber}`);
  }
  const normalizedMarker = typeof marker === 'string' ? marker : '';
  if (!normalizedMarker) {
    throw new Error('Missing review trail comment marker');
  }
  const seenCursors = new Set();
  let beforeCursor = null;
  let rawPagesScanned = 0;
  let truncated = false;

  while (rawPagesScanned < maxRawPages) {
    const resp = await github.graphql(BOT_COMMENTS_PAGE_QUERY, {
      owner,
      repo,
      prNumber,
      before: beforeCursor,
    });
    rawPagesScanned += 1;

    const conn = resp?.repository?.pullRequest?.comments;
    const nodes = Array.isArray(conn?.nodes) ? conn.nodes : [];
    if (nodes.length === 0) break;

    for (let i = nodes.length - 1; i >= 0; i--) {
      const node = nodes[i];
      if (!node || !isExpectedBotAuthor(node.author, appSlug)) continue;
      const id = node.databaseId;
      if (!Number.isSafeInteger(id) || id <= 0) continue;
      if (typeof node.body === 'string' && node.body.includes(normalizedMarker)) {
        return {
          comment: { id, body: node.body },
          rawPagesScanned,
          truncated: false,
        };
      }
    }

    const hasPreviousPage = Boolean(conn?.pageInfo?.hasPreviousPage);
    const startCursor = conn?.pageInfo?.startCursor;
    if (!hasPreviousPage || typeof startCursor !== 'string' || !startCursor || seenCursors.has(startCursor)) {
      break;
    }
    if (rawPagesScanned >= maxRawPages) {
      truncated = true;
      break;
    }
    seenCursors.add(startCursor);
    beforeCursor = startCursor;
  }

  return {
    comment: null,
    rawPagesScanned,
    truncated,
  };
}

/**
 * Bounded reverse-paginated check for whether the bot has already submitted a formal APPROVED
 * review pinned to `headSha`.
 */
async function hasBotApprovedCommit({
  github,
  owner,
  repo,
  prNumber,
  appSlug,
  headSha,
  maxRawPages = MAX_REVIEW_PAGES,
}) {
  if (!Number.isInteger(prNumber) || prNumber <= 0) {
    throw new Error(`Invalid pull request number: ${prNumber}`);
  }
  const normalizedHeadSha = String(headSha || '').trim().toLowerCase();
  if (!/^[0-9a-f]{40}$/.test(normalizedHeadSha)) {
    throw new Error(`Invalid headSha: ${headSha}`);
  }
  const seenCursors = new Set();
  let beforeCursor = null;
  let rawPagesScanned = 0;
  let truncated = false;

  while (rawPagesScanned < maxRawPages) {
    const resp = await github.graphql(PR_REVIEWS_PAGE_QUERY, {
      owner,
      repo,
      prNumber,
      before: beforeCursor,
    });
    rawPagesScanned += 1;

    const conn = resp?.repository?.pullRequest?.reviews;
    const nodes = Array.isArray(conn?.nodes) ? conn.nodes : [];
    if (nodes.length === 0) break;

    for (let i = nodes.length - 1; i >= 0; i--) {
      const node = nodes[i];
      if (!node || node.state !== 'APPROVED') continue;
      if (!isExpectedBotAuthor(node.author, appSlug)) continue;
      const oid = typeof node.commit?.oid === 'string' ? node.commit.oid.trim().toLowerCase() : '';
      if (oid === normalizedHeadSha) {
        return {
          approved: true,
          rawPagesScanned,
          truncated: false,
        };
      }
    }

    const hasPreviousPage = Boolean(conn?.pageInfo?.hasPreviousPage);
    const startCursor = conn?.pageInfo?.startCursor;
    if (!hasPreviousPage || typeof startCursor !== 'string' || !startCursor || seenCursors.has(startCursor)) {
      break;
    }
    if (rawPagesScanned >= maxRawPages) {
      truncated = true;
      break;
    }
    seenCursors.add(startCursor);
    beforeCursor = startCursor;
  }

  return {
    approved: false,
    rawPagesScanned,
    truncated,
  };
}

module.exports = {
  TRUSTED_ASSOCIATIONS,
  MAX_TRUSTED_COMMENTS,
  MAX_RAW_COMMENT_PAGES,
  MAX_REVIEW_PAGES,
  MAX_COMMENT_BODY_CHARS,
  COMMENTS_PAGE_QUERY,
  BOT_COMMENTS_PAGE_QUERY,
  PR_REVIEWS_PAGE_QUERY,
  parsePositiveCommentId,
  isCommentForPullRequest,
  isExpectedBotAuthor,
  collectTrustedPrComments,
  findBotReviewTrailComment,
  hasBotApprovedCommit,
};
