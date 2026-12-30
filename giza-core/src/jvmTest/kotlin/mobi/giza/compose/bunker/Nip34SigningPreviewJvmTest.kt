package mobi.giza.compose.bunker

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.text.ProposedEvent

class Nip34SigningPreviewJvmTest {
    private val openDbs = mutableListOf<GizaDatabase>()

    @AfterTest
    fun tearDown() {
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
    }

    private suspend fun signedEvent(
        signer: NostrSignerInternal,
        kind: Int,
        tags: Array<Array<String>>,
        content: String = "",
        createdAt: Long = 1_797_589_000L,
    ): Event = signer.sign(
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content,
    )

    @Test
    fun `parses kind 30618 refs, HEAD, ancestors, sanitization, and content flag`() {
        val ownerSigner = NostrSignerInternal(KeyPair())
        val shaMain = "d9672fa551f8b8b86837538664b597b6bdd1b1da"
        val ancestorMain = "4d0c106400000000000000000000000000000000"
        val shaTag = "1111222233334444555566667777888899990000"
        val event = Event(
            id = "e".repeat(64),
            pubKey = ownerSigner.pubKey,
            createdAt = 1_797_589_032L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", "test-repo-\u202Enip-46"),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", shaMain, ancestorMain),
                arrayOf("refs/tags/v1.0.0", shaTag),
                arrayOf("refs/heads/bad", "not-a-sha"),
            ),
            content = "unexpected payload",
            sig = "f".repeat(128),
        )

        val state = assertNotNull(Nip34RepositoryState.parseState(event))
        assertEquals("test-repo-\u202Enip-46", state.repoId)
        assertEquals("test-repo-\\u202Enip-46", state.displayRepoId)
        assertTrue(state.hasUnsafeIdentifiers)
        assertTrue(state.hasExtraTags)
        assertEquals("refs/heads/main", state.headRef)
        assertEquals("heads/main", state.shortHeadRef)
        assertTrue(state.hasNonEmptyContent)
        assertEquals(2, state.refs.size)
        assertEquals(listOf(ancestorMain), state.refs[0].ancestors)
        assertEquals("tags/v1.0.0", state.refs[1].shortRef)
        assertEquals(Nip34RepositoryState.RefKind.TAG, state.refs[1].kind)

        val summary = ProposedEvent.summarize(event)
        assertEquals("Git repository state (NIP-34)", summary.label)
        assertEquals("test-repo-\\u202Enip-46 · heads/main → d9672fa", summary.detail)
    }

    @Test
    fun `diffStates detects ADDED, UPDATED, POSSIBLE_FORCE_PUSH, DELETED, and UNCHANGED`() {
        val owner = NostrSignerInternal(KeyPair()).pubKey
        val sha1 = "1".repeat(40)
        val sha2 = "2".repeat(40)
        val sha3 = "3".repeat(40)
        val sha4 = "4".repeat(40)
        val sha5 = "5".repeat(40)

        val prev = Nip34RepositoryState.parseState(
            Event(
                id = "a".repeat(64),
                pubKey = owner,
                createdAt = 100L,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", "repo"),
                    arrayOf("HEAD", "ref: refs/heads/main"),
                    arrayOf("refs/heads/main", sha1),
                    arrayOf("refs/heads/dev", sha2),
                    arrayOf("refs/heads/stale", sha3),
                    arrayOf("refs/tags/v0.1", sha4),
                ),
                content = "",
                sig = "0".repeat(128),
            ),
        )!!

        val next = Nip34RepositoryState.parseState(
            Event(
                id = "b".repeat(64),
                pubKey = owner,
                createdAt = 200L,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", "repo"),
                    arrayOf("HEAD", "ref: refs/heads/main"),
                    arrayOf("refs/heads/main", sha5, sha1), // fast-forward (sha1 in ancestors)
                    arrayOf("refs/heads/dev", sha5, "6".repeat(40)), // force push (sha2 missing from ancestors)
                    arrayOf("refs/heads/feat", sha5), // added
                    arrayOf("refs/tags/v0.1", sha4), // unchanged
                ),
                content = "",
                sig = "0".repeat(128),
            ),
        )!!

        val diffs = Nip34RepositoryState.diffStates(next, prev).associateBy { it.ref }
        assertEquals(Nip34RepositoryState.RefChangeType.UPDATED, diffs.getValue("refs/heads/main").changeType)
        assertTrue(diffs.getValue("refs/heads/main").isHead)
        assertEquals(Nip34RepositoryState.RefChangeType.POSSIBLE_FORCE_PUSH, diffs.getValue("refs/heads/dev").changeType)
        assertEquals(Nip34RepositoryState.RefChangeType.ADDED, diffs.getValue("refs/heads/feat").changeType)
        assertEquals(Nip34RepositoryState.RefChangeType.DELETED, diffs.getValue("refs/heads/stale").changeType)
        assertEquals(Nip34RepositoryState.RefChangeType.UNCHANGED, diffs.getValue("refs/tags/v0.1").changeType)
    }

    @Test
    fun `parseAnnouncement sanitizes metadata and filters unsafe web URLs and private relays`() {
        val owner = NostrSignerInternal(KeyPair()).pubKey
        val announcement = Event(
            id = "c".repeat(64),
            pubKey = owner,
            createdAt = 100L,
            kind = 30617,
            tags = arrayOf(
                arrayOf("d", "test-repo"),
                arrayOf("name", "Test\u202E Repo"),
                arrayOf("description", "Desc\nline"),
                arrayOf("web", "javascript:alert(1)", "http://gitworkshop.dev/x", "https://127.0.0.1/bad", "https://gitworkshop.dev/repo"),
                arrayOf("relays", "ws://localhost:7777", "wss://relay.ngit.dev"),
            ),
            content = "",
            sig = "0".repeat(128),
        )

        val parsed = assertNotNull(Nip34RepositoryState.parseAnnouncement(announcement))
        assertEquals("Test\\u202E Repo", parsed.name)
        assertEquals(listOf("https://gitworkshop.dev/repo"), parsed.webUrls)
        // Mixed relay list containing localhost is rejected by strict validateBunkerRelays
        assertEquals(emptyList(), parsed.relays)
    }

    @Test
    fun `extractMatches verifies signatures, joins 1619 updates to 1618 PRs, matches 1617 and 31980, and drops forgeries`() = runBlocking {
        val repoOwner = NostrSignerInternal(KeyPair())
        val contributor = NostrSignerInternal(KeyPair())
        val reviewer = NostrSignerInternal(KeyPair())
        val commitSha = "d9672fa551f8b8b86837538664b597b6bdd1b1da"
        val olderSha = "4d0c106400000000000000000000000000000000"
        val repoCoord = "30617:${repoOwner.pubKey}:test-repo-nip-46"

        val proposed = Nip34RepositoryState.parseState(
            Event(
                id = "d".repeat(64),
                pubKey = repoOwner.pubKey,
                createdAt = 500L,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", "test-repo-nip-46"),
                    arrayOf("HEAD", "ref: refs/heads/main"),
                    arrayOf("refs/heads/main", commitSha),
                ),
                content = "",
                sig = "0".repeat(128),
            ),
        )!!

        val rootPr = signedEvent(
            signer = contributor,
            kind = 1618,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("subject", "Improve NIP-34 signing UX"),
                arrayOf("branch-name", "feat/nip34-preview"),
                arrayOf("c", olderSha),
            ),
            createdAt = 400L,
        )
        val prUpdate = signedEvent(
            signer = contributor,
            kind = 1619,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("E", rootPr.id),
                arrayOf("c", commitSha),
            ),
            createdAt = 450L,
        )
        val patch = signedEvent(
            signer = contributor,
            kind = 1617,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("subject", "[PATCH] Add README"),
                arrayOf("commit", commitSha),
            ),
            content = "diff --git a/README.md b/README.md\n+hello\n",
            createdAt = 460L,
        )
        val attestation = signedEvent(
            signer = reviewer,
            kind = 31980,
            tags = arrayOf(
                arrayOf("d", "civil-ist/test-repo-nip-46#99:$commitSha"),
                arrayOf("repo", "civil-ist/test-repo-nip-46"),
                arrayOf("pr", "99"),
                arrayOf("commit", commitSha),
                arrayOf("verdict", "approve"),
            ),
            createdAt = 470L,
        )
        val wrongRepoPr = signedEvent(
            signer = contributor,
            kind = 1618,
            tags = arrayOf(
                arrayOf("a", "30617:${repoOwner.pubKey}:other-repo"),
                arrayOf("subject", "Wrong repo PR"),
                arrayOf("c", commitSha),
            ),
            createdAt = 480L,
        )
        val forgedPr = Event(
            id = "f".repeat(64),
            pubKey = contributor.pubKey,
            createdAt = 490L,
            kind = 1618,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("subject", "Forged PR"),
                arrayOf("c", commitSha),
            ),
            content = "",
            sig = "0".repeat(128),
        )

        val unauthenticatedMatches = Nip34RepositoryState.extractMatches(
            proposed = proposed,
            fetchedEvents = listOf(rootPr, prUpdate, patch, attestation, wrongRepoPr, forgedPr),
            queriedRelays = listOf("wss://relay.ngit.dev/"),
        )
        assertEquals(0, unauthenticatedMatches.matchedAttestations.size, "must not trust 31980 without trusted panel signer set")

        val matches = Nip34RepositoryState.extractMatches(
            proposed = proposed,
            fetchedEvents = listOf(rootPr, prUpdate, patch, attestation, wrongRepoPr, forgedPr),
            queriedRelays = listOf("wss://relay.ngit.dev/"),
            trustedAttestationSigners = setOf(reviewer.pubKey),
        )

        assertEquals(1, matches.matchedPrs.size)
        val prMatch = matches.matchedPrs.single()
        assertEquals(rootPr.id, prMatch.eventId)
        assertEquals("Improve NIP-34 signing UX", prMatch.subject)
        assertEquals("feat/nip34-preview", prMatch.branchName)
        assertTrue(prMatch.matchedViaUpdate)

        assertEquals(1, matches.matchedPatches.size)
        assertEquals("[PATCH] Add README", matches.matchedPatches.single().subject)

        assertEquals(1, matches.matchedAttestations.size)
        assertEquals("99", matches.matchedAttestations.single().pr)
        assertEquals(commitSha, matches.matchedAttestations.single().commitSha)
    }

    @Test
    fun `relay attestation lookup accepts only intact trusted current-commit approvals`() = runBlocking {
        val repoOwner = NostrSignerInternal(KeyPair())
        val reviewer = NostrSignerInternal(KeyPair())
        val untrusted = NostrSignerInternal(KeyPair())
        val currentSha = "a".repeat(40)
        val staleSha = "b".repeat(40)
        val proposedEvent = signedEvent(
            signer = repoOwner,
            kind = Nip34RepositoryState.KIND_REPO_STATE,
            tags = arrayOf(
                arrayOf("d", "test-repo"),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", currentSha),
            ),
        )
        val preview = assertNotNull(
            Nip34RepositoryState.buildPreview(proposedEvent, previousState = null, repoAnnouncement = null),
        )

        suspend fun attestation(signer: NostrSignerInternal, sha: String): Event = signedEvent(
            signer = signer,
            kind = Nip34RepositoryState.KIND_PR_ATTESTATION,
            tags = arrayOf(
                arrayOf("d", "civil-ist/test-repo#42:$sha"),
                arrayOf("repo", "civil-ist/test-repo"),
                arrayOf("pr", "42"),
                arrayOf("commit", sha),
                arrayOf("verdict", "approve"),
            ),
        )

        val valid = attestation(reviewer, currentSha)
        val fromUntrusted = attestation(untrusted, currentSha)
        val stale = attestation(reviewer, staleSha)
        val badSignature = Event(
            id = valid.id,
            pubKey = valid.pubKey,
            createdAt = valid.createdAt,
            kind = valid.kind,
            tags = valid.tags,
            content = valid.content,
            sig = "0".repeat(128),
        )
        val badEventId = Event(
            id = "0".repeat(64),
            pubKey = valid.pubKey,
            createdAt = valid.createdAt,
            kind = valid.kind,
            tags = valid.tags,
            content = valid.content,
            sig = valid.sig,
        )
        val fetched = listOf(valid, fromUntrusted, stale, badSignature, badEventId)
        var attestationFilters = -1
        var queriedAuthors: List<String> = emptyList()

        val enriched = Nip34ContextLookup.enrichFromRelays(
            preview = preview,
            proposedEvent = proposedEvent,
            trustedAttestationSigners = setOf(reviewer.pubKey),
            fetchEvents = { _, filters ->
                attestationFilters = filters.count {
                    Nip34RepositoryState.KIND_PR_ATTESTATION in it.kinds.orEmpty()
                }
                queriedAuthors = filters.firstOrNull {
                    Nip34RepositoryState.KIND_PR_ATTESTATION in it.kinds.orEmpty()
                }?.authors.orEmpty()
                fetched
            },
        )

        assertEquals(valid.id, enriched.lookup.matchedAttestations.single().eventId)
        assertEquals(currentSha, enriched.lookup.matchedAttestations.single().commitSha)
        assertEquals(1, attestationFilters)
        assertEquals(listOf(reviewer.pubKey), queriedAuthors)

        val emptyTrust = Nip34ContextLookup.enrichFromRelays(
            preview = preview,
            proposedEvent = proposedEvent,
            trustedAttestationSigners = emptySet(),
            fetchEvents = { _, filters ->
                assertTrue(filters.none { Nip34RepositoryState.KIND_PR_ATTESTATION in it.kinds.orEmpty() })
                fetched
            },
        )
        assertTrue(emptyTrust.lookup.matchedAttestations.isEmpty())

        val untrustedOnly = Nip34ContextLookup.enrichFromRelays(
            preview = preview,
            proposedEvent = proposedEvent,
            trustedAttestationSigners = setOf(untrusted.pubKey),
            fetchEvents = { _, _ -> fetched },
        )
        assertEquals(fromUntrusted.id, untrustedOnly.lookup.matchedAttestations.single().eventId)
        assertTrue(untrustedOnly.lookup.matchedAttestations.none { it.eventId == valid.id })
    }

    @Test
    fun `Nip34ContextLookup combines Room local signed history with relay enrichment`() = runBlocking {
        val groupSigner = NostrSignerInternal(KeyPair())
        val contributor = NostrSignerInternal(KeyPair())
        val chatRoomId: HexKey = groupSigner.pubKey
        val repoId = "test-repo-nip-46"
        val prevSha = "4d0c106400000000000000000000000000000000"
        val nextSha = "d9672fa551f8b8b86837538664b597b6bdd1b1da"

        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { openDbs += it }
        val profileEventId = "p$chatRoomId".take(64)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = chatRoomId,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            ),
        )
        db.profileDao().upsert(Profile(publicKey = chatRoomId, nostrEventId = profileEventId))
        db.chatRoomDao().upsert(
            ChatRoom(
                id = chatRoomId,
                userPublicKey = chatRoomId,
                subject = "trusteddealertest",
                description = SharedKeyDerivation.describe("Repo signing group."),
                mlsGroupState = null,
            ),
        )

        val previousSignedState = signedEvent(
            signer = groupSigner,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", repoId),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", prevSha),
            ),
            createdAt = 1_797_588_000L,
        )
        db.groupSignedEventDao().record(
            GroupSignedEvent.fromEvent(
                event = previousSignedState,
                chatRoomId = chatRoomId,
            ),
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val frostRepo = DatabaseFrostSigningRepository(db, scope)
            val proposed = Event(
                id = "9".repeat(64),
                pubKey = chatRoomId,
                createdAt = 1_797_589_032L,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", repoId),
                    arrayOf("HEAD", "ref: refs/heads/main"),
                    arrayOf("refs/heads/main", nextSha),
                ),
                content = "",
                sig = "",
            )

            val localPreview = assertNotNull(
                Nip34ContextLookup.buildLocalPreview(
                    chatRoomId = chatRoomId,
                    proposedEvent = proposed,
                    frostSigningRepository = frostRepo,
                ),
            )
            assertTrue(localPreview.previousStateFound)
            assertTrue(localPreview.lookup.isLoading)
            assertEquals(Nip34RepositoryState.RefChangeType.UPDATED, localPreview.refDiffs.single().changeType)
            assertEquals(prevSha, localPreview.refDiffs.single().previousSha)
            assertEquals(nextSha, localPreview.refDiffs.single().newSha)

            val expectedRepoUrl = "https://gitworkshop.dev/${chatRoomId.hexToByteArray().toNpub()}/$repoId"
            assertEquals(expectedRepoUrl, localPreview.repoWebUrl)
            assertEquals("$expectedRepoUrl/commits/$nextSha", localPreview.commitWebUrl(nextSha))

            val relayPr = signedEvent(
                signer = contributor,
                kind = 1618,
                tags = arrayOf(
                    arrayOf("a", "30617:$chatRoomId:$repoId"),
                    arrayOf("subject", "Update README via PR"),
                    arrayOf("branch-name", "docs/readme"),
                    arrayOf("c", nextSha),
                ),
                createdAt = 1_797_589_010L,
            )
            val enriched = Nip34ContextLookup.enrichFromRelays(
                preview = localPreview,
                proposedEvent = proposed,
                fetchEvents = { _, _ -> listOf(relayPr) },
            )
            assertFalse(enriched.lookup.isLoading)
            assertTrue(enriched.lookup.isComplete)
            assertEquals(1, enriched.lookup.matchedPrs.size)
            assertEquals("Update README via PR", enriched.lookup.matchedPrs.single().subject)
            assertNull(enriched.lookup.errorMessage)
        } finally {
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `drops third-party 1619 updates and unbound 31980 attestations`() = runBlocking {
        val repoOwner = NostrSignerInternal(KeyPair())
        val legitAuthor = NostrSignerInternal(KeyPair())
        val attacker = NostrSignerInternal(KeyPair())
        val reviewer = NostrSignerInternal(KeyPair())
        val attackerCommit = "1111111111111111111111111111111111111111"
        val olderCommit = "2222222222222222222222222222222222222222"
        val repoCoord = "30617:${repoOwner.pubKey}:my-repo"

        val proposed = Nip34RepositoryState.parseState(
            Event(
                id = "a".repeat(64),
                pubKey = repoOwner.pubKey,
                createdAt = 500L,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", "my-repo"),
                    arrayOf("HEAD", "ref: refs/heads/main"),
                    arrayOf("refs/heads/main", attackerCommit),
                ),
                content = "",
                sig = "0".repeat(128),
            ),
        )!!

        val rootPr = signedEvent(
            signer = legitAuthor,
            kind = 1618,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("subject", "Legit PR by trusted author"),
                arrayOf("c", olderCommit),
            ),
            createdAt = 400L,
        )
        val crossRepoRootPr = signedEvent(
            signer = attacker,
            kind = 1618,
            tags = arrayOf(
                arrayOf("a", "30617:${repoOwner.pubKey}:other-repo"),
                arrayOf("subject", "Cross repo root PR"),
                arrayOf("c", olderCommit),
            ),
            createdAt = 405L,
        )
        // Attacker points E to legitAuthor's root PR -> must be dropped
        val spoofedUpdate = signedEvent(
            signer = attacker,
            kind = 1619,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("E", rootPr.id),
                arrayOf("P", legitAuthor.pubKey),
                arrayOf("c", attackerCommit),
            ),
            createdAt = 450L,
        )
        // Same author but P tag points at someone else -> must be dropped
        val mismatchedPTagUpdate = signedEvent(
            signer = attacker,
            kind = 1619,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("E", crossRepoRootPr.id),
                arrayOf("P", legitAuthor.pubKey),
                arrayOf("c", attackerCommit),
            ),
            createdAt = 455L,
        )
        // Trusted reviewer attestation for a different repo or wrong d tag -> must be dropped
        val wrongRepoAttestation = signedEvent(
            signer = reviewer,
            kind = 31980,
            tags = arrayOf(
                arrayOf("d", "civil-ist/other-repo#9:$attackerCommit"),
                arrayOf("repo", "civil-ist/other-repo"),
                arrayOf("pr", "9"),
                arrayOf("commit", attackerCommit),
                arrayOf("verdict", "approve"),
            ),
            createdAt = 460L,
        )
        val mismatchedDTagAttestation = signedEvent(
            signer = reviewer,
            kind = 31980,
            tags = arrayOf(
                arrayOf("d", "tampered-d-tag"),
                arrayOf("repo", "civil-ist/my-repo"),
                arrayOf("pr", "9"),
                arrayOf("commit", attackerCommit),
                arrayOf("verdict", "approve"),
            ),
            createdAt = 461L,
        )

        val result = Nip34RepositoryState.extractMatches(
            proposed = proposed,
            fetchedEvents = listOf(
                rootPr,
                crossRepoRootPr,
                spoofedUpdate,
                mismatchedPTagUpdate,
                wrongRepoAttestation,
                mismatchedDTagAttestation,
            ),
            queriedRelays = listOf("wss://relay.ngit.dev/"),
            trustedAttestationSigners = setOf(reviewer.pubKey),
        )
        assertTrue(result.matchedPrs.isEmpty(), "third-party and cross-repo 1619 updates must be rejected")
        assertTrue(result.matchedAttestations.isEmpty(), "mismatched repo and d-tag attestations must be rejected")
    }

    @Test
    fun `preserves raw bidi refs without colliding and flags unsafe identifiers`() {
        val owner = NostrSignerInternal(KeyPair()).pubKey
        val mainSha = "1".repeat(40)
        val spoofSha = "2".repeat(40)
        val spoofRef = "refs/heads/ma\u202Ein"

        val event = Event(
            id = "e".repeat(64),
            pubKey = owner,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", "test-repo"),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", mainSha),
                arrayOf(spoofRef, spoofSha),
            ),
            content = "",
            sig = "0".repeat(128),
        )

        val parsed = assertNotNull(Nip34RepositoryState.parseState(event))
        assertTrue(parsed.hasUnsafeIdentifiers)
        assertEquals(2, parsed.refs.size, "bidi ref must not collide with clean refs/heads/main")
        assertEquals(setOf("refs/heads/main", spoofRef), parsed.refs.map { it.ref }.toSet())
        val spoofEntry = parsed.refs.single { it.ref == spoofRef }
        assertEquals("heads/ma\\u202Ein", spoofEntry.shortRef)
        assertEquals(spoofSha, spoofEntry.commitSha)
    }

    @Test
    fun `local history scopes strictly by ownerPubKey and breaks timestamp ties by lowest ID`() = runBlocking {
        val groupSigner = NostrSignerInternal(KeyPair())
        val storedKeySigner = NostrSignerInternal(KeyPair())
        val chatRoomId: HexKey = groupSigner.pubKey
        val repoId = "shared-repo"
        val groupSha = "3".repeat(40)
        val storedOldSha = "4".repeat(40)
        val storedNewSha = "5".repeat(40)

        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { openDbs += it }
        val profileEventId = "p$chatRoomId".take(64)
        db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = chatRoomId, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.profileDao().upsert(Profile(publicKey = chatRoomId, nostrEventId = profileEventId))
        db.chatRoomDao().upsert(ChatRoom(id = chatRoomId, userPublicKey = chatRoomId, subject = "Group", description = null, mlsGroupState = null))

        // Group key signed state for `shared-repo` in this room
        val groupSigned = signedEvent(
            signer = groupSigner,
            kind = 30618,
            tags = arrayOf(arrayOf("d", repoId), arrayOf("refs/heads/main", groupSha)),
            createdAt = 1_797_588_000L,
        )
        db.groupSignedEventDao().record(GroupSignedEvent.fromEvent(groupSigned, chatRoomId))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val frostRepo = DatabaseFrostSigningRepository(db, scope)
            // Stored key proposes state for `shared-repo` in the SAME room: must NOT diff against group key's history
            val storedProposed = Event(
                id = "b".repeat(64),
                pubKey = storedKeySigner.pubKey,
                createdAt = 1_797_589_000L,
                kind = 30618,
                tags = arrayOf(arrayOf("d", repoId), arrayOf("HEAD", "ref: refs/heads/main"), arrayOf("refs/heads/main", storedNewSha)),
                content = "",
                sig = "",
            )
            val isolated = assertNotNull(
                Nip34ContextLookup.buildLocalPreview(
                    chatRoomId = chatRoomId,
                    proposedEvent = storedProposed,
                    frostSigningRepository = frostRepo,
                ),
            )
            assertFalse(isolated.previousStateFound, "group key history must not leak into stored-nsec preview")

            // Tie-break test: two relay events at same createdAt -> NIP-01 picks lexicographically lower event ID
            val lowIdEvent = Event(
                id = "0".repeat(64),
                pubKey = storedKeySigner.pubKey,
                createdAt = 1_797_588_500L,
                kind = 30618,
                tags = arrayOf(arrayOf("d", repoId), arrayOf("refs/heads/main", storedOldSha)),
                content = "",
                sig = "0".repeat(128),
            )
            // Use valid signed events so enrichFromRelays verification keeps both
            val s1 = signedEvent(storedKeySigner, 30618, arrayOf(arrayOf("d", repoId), arrayOf("refs/heads/main", storedOldSha)), createdAt = 1_797_588_500L)
            val s2 = signedEvent(storedKeySigner, 30618, arrayOf(arrayOf("d", repoId), arrayOf("refs/heads/main", groupSha)), createdAt = 1_797_588_500L)
            val expectedPrev = if (s1.id < s2.id) storedOldSha else groupSha
            val tied = Nip34ContextLookup.enrichFromRelays(
                preview = isolated,
                proposedEvent = storedProposed,
                fetchEvents = { _, _ -> listOf(s1, s2, lowIdEvent) },
            )
            assertTrue(tied.previousStateFound)
            assertEquals(expectedPrev, tied.refDiffs.single().previousSha)
        } finally {
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `exact untrimmed repo and ref identifiers isolate history, block over-128 prefix collisions, and escape inspection`() = runBlocking {
        val signer = NostrSignerInternal(KeyPair())
        val chatRoomId: HexKey = signer.pubKey
        val shaClean = "1".repeat(40)
        val shaPadded = "2".repeat(40)
        val shaLongGood = "3".repeat(40)
        val shaLongEvil = "4".repeat(40)

        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { openDbs += it }
        val profileEventId = "q$chatRoomId".take(64)
        db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = chatRoomId, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.profileDao().upsert(Profile(publicKey = chatRoomId, nostrEventId = profileEventId))
        db.chatRoomDao().upsert(ChatRoom(id = chatRoomId, userPublicKey = chatRoomId, subject = "Repo", description = null, mlsGroupState = null))

        // Previously signed clean repo & over-128 prefix repo
        val cleanHistory = signedEvent(
            signer = signer,
            kind = 30618,
            tags = arrayOf(arrayOf("d", "repo"), arrayOf("refs/heads/main", shaClean)),
            createdAt = 1_797_588_000L,
        )
        val longGoodPrefix = "a".repeat(128) + "-good"
        val longEvilPrefix = "a".repeat(128) + "-evil"
        val longHistory = signedEvent(
            signer = signer,
            kind = 30618,
            tags = arrayOf(arrayOf("d", longGoodPrefix), arrayOf("refs/heads/main", shaLongGood)),
            createdAt = 1_797_588_100L,
        )
        db.groupSignedEventDao().record(GroupSignedEvent.fromEvent(cleanHistory, chatRoomId))
        db.groupSignedEventDao().record(GroupSignedEvent.fromEvent(longHistory, chatRoomId))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val frostRepo = DatabaseFrostSigningRepository(db, scope)
            // Whitespace-padded repo ("repo ") and HEAD ("ref: refs/heads/main ") + bidi ref + extra tag element + whitespace content
            val paddedProposed = Event(
                id = "c".repeat(64),
                pubKey = signer.pubKey,
                createdAt = 1_797_589_000L,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", "repo ", "extra-element"),
                    arrayOf("HEAD", "ref: refs/heads/main "),
                    arrayOf("refs/heads/main", shaClean),
                    arrayOf("refs/heads/ma\u202Ein", shaPadded),
                ),
                content = "   ",
                sig = "",
            )
            val paddedPreview = assertNotNull(
                Nip34ContextLookup.buildLocalPreview(
                    chatRoomId = chatRoomId,
                    proposedEvent = paddedProposed,
                    frostSigningRepository = frostRepo,
                ),
            )
            assertEquals("repo ", paddedPreview.state.repoId)
            assertEquals("repo\\u0020", paddedPreview.state.displayRepoId)
            assertTrue(paddedPreview.state.hasUnsafeIdentifiers)
            assertTrue(paddedPreview.state.hasExtraTags)
            assertTrue(paddedPreview.state.hasNonEmptyContent)
            assertFalse(paddedPreview.previousStateFound, "whitespace-padded 'repo ' must NOT inherit 'repo' local history")
            assertFalse(paddedPreview.refDiffs.first { it.ref == "refs/heads/main" }.isHead)

            // Raw inspection preserves leading/trailing whitespace & escapes control/bidi instead of stripping
            val inspection = ProposedEvent.inspect(paddedProposed)
            assertEquals("   ", inspection.sanitizedContent)
            assertEquals("repo ", inspection.sanitizedTags[0][1])
            assertEquals("refs/heads/ma\\u202Ein", inspection.sanitizedTags[3][0])

            // Over-128-char prefix collision: distinct displayRepoId & isolated history
            val longEvilProposed = Event(
                id = "d".repeat(64),
                pubKey = signer.pubKey,
                createdAt = 1_797_589_100L,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", longEvilPrefix),
                    arrayOf("HEAD", "ref: refs/heads/main"),
                    arrayOf("refs/heads/main", shaLongEvil),
                ),
                content = "",
                sig = "",
            )
            val longGoodParsed = assertNotNull(Nip34RepositoryState.parseState(longHistory))
            val longEvilPreview = assertNotNull(
                Nip34ContextLookup.buildLocalPreview(
                    chatRoomId = chatRoomId,
                    proposedEvent = longEvilProposed,
                    frostSigningRepository = frostRepo,
                ),
            )
            assertEquals(longGoodPrefix, longGoodParsed.displayRepoId)
            assertEquals(longEvilPrefix, longEvilPreview.state.displayRepoId)
            assertNotEquals(longGoodParsed.displayRepoId, longEvilPreview.state.displayRepoId)
            assertFalse(longEvilPreview.previousStateFound, ">128-char repo suffix must isolate local history")
        } finally {
            scope.cancelAndJoin()
        }
    }

    @Test
    fun `default-ignorable U+2060, injective backslash escaping, tag vs branch refs, conflicting a tags, and over 160 summary gating`() = runBlocking {
        val owner = NostrSignerInternal(KeyPair())
        val sha1 = "5".repeat(40)
        val sha2 = "6".repeat(40)
        val sha3 = "7".repeat(40)

        // 1. Default-ignorable U+2060 WORD JOINER, U+00AD SOFT HYPHEN, U+00A0 NBSP edge space
        val wjEvent = Event(
            id = "e1".padEnd(64, '0'),
            pubKey = owner.pubKey,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", "repo\u2060\u00AD\u00A0"),
                arrayOf("HEAD", "ref: refs/heads/ma\u2060in"),
                arrayOf("refs/heads/ma\u2060in", sha2),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val wjState = assertNotNull(Nip34RepositoryState.parseState(wjEvent))
        assertTrue(wjState.hasUnsafeIdentifiers)
        assertEquals("repo\\u2060\\u00AD\\u00A0", wjState.displayRepoId)
        assertEquals("heads/ma\\u2060in", wjState.shortHeadRef)
        assertTrue(Nip34RepositoryState.requiresMandatoryRawInspection(wjEvent, wjState))

        // 2. Injectivity: actual U+202E vs literal `\u202E` + refs/tags/v1 vs refs/heads/tag:v1 vs refs/v1
        val realBidiEvent = Event(
            id = "e2".padEnd(64, '0'),
            pubKey = owner.pubKey,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", "repo"),
                arrayOf("refs/heads/ma\u202Ein", sha1),
                arrayOf("refs/tags/v1", sha2),
                arrayOf("refs/heads/tag:v1", sha3),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val literalEscapeEvent = Event(
            id = "e3".padEnd(64, '0'),
            pubKey = owner.pubKey,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", "repo"),
                arrayOf("refs/heads/ma\\u202Ein", sha1),
                arrayOf("refs/v1", sha2),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val realParsed = assertNotNull(Nip34RepositoryState.parseState(realBidiEvent))
        val literalParsed = assertNotNull(Nip34RepositoryState.parseState(literalEscapeEvent))
        assertTrue(literalParsed.hasUnsafeIdentifiers, "Literal backslash escape in identifier must flag unsafe")
        assertNotEquals(
            realParsed.refs.first { it.ref.contains("ma") }.shortRef,
            literalParsed.refs.first { it.ref.contains("ma") }.shortRef,
        )
        assertEquals("heads/ma\\u202Ein", realParsed.refs.first { it.ref.contains("ma") }.shortRef)
        assertEquals("heads/ma\\\\u202Ein", literalParsed.refs.first { it.ref.contains("ma") }.shortRef)
        assertEquals("tags/v1", realParsed.refs[1].shortRef)
        assertEquals("heads/tag:v1", realParsed.refs[2].shortRef)
        assertEquals("refs/v1", literalParsed.refs[1].shortRef)

        // 3. >160 char summarizeState forces mandatory raw inspection without double-escaping
        val longCleanRepo = "r".repeat(155)
        val longSummaryEvent = Event(
            id = "e4".padEnd(64, '0'),
            pubKey = owner.pubKey,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", longCleanRepo),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", sha1),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val longParsed = assertNotNull(Nip34RepositoryState.parseState(longSummaryEvent))
        assertFalse(longParsed.hasUnsafeIdentifiers)
        assertFalse(longParsed.hasExtraTags)
        assertTrue(Nip34RepositoryState.summarizeState(longSummaryEvent).endsWith("…"))
        assertTrue(Nip34RepositoryState.requiresMandatoryRawInspection(longSummaryEvent, longParsed))

        // 4. Conflicting duplicate `a` tags reject PR match
        val attackerPr = signedEvent(
            signer = NostrSignerInternal(KeyPair()),
            kind = 1618,
            tags = arrayOf(
                arrayOf("a", "30617:${owner.pubKey}:repo"),
                arrayOf("a", "30617:${owner.pubKey}:other-repo"),
                arrayOf("subject", "Conflicting repo coord"),
                arrayOf("c", sha1),
            ),
        )
        val dupLookup = Nip34RepositoryState.extractMatches(
            proposed = realParsed,
            fetchedEvents = listOf(attackerPr),
            queriedRelays = listOf("wss://relay.ngit.dev/"),
        )
        assertTrue(dupLookup.matchedPrs.isEmpty(), "Conflicting duplicate `a` tags must reject PR coordinate match")
    }

    @Test
    fun `summary truncation preserves a supplementary emoji on the 160 char boundary`() {
        val repoId = "r".repeat(158) + "\uD83D\uDE80" + "r"
        val event = Event(
            id = "e".repeat(64),
            pubKey = "a".repeat(64),
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(arrayOf("d", repoId)),
            content = "",
            sig = "0".repeat(128),
        )
        val parsed = assertNotNull(Nip34RepositoryState.parseState(event))
        assertEquals(161, Nip34RepositoryState.summarizeStateFull(event).length)

        val summary = Nip34RepositoryState.summarizeState(event)

        assertEquals("r".repeat(158) + "…", summary)
        assertFalse(summary.any { it.isSurrogate() })
        assertTrue(Nip34RepositoryState.requiresMandatoryRawInspection(event, parsed))
    }

    @Test
    fun `supplementary format codepoints like U+E0061 are escaped injectively while normal emoji pass cleanly`() {
        val owner = NostrSignerInternal(KeyPair())
        val sha = "8".repeat(40)
        val tagSpoofRepo = "repo\uDB40\uDC61" // repo + U+E0061 TAG LATIN SMALL LETTER A
        val vsSuppRef = "refs/heads/main\uDB40\uDD00" // U+E0100 VARIATION SELECTOR-17
        val literalEscapeRepo = "repo\\u{E0061}"
        val loneSurrogateRepo = "repo\uD83D"
        val cleanEmojiRepo = "repo-\uD83D\uDE80" // U+1F680 ROCKET

        assertTrue(BunkerSanitizer.hasControlOrBidi(tagSpoofRepo))
        assertTrue(BunkerSanitizer.hasControlOrBidi("x\uD82F\uDCA0")) // U+1BCA0 Shorthand Format
        assertTrue(BunkerSanitizer.hasControlOrBidi(loneSurrogateRepo))
        assertFalse(BunkerSanitizer.hasControlOrBidi(cleanEmojiRepo))
        assertEquals("repo", BunkerSanitizer.clean(tagSpoofRepo))
        assertEquals(cleanEmojiRepo, BunkerSanitizer.clean(cleanEmojiRepo))

        val spoofEvent = Event(
            id = "f1".padEnd(64, '0'),
            pubKey = owner.pubKey,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", tagSpoofRepo),
                arrayOf("HEAD", "ref: $vsSuppRef"),
                arrayOf(vsSuppRef, sha),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val parsedSpoof = assertNotNull(Nip34RepositoryState.parseState(spoofEvent))
        assertTrue(parsedSpoof.hasUnsafeIdentifiers, "Supplementary tag character U+E0061 must flag unsafe")
        assertTrue(Nip34RepositoryState.requiresMandatoryRawInspection(spoofEvent, parsedSpoof))
        assertEquals("repo\\u{E0061}", parsedSpoof.displayRepoId)
        assertEquals("heads/main\\u{E0100}", parsedSpoof.shortHeadRef)

        val inspection = ProposedEvent.inspect(spoofEvent)
        assertEquals("repo\\u{E0061}", inspection.sanitizedTags[0][1])
        assertEquals("refs/heads/main\\u{E0100}", inspection.sanitizedTags[2][0])

        val literalEvent = Event(
            id = "f2".padEnd(64, '0'),
            pubKey = owner.pubKey,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", literalEscapeRepo),
                arrayOf("refs/heads/main", sha),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val parsedLiteral = assertNotNull(Nip34RepositoryState.parseState(literalEvent))
        assertEquals("repo\\\\u{E0061}", parsedLiteral.displayRepoId)
        assertNotEquals(parsedSpoof.displayRepoId, parsedLiteral.displayRepoId)

        val emojiEvent = Event(
            id = "f3".padEnd(64, '0'),
            pubKey = owner.pubKey,
            createdAt = 500L,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", cleanEmojiRepo),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", sha),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val parsedEmoji = assertNotNull(Nip34RepositoryState.parseState(emojiEvent))
        assertFalse(parsedEmoji.hasUnsafeIdentifiers, "Valid supplementary emoji must not be flagged unsafe")
        assertEquals(cleanEmojiRepo, parsedEmoji.displayRepoId)
        assertFalse(Nip34RepositoryState.requiresMandatoryRawInspection(emojiEvent, parsedEmoji))
    }

    @Test
    fun `unchanged ref match does not suppress direct push warning on changed ref and tracks partial matches`() = runBlocking {
        val repoOwner = NostrSignerInternal(KeyPair())
        val reviewer = NostrSignerInternal(KeyPair())
        val contributor = NostrSignerInternal(KeyPair())
        val attestedTagSha = "1".repeat(40)
        val mainOldSha = "2".repeat(40)
        val mainDirectPushSha = "3".repeat(40)
        val featPrSha = "4".repeat(40)
        val repoId = "civil-ist-repo"
        val repoCoord = "30617:${repoOwner.pubKey}:$repoId"

        val prevState = signedEvent(
            signer = repoOwner,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", repoId),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", mainOldSha),
                arrayOf("refs/tags/v1.0", attestedTagSha),
            ),
            createdAt = 100L,
        )
        val proposedDirectPush = signedEvent(
            signer = repoOwner,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", repoId),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", mainDirectPushSha, mainOldSha),
                arrayOf("refs/tags/v1.0", attestedTagSha),
            ),
            createdAt = 200L,
        )
        val tagAttestation = signedEvent(
            signer = reviewer,
            kind = Nip34RepositoryState.KIND_PR_ATTESTATION,
            tags = arrayOf(
                arrayOf("d", "$repoId#10:$attestedTagSha"),
                arrayOf("repo", repoId),
                arrayOf("pr", "10"),
                arrayOf("commit", attestedTagSha),
                arrayOf("verdict", "approve"),
            ),
            createdAt = 150L,
        )
        val tagPr = signedEvent(
            signer = contributor,
            kind = Nip34RepositoryState.KIND_PR,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("subject", "Old v1.0 release PR"),
                arrayOf("c", attestedTagSha),
            ),
            createdAt = 120L,
        )

        // Case A: local previous state knows refs/tags/v1.0 is UNCHANGED; only main changed (unattested)
        val localPreview = assertNotNull(
            Nip34RepositoryState.buildPreview(
                proposed = proposedDirectPush,
                previousState = prevState,
                repoAnnouncement = null,
            ),
        )
        val enrichedLocal = Nip34ContextLookup.enrichFromRelays(
            preview = localPreview,
            proposedEvent = proposedDirectPush,
            trustedAttestationSigners = setOf(reviewer.pubKey),
            fetchEvents = { _, _ -> listOf(tagAttestation, tagPr) },
        )
        assertFalse(enrichedLocal.lookup.hasAnyMatch, "Unchanged ref must not satisfy lookup.hasAnyMatch")
        assertTrue(enrichedLocal.hasUnmatchedChangedRefs)
        assertEquals(listOf("refs/heads/main"), enrichedLocal.unmatchedChangedRefs.map { it.ref })

        // Case B: previous state was not stored locally, but relay lookup fetched prevState alongside tag PR/attestation
        val noLocalPrevPreview = assertNotNull(
            Nip34RepositoryState.buildPreview(
                proposed = proposedDirectPush,
                previousState = null,
                repoAnnouncement = null,
            ),
        )
        val enrichedViaRelayPrev = Nip34ContextLookup.enrichFromRelays(
            preview = noLocalPrevPreview,
            proposedEvent = proposedDirectPush,
            trustedAttestationSigners = setOf(reviewer.pubKey),
            fetchEvents = { _, _ -> listOf(prevState, tagAttestation, tagPr) },
        )
        assertTrue(enrichedViaRelayPrev.previousStateFound)
        assertFalse(enrichedViaRelayPrev.lookup.hasAnyMatch, "Relay-fetched previous state must exclude unchanged refs from lookup matches")
        assertTrue(enrichedViaRelayPrev.hasUnmatchedChangedRefs)
        assertEquals(listOf("refs/heads/main"), enrichedViaRelayPrev.unmatchedChangedRefs.map { it.ref })

        // Case C: two CHANGED refs — feat matches PR, main is unreviewed direct push
        val mixedProposal = signedEvent(
            signer = repoOwner,
            kind = 30618,
            tags = arrayOf(
                arrayOf("d", repoId),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", mainDirectPushSha, mainOldSha),
                arrayOf("refs/heads/feat", featPrSha),
            ),
            createdAt = 210L,
        )
        val featPr = signedEvent(
            signer = contributor,
            kind = Nip34RepositoryState.KIND_PR,
            tags = arrayOf(
                arrayOf("a", repoCoord),
                arrayOf("subject", "Reviewed feat PR"),
                arrayOf("c", featPrSha),
            ),
            createdAt = 205L,
        )
        val mixedBase = assertNotNull(
            Nip34RepositoryState.buildPreview(
                proposed = mixedProposal,
                previousState = prevState,
                repoAnnouncement = null,
            ),
        )
        val mixedEnriched = Nip34ContextLookup.enrichFromRelays(
            preview = mixedBase,
            proposedEvent = mixedProposal,
            fetchEvents = { _, _ -> listOf(featPr) },
        )
        assertTrue(mixedEnriched.lookup.hasAnyMatch)
        assertTrue(mixedEnriched.hasUnmatchedChangedRefs, "Matched sibling ref must still flag unmatched changed refs")
        assertEquals(listOf("refs/heads/main"), mixedEnriched.unmatchedChangedRefs.map { it.ref })
    }

    @Test
    fun `attestation filter chunks over 8 SHAs, multi-ref requires raw inspection, and empty ancestors flag unverified ancestry`() = runBlocking {
        val owner = NostrSignerInternal(KeyPair())
        val reviewer = NostrSignerInternal(KeyPair())
        val tags = mutableListOf(
            arrayOf("d", "multi-ref-repo"),
            arrayOf("HEAD", "ref: refs/heads/main"),
        )
        val shas = (0 until 10).map { idx ->
            idx.toString(16).repeat(40)
        }
        shas.forEachIndexed { idx, sha ->
            val ref = if (idx == 0) "refs/heads/main" else "refs/heads/branch-$idx"
            tags += arrayOf(ref, sha)
        }
        val manyRefEvent = signedEvent(
            signer = owner,
            kind = 30618,
            tags = tags.toTypedArray(),
            createdAt = 300L,
        )
        val parsedMany = assertNotNull(Nip34RepositoryState.parseState(manyRefEvent))
        assertTrue(
            Nip34RepositoryState.requiresMandatoryRawInspection(manyRefEvent, parsedMany),
            "Multi-ref state events must require raw inspection even when primaryRef summary <= 160 chars",
        )

        val filters = Nip34ContextLookup.buildQueryFilters(
            state = parsedMany,
            trustedAttestationSigners = setOf(reviewer.pubKey),
        )
        val attestationFilters = filters.filter { Nip34RepositoryState.KIND_PR_ATTESTATION in it.kinds.orEmpty() }
        assertEquals(2, attestationFilters.size)
        assertEquals(shas.toSet(), attestationFilters.flatMap { it.tags?.get("commit").orEmpty() }.toSet())

        val prev = Nip34RepositoryState.parseState(
            signedEvent(
                signer = owner,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", "multi-ref-repo"),
                    arrayOf("refs/heads/main", shas[0]),
                    arrayOf("refs/heads/branch-1", shas[1]),
                ),
                createdAt = 200L,
            ),
        )!!
        val next = Nip34RepositoryState.parseState(
            signedEvent(
                signer = owner,
                kind = 30618,
                tags = arrayOf(
                    arrayOf("d", "multi-ref-repo"),
                    arrayOf("refs/heads/main", shas[2]), // omitted ancestors -> unverified ancestry
                    arrayOf("refs/heads/branch-1", shas[3], shas[1]), // valid ancestor
                ),
                createdAt = 300L,
            ),
        )!!
        val diffs = Nip34RepositoryState.diffStates(next, prev).associateBy { it.ref }
        assertEquals(Nip34RepositoryState.RefChangeType.UPDATED, diffs.getValue("refs/heads/main").changeType)
        assertTrue(diffs.getValue("refs/heads/main").hasUnverifiedAncestry)
        assertEquals(Nip34RepositoryState.RefChangeType.UPDATED, diffs.getValue("refs/heads/branch-1").changeType)
        assertFalse(diffs.getValue("refs/heads/branch-1").hasUnverifiedAncestry)
    }
}
