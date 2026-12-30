package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.EvidenceReviewReader
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.SourceVersion
import foundry.domainlayer.publishing.application.port.out.RecentTitleReader
import foundry.domainlayer.publishing.application.port.out.ScriptFactsReader
import foundry.domainlayer.publishing.domain.model.LinkedText
import foundry.domainlayer.publishing.domain.model.MetadataError
import foundry.domainlayer.publishing.domain.model.MetadataProblem
import foundry.domainlayer.publishing.domain.model.PublicationMetadata
import foundry.domainlayer.publishing.domain.model.RecentTitle
import foundry.domainlayer.publishing.domain.model.ScriptFacts
import foundry.domainlayer.publishing.domain.model.ScriptScope
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ValidatePublicationMetadataTest {
    @Test
    fun `exact script facts with authoritative or independent direct reviews pass`() {
        val fixture = Fixture()
        val result = fixture.validator().validate(fixture.scope, fixture.input, fixture.now)
        assertTrue(result.errors.isEmpty(), result.errors.toString())
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `an absent or mismatched claim pack or script cannot authorize metadata`() {
        val fixture = Fixture()
        val research = fixture.scope.research
        val otherResearch = listOf(
            research.copy(channelId = UUID.randomUUID()),
            research.copy(topicId = UUID.randomUUID()),
            research.copy(researchRevision = research.researchRevision + 1),
        )
        val wrongPacks = otherResearch.map { ClaimPack(it, fixture.pack.claims) } + listOf(null)
        wrongPacks.forEach { pack ->
            val result = fixture.validator(pack = pack).validate(fixture.scope, fixture.input, fixture.now)
            assertTrue(result.errors.isNotEmpty(), "Claim pack scope: ${pack?.revision}")
        }
        val wrongScripts = otherResearch.map { fixture.script.copy(scope = fixture.scope.copy(research = it)) } +
            fixture.script.copy(scope = fixture.scope.copy(revisionId = UUID.randomUUID())) + listOf(null)
        wrongScripts.forEach { script ->
            val result = fixture.validator(script = script).validate(fixture.scope, fixture.input, fixture.now)
            assertTrue(result.errors.isNotEmpty(), "Script scope: ${script?.scope}")
        }
    }

    @Test
    fun `text and claim version must match the same reviewed script fact`() {
        val fixture = Fixture()
        val first = fixture.input.titles.first()
        val second = fixture.input.titles[1]
        val description = fixture.input.description.single()
        val swapped = listOf(first.copy(text = second.text), second.copy(text = first.text), fixture.input.titles[2])
        val wrongVersion = listOf(first.copy(version = first.version + 1)) + fixture.input.titles.drop(1)
        val invalid = listOf(
            fixture.input.copy(titles = swapped),
            fixture.input.copy(titles = wrongVersion),
            fixture.input.copy(description = listOf(description.copy(text = "${description.text} Sources also predict heavy rain."))),
            fixture.input.copy(description = listOf(description.copy(claimId = UUID.randomUUID()))),
        )
        invalid.forEach { input ->
            val result = fixture.validator().validate(fixture.scope, input, fixture.now)
            assertTrue(result.errors.isNotEmpty(), "Unsupported title or description claim: $input")
        }

        val subject = fixture.pack.claims.last().subject
        val wrongScriptSubjects = listOf(
            fixture.script.subjects - subject,
            fixture.script.subjects - subject + subject.copy(statement = "${subject.statement}."),
            fixture.script.subjects - subject + subject.copy(version = subject.version + 1),
        )
        wrongScriptSubjects.forEach { subjects ->
            val validator = fixture.validator(script = fixture.script.copy(subjects = subjects))
            assertTrue(validator.validate(fixture.scope, fixture.input, fixture.now).errors.isNotEmpty())
        }
    }

    @Test
    fun `unavailable stale contradicted partial or unreviewed evidence blocks metadata`() {
        val fixture = Fixture()
        val invalidReviews = mapOf(
            "missing" to null,
            "expired" to fixture.titleReview(expiresAt = fixture.now),
            "superseded" to fixture.titleReview(superseded = true),
            "contradicted" to fixture.titleReview(finding = EvidenceFinding.REFUTES),
            "partial" to fixture.titleReview(finding = EvidenceFinding.PARTIAL),
            "unchecked" to fixture.titleReview(finding = EvidenceFinding.UNCHECKED),
            "rights unconfirmed" to fixture.titleReview(rightsConfirmed = false),
            "locator unconfirmed" to fixture.titleReview(locatorConfirmed = false),
            "reviewed under another research revision" to fixture.titleReview(
                research = fixture.scope.research.copy(researchRevision = fixture.scope.research.researchRevision + 1),
            ),
        )
        invalidReviews.forEach { (case, review) ->
            val records = listOfNotNull(review) + fixture.reviews.drop(1)
            val result = fixture.validator(reviewRecords = records).validate(fixture.scope, fixture.input, fixture.now)
            assertEquals(setOf(MetadataProblem("/titles/0", MetadataError.UNVERIFIED_CLAIM)), result.errors, case)
        }
    }

    @Test
    fun `selecting only supporting sources cannot hide a contrary review`() {
        val fixture = Fixture()
        val firstClaim = fixture.pack.claims.first()
        val url = checkNotNull(WebUrl.parse("https://example.org/refutation"))
        val refutation = ClaimEvidence(UUID.randomUUID(), "conclusion", EvidenceRelation.REFUTES, url.value)
        val pack = ClaimPack(
            fixture.scope.research,
            listOf(Claim(firstClaim.subject, firstClaim.evidence + refutation)) + fixture.pack.claims.drop(1),
        )
        val review = SourceReview(
            fixture.scope.research,
            EvidenceKey(firstClaim.subject, refutation.sourceVersionId, refutation.locator),
            SourceVersion(PageProvider.HTTP, url, UUID.randomUUID(), false),
            locatorConfirmed = true,
            rightsConfirmed = true,
            expiresAt = null,
            finding = EvidenceFinding.REFUTES,
        )
        val validator = fixture.validator(pack = pack, reviewRecords = fixture.reviews + review)
        val result = validator.validate(fixture.scope, fixture.input, fixture.now)
        assertEquals(setOf(MetadataProblem("/titles/0", MetadataError.UNVERIFIED_CLAIM)), result.errors)
    }

    @Test
    fun `source links must include the canonical reviewed URL`() {
        val fixture = Fixture()
        val claim = fixture.pack.claims.first()
        val evidence = claim.evidence.single()
        val invalid = mapOf(
            null to MetadataProblem("/sourceVersionIds", MetadataError.SOURCE_URL_REQUIRED),
            "https://example.org/wrong-url" to MetadataProblem("/titles/0", MetadataError.UNVERIFIED_CLAIM),
        )
        invalid.forEach { (url, problem) ->
            val updated = ClaimEvidence(evidence.sourceVersionId, evidence.locator, evidence.relation, url)
            val pack = ClaimPack(
                fixture.scope.research,
                listOf(Claim(claim.subject, listOf(updated))) + fixture.pack.claims.drop(1),
            )
            val result = fixture.validator(pack = pack).validate(fixture.scope, fixture.input, fixture.now)
            assertTrue(problem in result.errors, result.errors.toString())
        }
    }

    @Test
    fun `a reviewed URL with a query is rejected for publication`() {
        val fixture = Fixture(firstSourceUrl = "https://example.org/evidence-1?token=placeholder")
        val result = fixture.validator().validate(fixture.scope, fixture.input, fixture.now)
        assertTrue(result.errors.any { it.path == "/sourceVersionIds" }, result.errors.toString())
    }

    @Test
    fun `source IDs must name exactly the distinct sources supporting the linked facts`() {
        val fixture = Fixture()
        val ids = fixture.input.sourceVersionIds
        val invalid = mapOf(
            "duplicate" to (ids + ids.first()),
            "unknown" to (ids + UUID.randomUUID()),
            "missing title source" to ids.drop(1),
            "missing independently reviewed description source" to ids.dropLast(1),
            "omitted" to emptyList(),
        )
        invalid.forEach { (case, sourceIds) ->
            val input = fixture.input.copy(sourceVersionIds = sourceIds)
            val result = fixture.validator().validate(fixture.scope, input, fixture.now)
            assertTrue(result.errors.isNotEmpty(), case)
        }
    }

    @Test
    fun `three distinct titles are required and title length counts Unicode code points`() {
        val longest = "빙점 " + "😀".repeat(97)
        val atLimit = Fixture(titleTexts = listOf(longest, "Ice melts when heated", "눈"))
        val result = atLimit.validator().validate(atLimit.scope, atLimit.input, atLimit.now)
        assertTrue(result.errors.isEmpty(), result.errors.toString())

        val aboveLimit = Fixture(titleTexts = listOf(longest + "😀", "Ice melts when heated", "눈"))
        assertTrue(aboveLimit.validator().validate(aboveLimit.scope, aboveLimit.input, aboveLimit.now).errors.isNotEmpty())

        val variants = listOf("ＩＣＥ MELTS WHEN HEATED", "Ice\u200B melts\u200B when heated")
        variants.forEach { variant ->
            val fixture = Fixture(titleTexts = listOf("Ice melts when heated!", variant, "Water can evaporate"))
            val duplicate = fixture.validator().validate(fixture.scope, fixture.input, fixture.now)
            assertEquals(setOf(MetadataProblem("/titles/1", MetadataError.DUPLICATE)), duplicate.errors)
        }

        val fixture = Fixture()
        val titles = fixture.input.titles
        listOf(titles.dropLast(1), titles + fixture.input.description.single()).forEach { invalidTitles ->
            val input = fixture.input.copy(titles = invalidTitles)
            assertTrue(fixture.validator().validate(fixture.scope, input, fixture.now).errors.isNotEmpty())
        }
    }

    @Test
    fun `description must contain a linked line and fit the final UTF-8 byte limit`() {
        val overhead = Fixture()
        val suffix = "\n\n${overhead.input.hashtags.joinToString(" ")}\n\n${overhead.urls.joinToString("\n")}"
        val available = 5000 - suffix.toByteArray(Charsets.UTF_8).size
        val firstLine = "한".repeat(available / 6)
        val remaining = available - firstLine.toByteArray(Charsets.UTF_8).size - 1
        val secondLine = "글".repeat(remaining / 3) + "a".repeat(remaining % 3)
        val exact = Fixture(descriptionTexts = listOf(firstLine, secondLine))
        val passes = exact.validator().validate(exact.scope, exact.input, exact.now)
        assertTrue(passes.errors.isEmpty(), passes.errors.toString())

        val tooLong = Fixture(descriptionTexts = listOf(firstLine, secondLine + "a"))
        assertTrue(tooLong.validator().validate(tooLong.scope, tooLong.input, tooLong.now).errors.isNotEmpty())

        val missing = overhead.input.copy(description = emptyList())
        assertTrue(overhead.validator().validate(overhead.scope, missing, overhead.now).errors.isNotEmpty())
    }

    @Test
    fun `hashtags are optional and bounded with case-insensitive uniqueness`() {
        val fixture = Fixture()
        val sixtyTags = (1..60).map { "#자료_$it" }
        val reviewed = sixtyTags.toSet() + setOf("#extra", "#Facts", "#facts")
        val validator = fixture.validator(script = fixture.script.copy(reviewedHashtags = reviewed))
        listOf(emptyList(), sixtyTags).forEach { hashtags ->
            val result = validator.validate(fixture.scope, fixture.input.copy(hashtags = hashtags), fixture.now)
            assertTrue(result.errors.isEmpty(), result.errors.toString())
        }

        val invalid = listOf(
            sixtyTags + "#extra",
            listOf("#Facts", "#facts"),
            listOf("missing_prefix"),
            listOf("#"),
            listOf("#two words"),
            listOf("#two-words"),
        )
        invalid.forEach { hashtags ->
            val result = validator.validate(fixture.scope, fixture.input.copy(hashtags = hashtags), fixture.now)
            assertTrue(result.errors.isNotEmpty(), "Invalid hashtags: $hashtags")
        }
    }

    @Test
    fun `an unreviewed factual hashtag cannot accompany supported metadata`() {
        val fixture = Fixture()
        val input = fixture.input.copy(hashtags = fixture.input.hashtags + "#WaterCuresCancer")
        val result = fixture.validator().validate(fixture.scope, input, fixture.now)
        assertTrue(result.errors.any { it.path == "/hashtags/1" }, result.errors.toString())
    }

    @Test
    fun `normalized or near recent titles in the same channel produce warnings`() {
        val fixture = Fixture()
        val channelId = fixture.scope.research.channelId
        val otherChannel = RecentTitle(UUID.randomUUID(), fixture.input.titles[1].text)
        val histories = listOf("WATER FREEZES AT ZERO DEGREES!", "Water freezes at zero degree")
        histories.forEach { recent ->
            val validator = fixture.validator(recentTitles = listOf(RecentTitle(channelId, recent), otherChannel))
            val result = validator.validate(fixture.scope, fixture.input, fixture.now)
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(setOf("/titles/0"), result.warnings)
        }
        val result = fixture.validator(recentTitles = listOf(otherChannel)).validate(fixture.scope, fixture.input, fixture.now)
        assertTrue(result.errors.isEmpty(), result.errors.toString())
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `spacing punctuation and small phrase changes warn once per candidate without blocking`() {
        val fixture = Fixture(titleTexts = listOf("바닷물이 짠 이유는 무엇일까?", "물이 얼면 부피가 늘어나는 이유", "여름철 구름의 종류"))
        val recent = listOf(
            "바닷물이…짠 이유는, 무엇일까!",
            "물이 얼면 부피가 커지는 이유",
            "물이 얼면 부피가 더 늘어나는 이유",
            "여름철 바다에 안개가 끼는 이유",
        ).map { RecentTitle(fixture.scope.research.channelId, it) }
        for (history in listOf(recent, recent.reversed(), recent.take(2))) {
            val result = fixture.validator(recentTitles = history).validate(fixture.scope, fixture.input, fixture.now)
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(setOf("/titles/0", "/titles/1"), result.warnings)
        }
    }

    @Test
    fun `a shared phrase or short title edit is insufficient and empty history is silent`() {
        val fixture = Fixture(titleTexts = listOf("바닷물이 짠 이유", "빙하의 색", "구름의 종류"))
        val recent = listOf("바닷물이 파랗게 보이는 이유", "빙하의 빛", "구름의 생성 과정")
            .map { RecentTitle(fixture.scope.research.channelId, it) }
        for (history in listOf(recent, emptyList())) {
            val result = fixture.validator(recentTitles = history).validate(fixture.scope, fixture.input, fixture.now)
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertTrue(result.warnings.isEmpty(), result.warnings.toString())
        }
    }

    @Test
    fun `a matching recent title cannot downgrade a blocking evidence error`() {
        val fixture = Fixture()
        val recent = RecentTitle(fixture.scope.research.channelId, fixture.input.titles.first().text)
        val validator = fixture.validator(reviewRecords = fixture.reviews.drop(1), recentTitles = listOf(recent))
        val result = validator.validate(fixture.scope, fixture.input, fixture.now)
        assertEquals(setOf(MetadataProblem("/titles/0", MetadataError.UNVERIFIED_CLAIM)), result.errors)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `two edits in eight code points warn but three do not`() {
        val fixture = Fixture(titleTexts = listOf("바닷물이짠이유🌊", "구름이생기는이유", "물의순환과정"))
        val recent = listOf("바닷물이짠까닭🌊", "구름이생긴이유🌧", "물의자연순환과정")
            .map { RecentTitle(fixture.scope.research.channelId, it) }
        val result = fixture.validator(recentTitles = recent).validate(fixture.scope, fixture.input, fixture.now)
        assertTrue(result.errors.isEmpty(), result.errors.toString())
        assertEquals(setOf("/titles/0", "/titles/2"), result.warnings)
    }

    private class Fixture(
        titleTexts: List<String> = listOf("Water freezes at zero degrees", "Ice melts when heated", "Water can evaporate"),
        descriptionTexts: List<String> = listOf("Clouds consist of droplets or ice crystals."),
        firstSourceUrl: String = "https://example.org/evidence-1",
    ) {
        val now: Instant = Instant.parse("2026-12-30T00:00:00Z")
        val scope = ScriptScope(ResearchRevision(UUID.randomUUID(), UUID.randomUUID(), 1), UUID.randomUUID())
        val urls = listOf(firstSourceUrl) + (2..4).map { "https://example.org/evidence-$it" }
        private val sourceIds = urls.map { UUID.randomUUID() }
        private val sourceVersions = sourceIds.zip(urls.map { url ->
            SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse(url)), UUID.randomUUID(), false)
        }).toMap()
        private val titles = titleTexts.mapIndexed { index, title -> claim(title, listOf(if (index == 0) 0 else 1)) }
        private val descriptions = descriptionTexts.map { claim(it, listOf(2, 3)) }
        val pack = ClaimPack(scope.research, titles + descriptions)
        private val hashtags = listOf("#자료_1")
        val script = ScriptFacts(scope, pack.claims.map { it.subject }.toSet(), reviewedHashtags = hashtags.toSet())
        val input = PublicationMetadata(titles.map { it.link() }, descriptions.map { it.link() }, hashtags, sourceIds)
        val reviews: List<SourceReview> = pack.claims.flatMap { claim ->
            claim.evidence.map { item ->
                SourceReview(
                    scope.research,
                    EvidenceKey(claim.subject, item.sourceVersionId, item.locator),
                    sourceVersions.getValue(item.sourceVersionId),
                    locatorConfirmed = true,
                    rightsConfirmed = true,
                    expiresAt = now.plusSeconds(1),
                    finding = if (claim in titles) EvidenceFinding.AUTHORITATIVE else EvidenceFinding.DIRECT,
                )
            }
        }

        fun validator(
            pack: ClaimPack? = this.pack,
            script: ScriptFacts? = this.script,
            reviewRecords: List<SourceReview> = reviews,
            recentTitles: List<RecentTitle> = emptyList(),
        ) = ValidatePublicationMetadata(
            ClaimPackReader { pack },
            EvidenceReviewReader { _, keys -> reviewRecords.filter { it.key in keys } },
            ScriptFactsReader { script },
            RecentTitleReader { recentTitles },
        )

        fun titleReview(
            research: ResearchRevision = scope.research,
            finding: EvidenceFinding = EvidenceFinding.AUTHORITATIVE,
            expiresAt: Instant = now.plusSeconds(1),
            superseded: Boolean = false,
            rightsConfirmed: Boolean = true,
            locatorConfirmed: Boolean = true,
        ): SourceReview {
            val review = reviews.first()
            return SourceReview(
                research, review.key, review.source.copy(superseded = superseded),
                locatorConfirmed, rightsConfirmed, expiresAt, finding,
            )
        }

        private fun claim(statement: String, sources: List<Int>): Claim {
            val subject = ClaimSubject(UUID.randomUUID(), 2, statement, "Water and its phases", ClaimType.FACT)
            return Claim(subject, sources.map { index ->
                ClaimEvidence(sourceIds[index], "section 1", EvidenceRelation.SUPPORTS, urls[index])
            })
        }

        private fun Claim.link() = LinkedText(subject.statement, subject.claimId, subject.version)
    }
}
