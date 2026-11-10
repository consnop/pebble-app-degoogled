package coredevices.pebble.firmware

import com.anopticlabs.gravel.firmware.FirmwareBuildChoicesResult
import com.anopticlabs.gravel.firmware.PebbleOsChangelogListSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.rebble.libpebblecommon.connection.FirmwareUpdateCheckResult
import io.rebble.libpebblecommon.metadata.WatchHardwarePlatform.CORE_OBELIX_PVT
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pins the fork's patched-firmware feed: consnop/PebbleOS attaches `firmware-feed.json` to each
 * release, and its tags are `<upstream tag>-consnop-<patch id>`, which compare equal to the upstream
 * version, so a different build of the running version is offered but the running build never is.
 */
class GithubReleasesPatchedTest {

    private val board = "obelix_pvt"
    private val sha = "c".repeat(64)

    private fun feed(
        tag: String,
        boards: List<String> = listOf(board),
        name: (String) -> String = { "normal_${it}_$tag.pbz" },
        version: Int = 1,
        size: Long = 100,
        sha256: String = sha,
    ): String {
        val builds = boards.joinToString(",") {
            """"$it":{"name":"${name(it)}","size":$size,"sha256":"$sha256"}"""
        }
        return """{"version":$version,"tag":"$tag","published_at":"2026-11-10T12:00:00Z","builds":{$builds}}"""
    }

    // Served as GitHub serves release downloads: application/octet-stream, after a redirect the
    // client follows.
    private class Feed(body: String, status: HttpStatusCode = HttpStatusCode.OK) {
        val requests = mutableListOf<HttpRequestData>()
        val client = HttpClient(MockEngine { request ->
            requests += request
            check(request.url.toString() == FEED_URL) { "unexpected request to ${request.url}" }
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/octet-stream"))
        }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        val checker = GithubReleases(client, FirmwareArtifactExpectations(), PebbleOsChangelogListSource(client))
    }

    private suspend fun check(running: String, body: String, isRecovery: Boolean = false) =
        Feed(body).checker.getLatestPatchedFirmware(testWatchInfo(CORE_OBELIX_PVT, running, isRecovery))

    @Test
    fun offersThePatchedBuildOfTheRunningStockVersion() = runTest {
        val update = assertIs<FirmwareUpdateCheckResult.FoundUpdate>(check("v4.45.0", feed("v4.45.0-consnop-bbbbbbbb")))
        assertEquals(
            "https://github.com/consnop/PebbleOS/releases/download/v4.45.0-consnop-bbbbbbbb/normal_${board}_v4.45.0-consnop-bbbbbbbb.pbz",
            update.url,
        )
    }

    @Test
    fun neverReoffersTheRunningBuild() = runTest {
        assertEquals(
            FirmwareUpdateCheckResult.FoundNoUpdate,
            check("v4.45.0-consnop-bbbbbbbb", feed("v4.45.0-consnop-bbbbbbbb")),
        )
    }

    @Test
    fun offersANewerBuildOfTheRunningVersion() = runTest {
        assertIs<FirmwareUpdateCheckResult.FoundUpdate>(check("v4.45.0-consnop-aaaaaaaa", feed("v4.45.0-consnop-bbbbbbbb")))
    }

    @Test
    fun offersAHigherVersion() = runTest {
        assertIs<FirmwareUpdateCheckResult.FoundUpdate>(check("v4.45.0-consnop-aaaaaaaa", feed("v4.46.0-consnop-cccccccc")))
    }

    @Test
    fun offersNothingOlderThanTheRunningVersion() = runTest {
        assertEquals(FirmwareUpdateCheckResult.FoundNoUpdate, check("v4.46.0", feed("v4.45.0-consnop-bbbbbbbb")))
    }

    @Test
    fun recoveryAlwaysGetsTheLatestBuild() = runTest {
        assertIs<FirmwareUpdateCheckResult.FoundUpdate>(check("v4.9.142", feed("v4.45.0-consnop-bbbbbbbb"), isRecovery = true))
    }

    @Test
    fun aFeedWithoutThisBoardOffersNothing() = runTest {
        assertEquals(
            FirmwareUpdateCheckResult.FoundNoUpdate,
            check("v4.45.0", feed("v4.46.0-consnop-cccccccc", boards = listOf("asterix"))),
        )
    }

    @Test
    fun unverifiableBuildsAreNotOffered() = runTest {
        val tag = "v4.46.0-consnop-cccccccc"
        for (body in listOf(
            feed(tag, sha256 = "not-a-digest"),
            feed(tag, size = 0),
            feed(tag, name = { "../elsewhere.pbz" }),
            feed(tag, version = 2),
            feed("v4.46.0/../../x-consnop-cccccccc"),
        )) {
            assertEquals(FirmwareUpdateCheckResult.FoundNoUpdate, check("v4.45.0", body), body)
        }
    }

    @Test
    fun aMissingOrMalformedFeedFailsTheCheck() = runTest {
        assertIs<FirmwareUpdateCheckResult.UpdateCheckFailed>(
            Feed("Not Found", HttpStatusCode.NotFound).checker.getLatestPatchedFirmware(testWatchInfo(CORE_OBELIX_PVT, "v4.45.0")),
        )
        assertIs<FirmwareUpdateCheckResult.UpdateCheckFailed>(check("v4.45.0", "{\"version\":"))
    }

    @Test
    fun recordsTheFeedsDigestAndSizeForTheInstaller() = runTest {
        val expectations = FirmwareArtifactExpectations()
        val feed = Feed(feed("v4.45.0-consnop-bbbbbbbb"))
        val checker = GithubReleases(feed.client, expectations, PebbleOsChangelogListSource(feed.client))
        val update = assertIs<FirmwareUpdateCheckResult.FoundUpdate>(
            checker.getLatestPatchedFirmware(testWatchInfo(CORE_OBELIX_PVT, "v4.45.0")),
        )
        val expected = expectations.lookup(update.url)
        assertEquals(sha, expected?.sha256Hex)
        assertEquals(100L, expected?.sizeBytes)
    }

    @Test
    fun onlyTheFeedIsAsked() = runTest {
        val feed = Feed(feed("v4.45.0-consnop-bbbbbbbb"))
        feed.checker.getLatestPatchedFirmware(testWatchInfo(CORE_OBELIX_PVT, "v4.45.0"))
        assertEquals(listOf(FEED_URL), feed.requests.map { it.url.toString() })
    }

    @Test
    fun thePickerOffersOnlyThePatchedBuild() = runTest {
        val feed = Feed(feed("v4.46.0-consnop-cccccccc"))
        val choices = assertIs<FirmwareBuildChoicesResult.Success>(
            feed.checker.getBuildChoices(testWatchInfo(CORE_OBELIX_PVT, "v4.45.0")),
        )
        val choice = choices.builds.single()
        assertTrue(choice.isRecommended, "the only build must be preselected")
        assertTrue(choice.update.url.endsWith("/v4.46.0-consnop-cccccccc/normal_${board}_v4.46.0-consnop-cccccccc.pbz"))
        assertEquals(listOf(FEED_URL), feed.requests.map { it.url.toString() }, "the picker must not ask the REST API")
    }

    @Test
    fun thePickerShowsNothingNewerAndFeedFailures() = runTest {
        assertEquals(
            emptyList(),
            assertIs<FirmwareBuildChoicesResult.Success>(
                Feed(feed("v4.45.0-consnop-bbbbbbbb")).checker.getBuildChoices(testWatchInfo(CORE_OBELIX_PVT, "v4.45.0-consnop-bbbbbbbb")),
            ).builds,
        )
        assertIs<FirmwareBuildChoicesResult.Failed>(
            Feed("Not Found", HttpStatusCode.NotFound).checker.getBuildChoices(testWatchInfo(CORE_OBELIX_PVT, "v4.45.0")),
        )
    }

    private companion object {
        const val FEED_URL = "https://github.com/consnop/PebbleOS/releases/latest/download/firmware-feed.json"
    }
}
