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
import java.net.URLDecoder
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

        // Rate-limit-free redirect & asset fragment endpoints (fallback when carrier CGNAT hits api.github.com 60 req/hr limit)
        private const val LATEST_RELEASE_HTML =
            "https://github.com/$REPO_SLUG/releases/latest"
        private const val RAW_CHANGELOG_MASTER =
            "https://raw.githubusercontent.com/$REPO_SLUG/$DEFAULT_BRANCH/changelog.txt"

        const val GITHUB_RELEASES_URL = "https://github.com/$REPO_SLUG/releases"
        const val GITHUB_ACTIONS_URL = "https://github.com/$REPO_SLUG/actions"
        const val TELEGRAM_UPDATE_URL = "https://t.me/NickC137"

        private val SEMVER_REGEX = Regex("(\\d+)\\.(\\d+)\\.(\\d+)")
        private val PAREN_HASH_REGEX = Regex("\\(([0-9A-Fa-f]{7,40})\\)")
        private val TAG_HASH_REGEX = Regex("-([0-9A-Fa-f]{7,40})$")
        private val EXPANDED_ASSETS_APK_REGEX =
            Regex("href=\"([^\"]*/releases/download/[^\"]+\\.apk)\"", RegexOption.IGNORE_CASE)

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
            @Suppress("UNUSED_PARAMETER") currentVersionCode: Int = BuildConfig.VERSION_CODE
        ): UpdateResult? {
            val localVer = parseSemver(currentVersionName)
            val localHash = extractInstalledHash(currentVersionName)

            // Strictly check published GitHub Releases that ALREADY have a downloadable .apk asset uploaded.
            // Never read raw master/build.gradle.kts or commits/master so in-progress or failed CI runs never trigger false alerts.
            return fetchLatestReleaseCandidate(
                currentVersionName = currentVersionName,
                localVer = localVer,
                localHash = localHash,
                installedTimestampMs = installedTimestampMs
            )
        }

        private fun upToDateResult(currentVersionName: String, localHash: String): UpdateResult =
            UpdateResult(
                versionLabel = currentVersionName,
                hash = localHash.ifEmpty { currentVersionName },
                changelog = "",
                publishedAt = "",
                downloadUrl = GITHUB_RELEASES_URL,
                releasePageUrl = GITHUB_RELEASES_URL,
                isNewVersion = false
            )

        private fun fetchLatestReleaseCandidate(
            currentVersionName: String,
            localVer: IntArray?,
            localHash: String,
            installedTimestampMs: Long
        ): UpdateResult? {
            // 1A. Official GitHub Releases REST API (verifies non-draft release + uploaded .apk asset)
            runCatching {
                httpClient.newCall(buildGithubRequest(LATEST_RELEASE_API, isApi = true)).execute().use { response ->
                    if (response.code == 404) {
                        // Repo reachable, zero published releases exist -> up to date
                        return upToDateResult(currentVersionName, localHash)
                    }
                    if (response.isSuccessful) {
                        val release = JSONObject(response.body.string())
                        val tagName = release.optString("tag_name", "").trim()
                        val isDraft = release.optBoolean("draft", false)
                        val isPrerelease = release.optBoolean("prerelease", false)
                        val directApkUrl = pickBestApkAssetOrNull(release)

                        // Do NOT notify until the release is published AND its .apk finished uploading!
                        if (tagName.isEmpty() || isDraft || isPrerelease || directApkUrl == null) {
                            return upToDateResult(currentVersionName, localHash)
                        }

                        val remoteVer = parseSemver(tagName)
                        val remoteHash = TAG_HASH_REGEX.find(tagName)?.groupValues?.getOrNull(1)
                            ?.take(8)?.uppercase(Locale.ROOT).orEmpty()
                        val publishedIso = release.optString("published_at", "")
                        val publishedMs = parseIsoEpochMs(publishedIso)
                        val htmlUrl = release.optString("html_url", GITHUB_RELEASES_URL)
                            .ifBlank { GITHUB_RELEASES_URL }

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

            // 1B. Rate-limit-free HTML redirect fallback (`github.com/.../releases/latest` -> `302 .../releases/tag/<tag>`)
            return runCatching {
                noRedirectClient.newCall(buildGithubRequest(LATEST_RELEASE_HTML, isApi = false)).execute().use { resp ->
                    if (resp.code == 200) {
                        // GitHub rendered empty /releases page (no published release exists)
                        return@use upToDateResult(currentVersionName, localHash)
                    }
                    val location = resp.header("Location").orEmpty()
                    val rawTagSegment = location.substringAfter("/releases/tag/", "")
                        .substringBefore("?")
                        .trim()
                        .trimEnd('/')
                    if (rawTagSegment.isEmpty()) return@use null

                    val tagName = runCatching { URLDecoder.decode(rawTagSegment, "UTF-8") }
                        .getOrDefault(rawTagSegment)

                    // Confirm the published release already has at least one uploaded .apk asset!
                    val (assetsReachable, directApkUrl) = fetchApkFromExpandedAssets(rawTagSegment)
                    if (!assetsReachable) return@use null
                    if (directApkUrl == null) {
                        return@use upToDateResult(currentVersionName, localHash)
                    }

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
                    val releaseUrl = "https://github.com/$REPO_SLUG/releases/tag/$rawTagSegment"
                    val label = if (remoteVer != null) {
                        val vStr = remoteVer.joinToString(".")
                        if (remoteHash.isNotEmpty()) "v$vStr ($remoteHash)" else "v$vStr"
                    } else {
                        tagName
                    }
                    val changelogText = fetchMatchingRawChangelogOrEmpty(remoteVer)
                        .ifEmpty { "Nova versão $label pronta para download no GitHub Releases." }

                    UpdateResult(
                        versionLabel = label,
                        hash = remoteHash.ifEmpty { tagName },
                        changelog = changelogText,
                        publishedAt = "",
                        downloadUrl = directApkUrl,
                        releasePageUrl = releaseUrl,
                        isNewVersion = isNew
                    )
                }
            }.getOrNull()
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

        private fun pickBestApkAssetOrNull(release: JSONObject): String? {
            val assets = release.optJSONArray("assets") ?: return null
            val isBusinessFlavor = BuildConfig.FLAVOR.contains("business", ignoreCase = true)
            var fallbackApk: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val url = asset.optString("browser_download_url", "")
                val state = asset.optString("state", "")
                if (!name.endsWith(".apk", ignoreCase = true) || url.isBlank()) continue
                if (state.isNotEmpty() && !state.equals("uploaded", ignoreCase = true)) continue
                if (fallbackApk == null) fallbackApk = url
                val isBizAsset = name.contains("Business", ignoreCase = true)
                if (isBusinessFlavor == isBizAsset) {
                    return url
                }
            }
            return fallbackApk
        }

        private fun fetchApkFromExpandedAssets(rawTagSegment: String): Pair<Boolean, String?> {
            val assetsUrl = "https://github.com/$REPO_SLUG/releases/expanded_assets/$rawTagSegment"
            return runCatching {
                httpClient.newCall(buildGithubRequest(assetsUrl, isApi = false)).execute().use { resp ->
                    if (!resp.isSuccessful) return@use Pair(false, null)
                    val html = resp.body.string()
                    val isBusinessFlavor = BuildConfig.FLAVOR.contains("business", ignoreCase = true)
                    var fallbackApk: String? = null
                    for (match in EXPANDED_ASSETS_APK_REGEX.findAll(html)) {
                        val rawHref = match.groupValues[1].trim()
                        if (rawHref.isEmpty()) continue
                        val fullUrl = if (rawHref.startsWith("http", ignoreCase = true)) {
                            rawHref
                        } else {
                            "https://github.com/${rawHref.trimStart('/')}"
                        }
                        val fileName = fullUrl.substringAfterLast('/')
                        if (fallbackApk == null) fallbackApk = fullUrl
                        val isBizAsset = fileName.contains("Business", ignoreCase = true)
                        if (isBusinessFlavor == isBizAsset) {
                            return@use Pair(true, fullUrl)
                        }
                    }
                    Pair(true, fallbackApk)
                }
            }.getOrDefault(Pair(false, null))
        }

        private fun fetchMatchingRawChangelogOrEmpty(remoteVer: IntArray?): String = runCatching {
            if (remoteVer == null) return@runCatching ""
            val expectedVerStr = remoteVer.joinToString(".")
            httpClient.newCall(buildGithubRequest(RAW_CHANGELOG_MASTER, isApi = false)).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val text = resp.body.string().trim()
                val firstLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
                if (firstLine.contains(expectedVerStr)) text else ""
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
            dialog.setNeutralButton("Ver Release") { d, _ ->
                Utils.openLink(mActivity, info.releasePageUrl)
                d.dismiss()
            }
            dialog.setPositiveButton("Baixar no App") { d, _ ->
                val launched = runCatching {
                    val launchIntent = mActivity.packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
                    if (launchIntent != null) {
                        launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        launchIntent.putExtra("open_update_url", info.downloadUrl)
                        launchIntent.putExtra("open_update_version", info.versionLabel)
                        mActivity.startActivity(launchIntent)
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
                if (!launched) {
                    Utils.openLink(mActivity, info.downloadUrl)
                }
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
