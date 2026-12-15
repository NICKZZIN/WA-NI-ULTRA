package com.wmods.wppenhacer

import android.app.Activity
import com.wmods.wppenhacer.xposed.core.FeatureLoader
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.AlertDialogWpp
import com.wmods.wppenhacer.xposed.utils.Utils
import com.wmods.wppenhacer.xposed.utils.YukiLog
import io.noties.markwon.Markwon
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class UpdateChecker(private val mActivity: Activity) : Runnable {

    data class UpdateResult(
        val versionLabel: String,
        val hash: String,
        val changelog: String,
        val publishedAt: String,
        val downloadUrl: String,
        val releasePageUrl: String,
        val isNewVersion: Boolean
    )

    companion object {
        private const val REPO_SLUG = "NICKZZIN/WA-NI-ULTRA"
        private const val DEFAULT_BRANCH = "master"

        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/$REPO_SLUG/releases/latest"
        private const val LATEST_COMMIT_MASTER_API =
            "https://api.github.com/repos/$REPO_SLUG/commits/$DEFAULT_BRANCH"
        private const val LATEST_COMMIT_MAIN_API =
            "https://api.github.com/repos/$REPO_SLUG/commits/main"

        // Rate-limit-free raw & redirect endpoints (works even when carrier CGNAT hits api.github.com 60 req/hr limit!)
        private const val LATEST_RELEASE_HTML =
            "https://github.com/$REPO_SLUG/releases/latest"
        private const val RAW_BUILD_GRADLE_MASTER =
            "https://raw.githubusercontent.com/$REPO_SLUG/$DEFAULT_BRANCH/app/build.gradle.kts"
        private const val RAW_CHANGELOG_MASTER =
            "https://raw.githubusercontent.com/$REPO_SLUG/$DEFAULT_BRANCH/changelog.txt"

        const val GITHUB_RELEASES_URL = "https://github.com/$REPO_SLUG/releases"
        const val GITHUB_ACTIONS_URL = "https://github.com/$REPO_SLUG/actions"
        const val TELEGRAM_UPDATE_URL = "https://t.me/NickC137"

        private val SEMVER_REGEX = Regex("(\\d+)\\.(\\d+)\\.(\\d+)")
        private val PAREN_HASH_REGEX = Regex("\\(([0-9A-Fa-f]{7,40})\\)")
        private val TAG_HASH_REGEX = Regex("-([0-9A-Fa-f]{7,40})$")
        private val VERSION_CODE_REGEX = Regex("versionCode\\s*=\\s*(\\d+)")
        private val VERSION_NAME_REGEX = Regex("versionName\\s*=\\s*\"([^\"]+)\"")

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        private val noRedirectClient: OkHttpClient by lazy {
            httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        private fun buildGithubRequest(url: String, isApi: Boolean = true): Request =
            Request.Builder()
                .url(url)
                .header("User-Agent", "WA-NI-ULTRA/${BuildConfig.VERSION_CODE}")
                .apply {
                    if (isApi) header("Accept", "application/vnd.github+json")
                }
                .build()

        private fun parseSemver(text: String): IntArray? {
            val m = SEMVER_REGEX.find(text) ?: return null
            return intArrayOf(
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 0,
                m.groupValues[3].toIntOrNull() ?: 0
            )
        }

        private fun extractInstalledHash(versionName: String): String {
            PAREN_HASH_REGEX.find(versionName)?.groupValues?.getOrNull(1)?.let {
                return it.take(8).uppercase(Locale.ROOT)
            }
            TAG_HASH_REGEX.find(versionName)?.groupValues?.getOrNull(1)?.let {
                return it.take(8).uppercase(Locale.ROOT)
            }
            return ""
        }

        private fun compareSemver(a: IntArray, b: IntArray): Int {
            for (i in 0..2) {
                if (a[i] != b[i]) return a[i].compareTo(b[i])
            }
            return 0
        }

        @JvmStatic
        @JvmOverloads
        fun checkLatest(
            currentVersionName: String = BuildConfig.VERSION_NAME,
            installedTimestampMs: Long = 0L,
            currentVersionCode: Int = BuildConfig.VERSION_CODE
        ): UpdateResult? {
            val localVer = parseSemver(currentVersionName)
            val localHash = extractInstalledHash(currentVersionName)

            val releaseCandidate = fetchLatestReleaseCandidate(localVer, localHash, installedTimestampMs)
            // If a published GitHub Release (with direct downloadable .apk!) is ALREADY newer, return it first!
            if (releaseCandidate != null && releaseCandidate.isNewVersion) {
                return releaseCandidate
            }

            // Otherwise ALSO check the `master` branch (commits/master + raw build.gradle.kts) so new versions
            // pushed to GitHub are detected even before a GitHub Release finishes publishing or when API is rate-limited!
            val branchCandidate = fetchBranchCandidate(
                localVer = localVer,
                localHash = localHash,
                localVersionCode = currentVersionCode,
                installedTimestampMs = installedTimestampMs,
                matchingRelease = releaseCandidate
            )
            if (branchCandidate != null && branchCandidate.isNewVersion) {
                return branchCandidate
            }

            return releaseCandidate ?: branchCandidate
        }

        private fun fetchLatestReleaseCandidate(
            localVer: IntArray?,
            localHash: String,
            installedTimestampMs: Long
        ): UpdateResult? {
            // 1A. Official GitHub Releases REST API (includes direct APK asset download URL + body changelog)
            runCatching {
                httpClient.newCall(buildGithubRequest(LATEST_RELEASE_API, isApi = true)).execute().use { response ->
                    if (response.isSuccessful) {
                        val release = JSONObject(response.body.string())
                        val tagName = release.optString("tag_name", "").trim()
                        if (tagName.isNotEmpty()) {
                            val remoteVer = parseSemver(tagName)
                            val remoteHash = TAG_HASH_REGEX.find(tagName)?.groupValues?.getOrNull(1)
                                ?.take(8)?.uppercase(Locale.ROOT).orEmpty()
                            val publishedIso = release.optString("published_at", "")
                            val publishedMs = parseIsoEpochMs(publishedIso)
                            val htmlUrl = release.optString("html_url", GITHUB_RELEASES_URL)
                                .ifBlank { GITHUB_RELEASES_URL }
                            val directApkUrl = pickBestApkAssetUrl(release, htmlUrl)

                            val isNew = isRemoteNewer(
                                localVer = localVer,
                                remoteVer = remoteVer,
                                localHash = localHash,
                                remoteHash = remoteHash,
                                installedTimestampMs = installedTimestampMs,
                                remoteTimestampMs = publishedMs
                            )
                            val label = if (remoteVer != null) {
                                val vStr = remoteVer.joinToString(".")
                                if (remoteHash.isNotEmpty()) "v$vStr ($remoteHash)" else "v$vStr"
                            } else {
                                tagName
                            }
                            return UpdateResult(
                                versionLabel = label,
                                hash = remoteHash.ifEmpty { tagName },
                                changelog = release.optString("body", "").trim().ifEmpty { "Release $tagName" },
                                publishedAt = publishedIso,
                                downloadUrl = directApkUrl,
                                releasePageUrl = htmlUrl,
                                isNewVersion = isNew
                            )
                        }
                    }
                }
            }

            // 1B. Rate-limit-free HTML redirect fallback (`github.com/.../releases/latest` -> `302 .../releases/tag/<tag>`)
            return runCatching {
                noRedirectClient.newCall(buildGithubRequest(LATEST_RELEASE_HTML, isApi = false)).execute().use { resp ->
                    val location = resp.header("Location").orEmpty()
                    val tagName = location.substringAfter("/releases/tag/", "").trim().trimEnd('/')
                    if (tagName.isEmpty()) return@use null
                    val remoteVer = parseSemver(tagName)
                    val remoteHash = TAG_HASH_REGEX.find(tagName)?.groupValues?.getOrNull(1)
                        ?.take(8)?.uppercase(Locale.ROOT).orEmpty()
                    val isNew = isRemoteNewer(
                        localVer = localVer,
                        remoteVer = remoteVer,
                        localHash = localHash,
                        remoteHash = remoteHash,
                        installedTimestampMs = installedTimestampMs,
                        remoteTimestampMs = 0L
                    )
                    val releaseUrl = "https://github.com/$REPO_SLUG/releases/tag/$tagName"
                    val changelogText = fetchRawChangelogOrEmpty().ifEmpty { "Nova versão $tagName disponível no GitHub." }
                    val label = if (remoteVer != null) {
                        val vStr = remoteVer.joinToString(".")
                        if (remoteHash.isNotEmpty()) "v$vStr ($remoteHash)" else "v$vStr"
                    } else {
                        tagName
                    }
                    UpdateResult(
                        versionLabel = label,
                        hash = remoteHash.ifEmpty { tagName },
                        changelog = changelogText,
                        publishedAt = "",
                        downloadUrl = releaseUrl,
                        releasePageUrl = releaseUrl,
                        isNewVersion = isNew
                    )
                }
            }.getOrNull()
        }

        private fun fetchBranchCandidate(
            localVer: IntArray?,
            localHash: String,
            localVersionCode: Int,
            installedTimestampMs: Long,
            matchingRelease: UpdateResult?
        ): UpdateResult? {
            // 2A. Read remote versionCode & versionName directly from raw `master/app/build.gradle.kts` (zero API rate limit!)
            var rawRemoteCode = -1
            var rawRemoteSemver: IntArray? = null
            runCatching {
                httpClient.newCall(buildGithubRequest(RAW_BUILD_GRADLE_MASTER, isApi = false)).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val gradleText = resp.body.string()
                        rawRemoteCode = VERSION_CODE_REGEX.find(gradleText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
                        val vNameRaw = VERSION_NAME_REGEX.find(gradleText)?.groupValues?.getOrNull(1).orEmpty()
                        rawRemoteSemver = parseSemver(vNameRaw)
                    }
                }
            }

            // 2B. Fetch latest commit on `master` (with fallback to `main`)
            var sha8 = ""
            var commitMessage = ""
            var commitIso = ""
            var commitEpochMs = 0L
            for (commitUrl in arrayOf(LATEST_COMMIT_MASTER_API, LATEST_COMMIT_MAIN_API)) {
                val ok = runCatching {
                    httpClient.newCall(buildGithubRequest(commitUrl, isApi = true)).execute().use { resp ->
                        if (!resp.isSuccessful) return@use false
                        val root = JSONObject(resp.body.string())
                        val fullSha = root.optString("sha", "").trim()
                        if (fullSha.length < 7) return@use false
                        sha8 = fullSha.take(8).uppercase(Locale.ROOT)
                        val commitObj = root.optJSONObject("commit")
                        commitMessage = commitObj?.optString("message", "")?.trim().orEmpty()
                        commitIso = commitObj?.optJSONObject("committer")?.optString("date", "").orEmpty()
                        commitEpochMs = parseIsoEpochMs(commitIso)
                        true
                    }
                }.getOrDefault(false)
                if (ok) break
            }

            val effectiveRemoteVer = rawRemoteSemver ?: parseSemver(commitMessage)
            if (effectiveRemoteVer == null && rawRemoteCode <= 0 && sha8.isEmpty()) {
                return null
            }

            val hashMatchesInstalled = sha8.isNotEmpty() && localHash.isNotEmpty() && sha8.equals(localHash, ignoreCase = true)
            val isNewByCode = rawRemoteCode > 0 && localVersionCode > 0 && rawRemoteCode > localVersionCode
            val isNewBySemver = localVer != null && effectiveRemoteVer != null && compareSemver(effectiveRemoteVer, localVer) > 0
            val isNewByCommitOnSameVer = !hashMatchesInstalled &&
                sha8.isNotEmpty() &&
                localHash.isNotEmpty() &&
                localHash != "UNKNOWN" &&
                (effectiveRemoteVer == null || localVer == null || compareSemver(effectiveRemoteVer, localVer) >= 0) &&
                (installedTimestampMs <= 0L || commitEpochMs <= 0L || commitEpochMs > installedTimestampMs + 60_000L)

            val isNew = !hashMatchesInstalled && (isNewByCode || isNewBySemver || isNewByCommitOnSameVer)

            val rawChangelog = fetchRawChangelogOrEmpty()
            val verStr = effectiveRemoteVer?.joinToString(".")
            val label = when {
                verStr != null && sha8.isNotEmpty() -> "v$verStr ($sha8)"
                verStr != null -> "v$verStr"
                sha8.isNotEmpty() -> sha8
                else -> "v$rawRemoteCode"
            }

            // Prefer Releases page if a release exists, or Actions/Releases page when commit is ahead of latest release
            val bestDownloadUrl = if (matchingRelease != null && verStr != null && matchingRelease.versionLabel.contains(verStr)) {
                matchingRelease.downloadUrl
            } else {
                GITHUB_RELEASES_URL
            }

            return UpdateResult(
                versionLabel = label,
                hash = sha8.ifEmpty { label },
                changelog = rawChangelog.ifEmpty { commitMessage.ifEmpty { "Nova atualização $label disponível." } },
                publishedAt = commitIso,
                downloadUrl = bestDownloadUrl,
                releasePageUrl = GITHUB_RELEASES_URL,
                isNewVersion = isNew
            )
        }

        private fun isRemoteNewer(
            localVer: IntArray?,
            remoteVer: IntArray?,
            localHash: String,
            remoteHash: String,
            installedTimestampMs: Long,
            remoteTimestampMs: Long
        ): Boolean {
            if (remoteHash.isNotEmpty() && localHash.isNotEmpty() && remoteHash.equals(localHash, ignoreCase = true)) {
                return false
            }
            if (localVer != null && remoteVer != null) {
                val cmp = compareSemver(remoteVer, localVer)
                if (cmp > 0) return true
                if (cmp < 0) return false
                // Same SemVer (cmp == 0), e.g. hotfix rebuild on same version: newer if hash differs!
                if (remoteHash.isNotEmpty() && localHash.isNotEmpty() && localHash != "UNKNOWN") {
                    if (installedTimestampMs > 0L && remoteTimestampMs > 0L) {
                        return remoteTimestampMs > installedTimestampMs + 60_000L
                    }
                    return true
                }
                return false
            }
            return remoteHash.isNotEmpty() && !remoteHash.equals(localHash, ignoreCase = true)
        }

        private fun pickBestApkAssetUrl(release: JSONObject, fallbackUrl: String): String {
            val assets = release.optJSONArray("assets") ?: return fallbackUrl
            val isBusinessFlavor = BuildConfig.FLAVOR.contains("business", ignoreCase = true)
            var fallbackApk: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val url = asset.optString("browser_download_url", "")
                if (!name.endsWith(".apk", ignoreCase = true) || url.isBlank()) continue
                if (fallbackApk == null) fallbackApk = url
                val isBizAsset = name.contains("Business", ignoreCase = true)
                if (isBusinessFlavor == isBizAsset) {
                    return url
                }
            }
            return fallbackApk ?: fallbackUrl
        }

        private fun fetchRawChangelogOrEmpty(): String = runCatching {
            httpClient.newCall(buildGithubRequest(RAW_CHANGELOG_MASTER, isApi = false)).execute().use { resp ->
                if (resp.isSuccessful) resp.body.string().trim() else ""
            }
        }.getOrDefault("")

        private fun parseIsoEpochMs(iso: String): Long {
            if (iso.isBlank()) return 0L
            return runCatching {
                val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                fmt.parse(iso)?.time ?: 0L
            }.getOrDefault(0L)
        }

        fun resolveInstalledModuleTimestampMs(activity: Activity): Long {
            // Inside WA-NI-ULTRA itself, getPackageInfo succeeds directly.
            // Inside com.whatsapp on Android 11–16, package visibility blocks getPackageInfo(APPLICATION_ID),
            // so we fall back to FeatureLoader.moduleContext.packageCodePath!
            runCatching {
                val pi = activity.packageManager.getPackageInfo(BuildConfig.APPLICATION_ID, 0)
                if (pi.lastUpdateTime > 0L) return pi.lastUpdateTime
            }
            runCatching {
                val apkFile = File(FeatureLoader.moduleContext.packageCodePath)
                if (apkFile.exists() && apkFile.lastModified() > 0L) return apkFile.lastModified()
            }
            return 0L
        }
    }

    override fun run() {
        try {
            // Never abort if PackageManager visibility hides com.wmods.wppenhacer inside WhatsApp on Android 11–16!
            val currentVersion = runCatching {
                mActivity.packageManager.getPackageInfo(BuildConfig.APPLICATION_ID, 0).versionName
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: BuildConfig.VERSION_NAME

            val installedTs = resolveInstalledModuleTimestampMs(mActivity)
            val result = checkLatest(currentVersion, installedTs, BuildConfig.VERSION_CODE) ?: return
            val isIgnored = WppCore.getPrivString("ignored_version", "") == result.hash

            if (result.isNewVersion && !isIgnored) {
                mActivity.runOnUiThread {
                    showUpdateDialog(result)
                }
            }
        } catch (e: Exception) {
            YukiLog.log(e)
        }
    }

    private fun showUpdateDialog(info: UpdateResult) {
        try {
            val markwon = Markwon.create(mActivity)
            val dialog = AlertDialogWpp(mActivity)

            val formattedDate = formatPublishedDate(info.publishedAt)

            val message = buildString {
                append("📦 **Versão:** `").append(info.versionLabel).append("`\n")
                if (formattedDate.isNotEmpty()) {
                    append("📅 **Data:** ").append(formattedDate).append("\n")
                }
                append("\n### Novidades\n\n").append(info.changelog)
            }

            dialog.setTitle(Utils.getString(R.string.update_dialog_title))
            dialog.setMessage(markwon.toMarkdown(message))
            dialog.setNegativeButton(Utils.getString(R.string.update_ignore)) { d, _ ->
                WppCore.setPrivString("ignored_version", info.hash)
                d.dismiss()
            }
            dialog.setPositiveButton(Utils.getString(R.string.update_now)) { d, _ ->
                Utils.openLink(mActivity, info.downloadUrl)
                d.dismiss()
            }
            dialog.show()
        } catch (e: Exception) {
            YukiLog.log(e)
        }
    }

    private fun formatPublishedDate(isoDate: String?): String {
        if (isoDate.isNullOrEmpty()) return ""

        return try {
            val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val date = isoFormat.parse(isoDate)
            if (date != null) {
                val displayFormat = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
                displayFormat.format(date)
            } else ""
        } catch (e: Exception) {
            YukiLog.log(e)
            ""
        }
    }
}
