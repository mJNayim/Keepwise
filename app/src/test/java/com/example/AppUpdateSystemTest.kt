package com.example

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.prefs.KeepwisePreferences
import com.example.data.update.AbiSelector
import com.example.data.update.ApkInspector
import com.example.data.update.ApkMetadata
import com.example.data.update.ApkSelectionResult
import com.example.data.update.ChecksumFetchResult
import com.example.data.update.DistributionChannel
import com.example.data.update.DistributionChannelDetector
import com.example.data.update.DownloadResult
import com.example.data.update.GitHubFetchResult
import com.example.data.update.GitHubReleaseAssetDto
import com.example.data.update.GitHubReleaseClient
import com.example.data.update.GitHubReleaseDto
import com.example.data.update.PlayInAppUpdateClient
import com.example.data.update.PlayInstallEvent
import com.example.data.update.PlayUpdateCandidate
import com.example.data.update.ReleaseAsset
import com.example.data.update.ReleaseMetadataClient
import com.example.data.update.SemanticVersion
import com.example.data.update.UpdateCheckResult
import com.example.data.update.UpdateChecker
import com.example.data.update.UpdateConstants
import com.example.data.update.UpdateDownloadManager
import com.example.data.update.UpdateFailureReason
import com.example.data.update.UpdateInstaller
import com.example.data.update.UpdateRepository
import com.example.data.update.UpdateUiState
import com.example.data.update.UpdateUrlValidator
import com.example.data.update.UpdateVerifier
import com.example.data.update.VerificationResult
import com.example.data.update.sha256Hex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdateSystemTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("keepwise-update-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun releaseAssetDto(name: String, tag: String = "v1.5.8", size: Long = 12_000_000L): GitHubReleaseAssetDto =
        GitHubReleaseAssetDto(
            name = name,
            browserDownloadUrl = "https://github.com/mJNayim/Keepwise/releases/download/$tag/$name",
            size = size,
            state = "uploaded"
        )

    private fun standardRelease(
        tag: String = "v1.5.8",
        draft: Boolean = false,
        prerelease: Boolean = false,
        body: String = "Bug fixes",
        includeChecksums: Boolean = true,
        abis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "universal")
    ): GitHubReleaseDto {
        val ver = tag.removePrefix("v")
        val assets = buildList {
            abis.forEach { abi ->
                add(releaseAssetDto("Keepwise-$ver-$abi.apk", tag = tag))
            }
            if (includeChecksums) {
                add(releaseAssetDto(UpdateConstants.CHECKSUMS_ASSET_NAME, tag = tag, size = 300L))
            }
        }
        return GitHubReleaseDto(
            tagName = tag,
            name = "Keepwise $ver",
            body = body,
            draft = draft,
            prerelease = prerelease,
            publishedAt = "2026-12-21T00:00:00Z",
            htmlUrl = "https://github.com/mJNayim/Keepwise/releases/tag/$tag",
            assets = assets
        )
    }

    private fun fakeClient(release: GitHubReleaseDto): ReleaseMetadataClient =
        object : ReleaseMetadataClient {
            override suspend fun fetchLatestRelease(): GitHubFetchResult = GitHubFetchResult.Success(release)
            override suspend fun fetchChecksums(url: String): ChecksumFetchResult =
                ChecksumFetchResult.Failure(UpdateFailureReason.MISSING_CHECKSUM_FILE)
        }

    private fun writeFakeApk(name: String = "keepwise-update.apk", content: ByteArray = "fake-apk-bytes".toByteArray()): Pair<File, String> {
        val file = File(tempDir, name)
        file.writeBytes(content)
        return file to sha256Hex(content)
    }

    private fun fakeInspector(
        packageName: String = UpdateConstants.EXPECTED_PACKAGE_NAME,
        versionCode: Long = 25L,
        versionName: String? = "1.5.8",
        hasMultipleSigners: Boolean = false,
        sha256: List<String> = listOf(UpdateConstants.EXPECTED_APP_SIGNING_SHA256),
        sha1: List<String> = listOf(UpdateConstants.EXPECTED_APP_SIGNING_SHA1)
    ): ApkInspector = object : ApkInspector {
        override fun inspect(apkFile: File): ApkMetadata = ApkMetadata(
            packageName = packageName,
            versionCode = versionCode,
            versionName = versionName,
            hasMultipleSigners = hasMultipleSigners,
            signerCertSha256Hex = sha256,
            signerCertSha1Hex = sha1
        )
    }

    private fun mockHttpClient(handler: (okhttp3.Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    // --- Version detection tests ---

    @Test
    fun `newer version detection uses numeric semver comparison not lexicographical`() = runTest {
        val checker = UpdateChecker(
            releaseClient = fakeClient(standardRelease(tag = "v1.10.0")),
            currentVersionName = "1.9.9",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        )
        val result = checker.checkGitHubForUpdate()
        assertTrue("Expected update available for 1.10.0 > 1.9.9, got $result", result is UpdateCheckResult.GitHubUpdateAvailable)
        val candidate = (result as UpdateCheckResult.GitHubUpdateAvailable).candidate
        assertEquals(SemanticVersion(1, 10, 0), candidate.version)
        assertEquals("Keepwise-1.10.0-arm64-v8a.apk", candidate.apkAsset.name)
    }

    @Test
    fun `current version and older version report up to date`() = runTest {
        val sameChecker = UpdateChecker(
            releaseClient = fakeClient(standardRelease(tag = "v1.5.7")),
            currentVersionName = "1.5.7",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        )
        assertTrue(sameChecker.checkGitHubForUpdate() is UpdateCheckResult.GitHubUpToDate)

        val olderChecker = UpdateChecker(
            releaseClient = fakeClient(standardRelease(tag = "v1.5.6")),
            currentVersionName = "1.5.7",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        )
        assertTrue(olderChecker.checkGitHubForUpdate() is UpdateCheckResult.GitHubUpToDate)
    }

    @Test
    fun `invalid release tag metadata is rejected`() = runTest {
        val badTags = listOf("latest", "v1.5", "1.5.7-beta1", "v01.5.8", "")
        for (tag in badTags) {
            val checker = UpdateChecker(
                releaseClient = fakeClient(standardRelease(tag = tag)),
                currentVersionName = "1.5.7",
                currentVersionCode = 24L,
                supportedAbisProvider = { listOf("arm64-v8a") }
            )
            val result = checker.checkGitHubForUpdate()
            assertTrue("Expected failure for tag '$tag', got $result", result is UpdateCheckResult.Failed)
            assertEquals(UpdateFailureReason.MALFORMED_METADATA, (result as UpdateCheckResult.Failed).reason)
        }
    }

    @Test
    fun `draft and prerelease releases are rejected`() = runTest {
        val draftChecker = UpdateChecker(
            releaseClient = fakeClient(standardRelease(tag = "v1.5.8", draft = true)),
            currentVersionName = "1.5.7",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        )
        val draftResult = draftChecker.checkGitHubForUpdate() as UpdateCheckResult.Failed
        assertEquals(UpdateFailureReason.DRAFT_OR_PRERELEASE, draftResult.reason)

        val preChecker = UpdateChecker(
            releaseClient = fakeClient(standardRelease(tag = "v1.5.8", prerelease = true)),
            currentVersionName = "1.5.7",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        )
        val preResult = preChecker.checkGitHubForUpdate() as UpdateCheckResult.Failed
        assertEquals(UpdateFailureReason.DRAFT_OR_PRERELEASE, preResult.reason)
    }

    // --- ABI selection tests ---

    @Test
    fun `ABI selector prefers arm64 then arm32 then universal and rejects incompatible`() {
        val ver = SemanticVersion(1, 5, 8)
        val allAssets = listOf(
            ReleaseAsset("Keepwise-1.5.8-arm64-v8a.apk", "https://example.com/a", 10),
            ReleaseAsset("Keepwise-1.5.8-armeabi-v7a.apk", "https://example.com/b", 10),
            ReleaseAsset("Keepwise-1.5.8-universal.apk", "https://example.com/c", 10)
        )

        val arm64 = AbiSelector.selectBestApkAsset(ver, allAssets, listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("arm64-v8a", (arm64 as ApkSelectionResult.Selected).abiLabel)

        val arm32 = AbiSelector.selectBestApkAsset(ver, allAssets, listOf("armeabi-v7a", "armeabi"))
        assertEquals("armeabi-v7a", (arm32 as ApkSelectionResult.Selected).abiLabel)

        val x86 = AbiSelector.selectBestApkAsset(ver, allAssets, listOf("x86_64"))
        assertEquals("universal", (x86 as ApkSelectionResult.Selected).abiLabel)

        val onlyArm64 = listOf(allAssets.first())
        val incompatible = AbiSelector.selectBestApkAsset(ver, onlyArm64, listOf("x86_64"))
        assertEquals(UpdateFailureReason.INCOMPATIBLE_ABI, (incompatible as ApkSelectionResult.NotFound).reason)
    }

    @Test
    fun `missing APK asset and missing checksum file are rejected`() = runTest {
        val noApk = UpdateChecker(
            releaseClient = fakeClient(standardRelease(tag = "v1.5.8", abis = emptyList(), includeChecksums = true)),
            currentVersionName = "1.5.7",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        )
        assertEquals(
            UpdateFailureReason.MISSING_APK_ASSET,
            (noApk.checkGitHubForUpdate() as UpdateCheckResult.Failed).reason
        )

        val noChecksums = UpdateChecker(
            releaseClient = fakeClient(standardRelease(tag = "v1.5.8", includeChecksums = false)),
            currentVersionName = "1.5.7",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        )
        assertEquals(
            UpdateFailureReason.MISSING_CHECKSUM_FILE,
            (noChecksums.checkGitHubForUpdate() as UpdateCheckResult.Failed).reason
        )
    }

    // --- Checksum, package, version, and signer verification tests ---

    @Test
    fun `expected app-signing certificate passes full verification`() = runTest {
        val (apk, digest) = writeFakeApk()
        val sums = "$digest  Keepwise-1.5.8-arm64-v8a.apk\n"
        val verifier = UpdateVerifier(
            apkInspector = fakeInspector(),
            installedVersionCode = 24L
        )
        val result = verifier.verifyDownloadedApk(apk, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), sums)
        assertTrue("Expected valid verification, got $result", result is VerificationResult.Valid)
        assertEquals(digest, (result as VerificationResult.Valid).sha256Hex)
        assertTrue(apk.exists())
    }

    @Test
    fun `incorrect checksum fails and deletes APK`() = runTest {
        val (apk, _) = writeFakeApk()
        val wrongDigest = "0".repeat(64)
        val sums = "$wrongDigest  Keepwise-1.5.8-arm64-v8a.apk\n"
        val verifier = UpdateVerifier(apkInspector = fakeInspector(), installedVersionCode = 24L)
        val result = verifier.verifyDownloadedApk(apk, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), sums)
        assertEquals(UpdateFailureReason.CHECKSUM_MISMATCH, (result as VerificationResult.Invalid).reason)
        assertFalse("Failed APK must be deleted", apk.exists())
    }

    @Test
    fun `malformed or conflicting checksum file fails and deletes APK`() = runTest {
        val (apk, digest) = writeFakeApk()
        val conflicting = "$digest  Keepwise-1.5.8-arm64-v8a.apk\n${"a".repeat(64)}  Keepwise-1.5.8-arm64-v8a.apk\n"
        val verifier = UpdateVerifier(apkInspector = fakeInspector(), installedVersionCode = 24L)
        val result = verifier.verifyDownloadedApk(apk, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), conflicting)
        assertEquals(UpdateFailureReason.MALFORMED_CHECKSUM_FILE, (result as VerificationResult.Invalid).reason)
        assertFalse(apk.exists())
    }

    @Test
    fun `APK package mismatch fails and deletes APK`() = runTest {
        val (apk, digest) = writeFakeApk()
        val sums = "$digest  Keepwise-1.5.8-arm64-v8a.apk\n"
        val verifier = UpdateVerifier(
            apkInspector = fakeInspector(packageName = "com.evil.keepwise"),
            installedVersionCode = 24L
        )
        val result = verifier.verifyDownloadedApk(apk, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), sums)
        assertEquals(UpdateFailureReason.PACKAGE_MISMATCH, (result as VerificationResult.Invalid).reason)
        assertFalse(apk.exists())
    }

    @Test
    fun `APK version not newer or mismatched versionName fails and deletes APK`() = runTest {
        val (apk1, digest1) = writeFakeApk("apk1.apk")
        val sums = "$digest1  Keepwise-1.5.8-arm64-v8a.apk\n"
        val staleCode = UpdateVerifier(apkInspector = fakeInspector(versionCode = 24L), installedVersionCode = 24L)
        val r1 = staleCode.verifyDownloadedApk(apk1, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), sums)
        assertEquals(UpdateFailureReason.VERSION_NOT_NEWER, (r1 as VerificationResult.Invalid).reason)
        assertFalse(apk1.exists())

        val (apk2, digest2) = writeFakeApk("apk2.apk")
        val sums2 = "$digest2  Keepwise-1.5.8-arm64-v8a.apk\n"
        val wrongName = UpdateVerifier(
            apkInspector = fakeInspector(versionCode = 25L, versionName = "1.5.9"),
            installedVersionCode = 24L
        )
        val r2 = wrongName.verifyDownloadedApk(apk2, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), sums2)
        assertEquals(UpdateFailureReason.VERSION_NOT_NEWER, (r2 as VerificationResult.Invalid).reason)
        assertFalse(apk2.exists())
    }

    @Test
    fun `debug key, upload key, unknown signer, and multiple signers are all rejected`() = runTest {
        val rejectedSigners = listOf(
            // Debug signer
            Triple("debug.apk", "91bb21abc4d27504082bffe7c5ec5ca5b92c4714f8562c00efdb83dc3bad5501", "11eac77117f35b0800c25d2f48c8dd35d9fc0a28"),
            // Google Play Upload key (MUST be rejected for APKs!)
            Triple("upload.apk", "d9629062a867d09362b12f46898c551fee979022b42779eb36cd51528370e5c5", "8b0516a1ffdf59ab1cdf82a3d69bb982a9502338"),
            // Unknown attacker key
            Triple("unknown.apk", "f".repeat(64), "a".repeat(40))
        )

        for ((name, sha256, sha1) in rejectedSigners) {
            val (apk, digest) = writeFakeApk(name)
            val sums = "$digest  Keepwise-1.5.8-arm64-v8a.apk\n"
            val verifier = UpdateVerifier(
                apkInspector = fakeInspector(sha256 = listOf(sha256), sha1 = listOf(sha1)),
                installedVersionCode = 24L
            )
            val result = verifier.verifyDownloadedApk(apk, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), sums)
            assertEquals("Expected INVALID_SIGNER for $name", UpdateFailureReason.INVALID_SIGNER, (result as VerificationResult.Invalid).reason)
            assertFalse("Rejected APK $name must be deleted", apk.exists())
        }

        val (multiApk, multiDigest) = writeFakeApk("multi.apk")
        val multiSums = "$multiDigest  Keepwise-1.5.8-arm64-v8a.apk\n"
        val multiVerifier = UpdateVerifier(
            apkInspector = fakeInspector(hasMultipleSigners = true),
            installedVersionCode = 24L
        )
        val multiResult = multiVerifier.verifyDownloadedApk(multiApk, "Keepwise-1.5.8-arm64-v8a.apk", SemanticVersion(1, 5, 8), multiSums)
        assertEquals(UpdateFailureReason.INVALID_SIGNER, (multiResult as VerificationResult.Invalid).reason)
        assertFalse(multiApk.exists())
    }

    // --- URL, redirect, download interruption & size limit tests ---

    @Test
    fun `URL validator rejects HTTP, untrusted hosts, userinfo, and non-repo paths`() {
        assertNull(UpdateUrlValidator.validateApiUrl("http://api.github.com/repos/mJNayim/Keepwise/releases/latest"))
        assertNull(UpdateUrlValidator.validateApiUrl("https://api.github.com/repos/evil/Keepwise/releases/latest"))
        assertNull(UpdateUrlValidator.validateApiUrl("https://user:pass@api.github.com/repos/mJNayim/Keepwise/releases/latest"))
        assertNotNull(UpdateUrlValidator.validateApiUrl(UpdateConstants.GITHUB_API_LATEST_URL))

        assertNull(UpdateUrlValidator.validateInitialAssetUrl("http://github.com/mJNayim/Keepwise/releases/download/v1.5.8/a.apk"))
        assertNull(UpdateUrlValidator.validateInitialAssetUrl("https://evil.example/mJNayim/Keepwise/releases/download/v1.5.8/a.apk"))
        assertNull(UpdateUrlValidator.validateInitialAssetUrl("https://github.com/mJNayim/Keepwise/releases/download/../evil.apk"))
        assertNotNull(UpdateUrlValidator.validateInitialAssetUrl("https://github.com/mJNayim/Keepwise/releases/download/v1.5.8/Keepwise-1.5.8-arm64-v8a.apk"))

        val base = UpdateUrlValidator.validateInitialAssetUrl("https://github.com/mJNayim/Keepwise/releases/download/v1.5.8/Keepwise-1.5.8-arm64-v8a.apk")!!
        assertNotNull(UpdateUrlValidator.validateRedirectAssetUrl("https://objects.githubusercontent.com/github-production-release-asset/123?sig=abc", base))
        assertNotNull(UpdateUrlValidator.validateRedirectAssetUrl("https://release-assets.githubusercontent.com/asset/123", base))
        assertNull(UpdateUrlValidator.validateRedirectAssetUrl("https://evil.example/payload.apk", base))
        assertNull(UpdateUrlValidator.validateRedirectAssetUrl("http://objects.githubusercontent.com/payload.apk", base))
    }

    @Test
    fun `GitHub release API rejects redirects`() = runTest {
        val client = GitHubReleaseClient(
            httpClient = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://evil.example/releases/latest")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        )
        val result = client.fetchLatestRelease()
        assertEquals(UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT, (result as GitHubFetchResult.Failure).reason)
    }

    @Test
    fun `download manager handles interrupted download and deletes partial file`() = runTest {
        val manager = UpdateDownloadManager(
            updatesDir = File(tempDir, "dl_interrupted"),
            httpClient = mockHttpClient { req ->
                val failingSource = object : ForwardingSource(Buffer().writeUtf8("partial")) {
                    var delivered = false
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (!delivered) {
                            delivered = true
                            return super.read(sink, byteCount)
                        }
                        throw IOException("Connection reset")
                    }
                }
                val buffered: BufferedSource = failingSource.buffer()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(buffered.asResponseBody("application/octet-stream".toMediaType(), 1024L))
                    .build()
            }
        )

        val result = manager.downloadApk(
            url = "https://github.com/mJNayim/Keepwise/releases/download/v1.5.8/Keepwise-1.5.8-arm64-v8a.apk",
            expectedSizeHint = 1024L,
            onProgress = {}
        )
        assertEquals(UpdateFailureReason.DOWNLOAD_INTERRUPTED, (result as DownloadResult.Failure).reason)
        assertFalse("Partial download must be cleaned up", manager.partFile().exists())
        assertFalse("Ready APK must not exist after interruption", manager.readyApkFile().exists())
    }

    @Test
    fun `download manager rejects oversized payload and untrusted redirect`() = runTest {
        val smallLimitManager = UpdateDownloadManager(
            updatesDir = File(tempDir, "dl_oversized"),
            httpClient = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(2048).toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            },
            maxApkBytes = 512L
        )
        val overRes = smallLimitManager.downloadApk(
            url = "https://github.com/mJNayim/Keepwise/releases/download/v1.5.8/Keepwise-1.5.8-arm64-v8a.apk",
            expectedSizeHint = 100L,
            onProgress = {}
        )
        assertEquals(UpdateFailureReason.DOWNLOAD_TOO_LARGE, (overRes as DownloadResult.Failure).reason)
        assertFalse(smallLimitManager.partFile().exists())
        assertFalse(smallLimitManager.readyApkFile().exists())

        val badRedirectManager = UpdateDownloadManager(
            updatesDir = File(tempDir, "dl_redirect"),
            httpClient = mockHttpClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://attacker.invalid/fake.apk")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        )
        val redirRes = badRedirectManager.downloadApk(
            url = "https://github.com/mJNayim/Keepwise/releases/download/v1.5.8/Keepwise-1.5.8-arm64-v8a.apk",
            expectedSizeHint = 100L,
            onProgress = {}
        )
        assertEquals(UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT, (redirRes as DownloadResult.Failure).reason)
    }

    // --- Play vs GitHub channel routing & repository flow tests ---

    @Test
    fun `distribution channel detector separates Google Play from GitHub installs`() {
        assertEquals(
            DistributionChannel.GOOGLE_PLAY,
            DistributionChannelDetector.fromInstallerPackageName("com.android.vending")
        )
        assertEquals(
            DistributionChannel.GITHUB_APK,
            DistributionChannelDetector.fromInstallerPackageName("com.google.android.packageinstaller")
        )
        assertEquals(
            DistributionChannel.GITHUB_APK,
            DistributionChannelDetector.fromInstallerPackageName(null)
        )
    }

    @Test
    fun `Play channel routes strictly to Play client and never calls GitHub release client`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var githubCalled = false
        var playCalled = false

        try {
            val repo = UpdateRepository(
                context = context,
                preferences = KeepwisePreferences(context),
                currentVersionName = "1.5.7",
                currentVersionCode = 24L,
                channelProvider = { DistributionChannel.GOOGLE_PLAY },
                releaseClient = object : ReleaseMetadataClient {
                    override suspend fun fetchLatestRelease(): GitHubFetchResult {
                        githubCalled = true
                        return GitHubFetchResult.Success(standardRelease())
                    }
                    override suspend fun fetchChecksums(url: String): ChecksumFetchResult =
                        ChecksumFetchResult.Failure(UpdateFailureReason.MISSING_CHECKSUM_FILE)
                },
                updatesDir = File(tempDir, "play_updates"),
                playClient = object : PlayInAppUpdateClient {
                    override suspend fun checkForUpdate(nowMillis: Long): UpdateCheckResult {
                        playCalled = true
                        return UpdateCheckResult.PlayUpdateAvailable(
                            PlayUpdateCandidate(availableVersionCode = 25, flexibleAllowed = true, immediateAllowed = false)
                        )
                    }
                    override fun startFlexibleOrImmediateUpdate(activity: Activity, candidate: PlayUpdateCandidate): Boolean = true
                    override fun completeFlexibleUpdate() {}
                    override fun observeInstallState(listener: (PlayInstallEvent) -> Unit) {}
                    override fun clearInstallStateObserver() {}
                },
                scope = repoScope
            )

            repo.checkForUpdates()
            val finalState = withTimeout(5_000L) {
                repo.state.first { it.status is UpdateUiState.PlayUpdateAvailable }
            }

            assertTrue("Play client must be called for Play installs", playCalled)
            assertFalse("GitHub API must NOT be called for Play installs", githubCalled)
            assertEquals(25, (finalState.status as UpdateUiState.PlayUpdateAvailable).candidate.availableVersionCode)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `download cancellation cleans up temporary files and returns to update available`() = runBlocking {
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val updatesDir = File(tempDir, "cancel_updates")
        val release = standardRelease(tag = "v1.5.8")
        val candidate = (UpdateChecker(
            releaseClient = fakeClient(release),
            currentVersionName = "1.5.7",
            currentVersionCode = 24L,
            supportedAbisProvider = { listOf("arm64-v8a") }
        ).checkGitHubForUpdate() as UpdateCheckResult.GitHubUpdateAvailable).candidate

        try {
            val repo = UpdateRepository(
                context = context,
                preferences = KeepwisePreferences(context),
                currentVersionName = "1.5.7",
                currentVersionCode = 24L,
                channelProvider = { DistributionChannel.GITHUB_APK },
                releaseClient = object : ReleaseMetadataClient {
                    override suspend fun fetchLatestRelease(): GitHubFetchResult = GitHubFetchResult.Success(release)
                    override suspend fun fetchChecksums(url: String): ChecksumFetchResult {
                        kotlinx.coroutines.delay(5_000L)
                        return ChecksumFetchResult.Success("0".repeat(64) + "  Keepwise-1.5.8-arm64-v8a.apk\n")
                    }
                },
                updatesDir = updatesDir,
                scope = repoScope
            )

            repo.startGitHubDownload(candidate)
            withTimeout(2_000L) {
                repo.state.first { it.status is UpdateUiState.Downloading }
            }
            repo.cancelDownload()
            assertTrue(repo.state.value.status is UpdateUiState.GitHubUpdateAvailable)
            assertFalse(File(updatesDir, UpdateConstants.TEMP_PART_FILENAME).exists())
            assertFalse(File(updatesDir, UpdateConstants.READY_APK_FILENAME).exists())
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `installer rejects paths outside private updates directory`() {
        val updatesDir = File(tempDir, "private_updates").apply { mkdirs() }
        val outsideApk = File(tempDir, "outside.apk").apply { writeText("apk") }
        val installer = UpdateInstaller(context, updatesDir)
        // Regardless of permission state on Robolectric, outside path must never be launched.
        val result = installer.launchInstall(outsideApk)
        assertTrue(result !is com.example.data.update.InstallLaunchResult.Launched)
    }
}
