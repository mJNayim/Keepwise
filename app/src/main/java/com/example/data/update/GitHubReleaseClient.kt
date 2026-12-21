package com.example.data.update

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

sealed interface GitHubFetchResult {
    data class Success(val release: GitHubReleaseDto) : GitHubFetchResult
    data class Failure(val reason: UpdateFailureReason, val detail: String? = null) : GitHubFetchResult
}

sealed interface ChecksumFetchResult {
    data class Success(val rawContent: String) : ChecksumFetchResult
    data class Failure(val reason: UpdateFailureReason, val detail: String? = null) : ChecksumFetchResult
}

interface ReleaseMetadataClient {
    suspend fun fetchLatestRelease(): GitHubFetchResult
    suspend fun fetchChecksums(url: String): ChecksumFetchResult
}

object UpdateUrlValidator {
    fun validateApiUrl(rawUrl: String): HttpUrl? {
        val url = rawUrl.toHttpUrlOrNull() ?: return null
        if (!url.isHttps) return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (url.port != 443) return null
        if (url.host.lowercase() !in UpdateConstants.ALLOWED_API_HOSTS) return null
        if (url.encodedPath != "/repos/${UpdateConstants.GITHUB_OWNER}/${UpdateConstants.GITHUB_REPO}/releases/latest") {
            return null
        }
        return url
    }

    fun validateInitialAssetUrl(rawUrl: String): HttpUrl? {
        val url = rawUrl.toHttpUrlOrNull() ?: return null
        if (!url.isHttps) return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (url.port != 443) return null
        if (url.host.lowercase() !in UpdateConstants.ALLOWED_INITIAL_ASSET_HOSTS) return null
        if (!url.encodedPath.startsWith(UpdateConstants.GITHUB_RELEASE_DOWNLOAD_PREFIX)) return null
        if (url.encodedPath.contains("..") || url.encodedPath.contains("\\")) return null
        return url
    }

    fun validateRedirectAssetUrl(rawUrl: String, baseUrl: HttpUrl): HttpUrl? {
        val resolved = baseUrl.resolve(rawUrl) ?: return null
        if (!resolved.isHttps) return null
        if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) return null
        if (resolved.port != 443) return null
        val host = resolved.host.lowercase()
        if (host !in UpdateConstants.ALLOWED_REDIRECT_ASSET_HOSTS) return null
        if (host == "github.com" && !resolved.encodedPath.startsWith(UpdateConstants.GITHUB_RELEASE_DOWNLOAD_PREFIX)) {
            return null
        }
        if (resolved.encodedPath.contains("..") || resolved.encodedPath.contains("\\")) return null
        return resolved
    }

    fun validateSafeReleasePageUrl(rawUrl: String?): String {
        val url = rawUrl?.toHttpUrlOrNull() ?: return UpdateConstants.GITHUB_RELEASES_PAGE_URL
        if (!url.isHttps) return UpdateConstants.GITHUB_RELEASES_PAGE_URL
        if (url.host.lowercase() != "github.com") return UpdateConstants.GITHUB_RELEASES_PAGE_URL
        if (!url.encodedPath.startsWith("/${UpdateConstants.GITHUB_OWNER}/${UpdateConstants.GITHUB_REPO}/")) {
            return UpdateConstants.GITHUB_RELEASES_PAGE_URL
        }
        return url.toString()
    }
}

class GitHubReleaseClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiUrl: String = UpdateConstants.GITHUB_API_LATEST_URL,
    private val strictHostValidation: Boolean = true
) : ReleaseMetadataClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    override suspend fun fetchLatestRelease(): GitHubFetchResult = withContext(Dispatchers.IO) {
        val validatedUrl = if (strictHostValidation) {
            UpdateUrlValidator.validateApiUrl(apiUrl)
                ?: return@withContext GitHubFetchResult.Failure(
                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                    "Release API URL rejected"
                )
        } else {
            apiUrl.toHttpUrlOrNull()
                ?: return@withContext GitHubFetchResult.Failure(
                    UpdateFailureReason.MALFORMED_METADATA,
                    "Invalid API URL"
                )
        }

        val request = Request.Builder()
            .url(validatedUrl)
            .get()
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "Keepwise-Android/${BuildConfig.VERSION_NAME}")
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> {
                        val bodyBytes = readBoundedBytes(response, UpdateConstants.MAX_API_RESPONSE_BYTES)
                            ?: return@withContext GitHubFetchResult.Failure(
                                UpdateFailureReason.MALFORMED_METADATA,
                                "Release metadata exceeded maximum size"
                            )
                        val bodyText = bodyBytes.toString(Charsets.UTF_8)
                        val parsed = runCatching {
                            json.decodeFromString<GitHubReleaseDto>(bodyText)
                        }.getOrElse { ex ->
                            return@withContext GitHubFetchResult.Failure(
                                UpdateFailureReason.MALFORMED_METADATA,
                                ex.message
                            )
                        }
                        GitHubFetchResult.Success(parsed)
                    }
                    301, 302, 303, 307, 308 -> GitHubFetchResult.Failure(
                        UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                        "Unexpected redirect (HTTP ${response.code}) from release API"
                    )
                    404 -> GitHubFetchResult.Failure(
                        UpdateFailureReason.NO_PUBLISHED_RELEASE,
                        "HTTP 404"
                    )
                    403, 429 -> GitHubFetchResult.Failure(
                        UpdateFailureReason.RATE_LIMITED,
                        "HTTP ${response.code}"
                    )
                    else -> GitHubFetchResult.Failure(
                        UpdateFailureReason.NETWORK_ERROR,
                        "HTTP ${response.code}"
                    )
                }
            }
        } catch (ex: SocketTimeoutException) {
            GitHubFetchResult.Failure(UpdateFailureReason.TIMEOUT, ex.message)
        } catch (ex: InterruptedIOException) {
            GitHubFetchResult.Failure(UpdateFailureReason.TIMEOUT, ex.message)
        } catch (ex: IOException) {
            GitHubFetchResult.Failure(UpdateFailureReason.NETWORK_ERROR, ex.message)
        }
    }

    override suspend fun fetchChecksums(url: String): ChecksumFetchResult = withContext(Dispatchers.IO) {
        val initialUrl = if (strictHostValidation) {
            UpdateUrlValidator.validateInitialAssetUrl(url)
                ?: return@withContext ChecksumFetchResult.Failure(
                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                    "Checksum asset URL rejected"
                )
        } else {
            url.toHttpUrlOrNull()
                ?: return@withContext ChecksumFetchResult.Failure(
                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                    "Invalid checksum URL"
                )
        }

        try {
            var currentUrl = initialUrl
            var redirects = 0
            while (redirects <= UpdateConstants.MAX_DOWNLOAD_REDIRECTS) {
                val request = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", "Keepwise-Android/${BuildConfig.VERSION_NAME}")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    when (response.code) {
                        200 -> {
                            val bytes = readBoundedBytes(response, UpdateConstants.MAX_CHECKSUM_FILE_BYTES)
                                ?: return@withContext ChecksumFetchResult.Failure(
                                    UpdateFailureReason.MALFORMED_CHECKSUM_FILE,
                                    "Checksum file exceeded maximum allowed size"
                                )
                            return@withContext ChecksumFetchResult.Success(bytes.toString(Charsets.UTF_8))
                        }
                        301, 302, 303, 307, 308 -> {
                            if (redirects >= UpdateConstants.MAX_DOWNLOAD_REDIRECTS) {
                                return@withContext ChecksumFetchResult.Failure(
                                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                    "Too many redirects while fetching checksums"
                                )
                            }
                            val location = response.header("Location")
                                ?: return@withContext ChecksumFetchResult.Failure(
                                    UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                    "Redirect missing Location header"
                                )
                            val nextUrl = if (strictHostValidation) {
                                UpdateUrlValidator.validateRedirectAssetUrl(location, currentUrl)
                                    ?: return@withContext ChecksumFetchResult.Failure(
                                        UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                        "Redirect host or scheme rejected"
                                    )
                            } else {
                                currentUrl.resolve(location)
                                    ?: return@withContext ChecksumFetchResult.Failure(
                                        UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                                        "Invalid redirect Location"
                                    )
                            }
                            currentUrl = nextUrl
                            redirects++
                        }
                        404 -> return@withContext ChecksumFetchResult.Failure(
                            UpdateFailureReason.MISSING_CHECKSUM_FILE,
                            "HTTP 404"
                        )
                        403, 429 -> return@withContext ChecksumFetchResult.Failure(
                            UpdateFailureReason.RATE_LIMITED,
                            "HTTP ${response.code}"
                        )
                        else -> return@withContext ChecksumFetchResult.Failure(
                            UpdateFailureReason.NETWORK_ERROR,
                            "HTTP ${response.code}"
                        )
                    }
                }
            }
            ChecksumFetchResult.Failure(
                UpdateFailureReason.UNTRUSTED_URL_OR_REDIRECT,
                "Too many redirects while fetching checksums"
            )
        } catch (ex: SocketTimeoutException) {
            ChecksumFetchResult.Failure(UpdateFailureReason.TIMEOUT, ex.message)
        } catch (ex: InterruptedIOException) {
            ChecksumFetchResult.Failure(UpdateFailureReason.TIMEOUT, ex.message)
        } catch (ex: IOException) {
            ChecksumFetchResult.Failure(UpdateFailureReason.NETWORK_ERROR, ex.message)
        }
    }

    private fun readBoundedBytes(response: Response, maxBytes: Long): ByteArray? {
        val body = response.body ?: return null
        val declaredLength = body.contentLength()
        if (declaredLength > maxBytes) return null
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var totalRead = 0L
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                totalRead += read
                if (totalRead > maxBytes) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
