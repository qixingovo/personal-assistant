package ai.pa.android.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Safe, read-only GitHub SKILL.md importer:
 * - Supports `owner/repo`, `github.com/owner/repo`, `github.com/owner/repo/tree/<ref>/<dir>`,
 *   `github.com/owner/repo/blob/<ref>/<path>`, `raw.githubusercontent.com/...`, and direct `.md` URLs.
 * - Downloads Markdown text only (<= 64 KiB); never downloads or executes scripts/binaries on Android.
 */
internal sealed class GitHubSkillTarget {
    data class DirectFile(
        val rawUrl: String,
        val repoLabel: String,
        val pathHint: String,
        val fallbackApiUrl: String? = null,
    ) : GitHubSkillTarget()

    data class RepoTree(
        val owner: String,
        val repo: String,
        val branch: String? = null,
        val subPath: String = "",
    ) : GitHubSkillTarget()
}

internal data class GitHubSkillCandidate(
    val path: String,
    val nameHint: String,
    val rawUrl: String,
    val repoLabel: String,
    val fallbackApiUrl: String? = null,
)

internal data class ParsedSkillMarkdown(
    val name: String,
    val description: String,
    val instruction: String,
)

internal object GitHubSkillImporter {
    private const val MAX_SKILL_BYTES = 64 * 1024
    private const val MAX_DISCOVER_CANDIDATES = 40
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val SHORTHAND_RE = Regex("^([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\\.git)?/?$")
    private val GITHUB_URL_RE = Regex(
        "^https?://(?:www\\.)?github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\\.git)?(?:/(tree|blob)/([^/]+)(?:/(.*))?)?/?$",
        RegexOption.IGNORE_CASE,
    )
    private val RAW_GITHUB_RE = Regex(
        "^https?://raw\\.githubusercontent\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/([^/]+)/(.+)$",
        RegexOption.IGNORE_CASE,
    )

    fun parseTarget(rawInput: String): GitHubSkillTarget? {
        val input = rawInput.trim().removeSuffix("/")
        if (input.isBlank()) return null

        RAW_GITHUB_RE.matchEntire(input)?.let { m ->
            val owner = m.groupValues[1]
            val repo = m.groupValues[2]
            val branch = m.groupValues[3]
            val path = m.groupValues[4].trimStart('/')
            return GitHubSkillTarget.DirectFile(
                rawUrl = input,
                repoLabel = "$owner/$repo",
                pathHint = path,
                fallbackApiUrl = buildContentsApiUrl(owner, repo, path, branch),
            )
        }

        GITHUB_URL_RE.matchEntire(input)?.let { m ->
            val owner = m.groupValues[1]
            val repo = m.groupValues[2]
            val kind = m.groupValues[3].lowercase()
            val branch = m.groupValues[4].ifBlank { null }
            val subPath = m.groupValues[5].trim('/')
            return if (kind == "blob" && branch != null && subPath.isNotBlank()) {
                GitHubSkillTarget.DirectFile(
                    rawUrl = buildRawUrl(owner, repo, branch, subPath),
                    repoLabel = "$owner/$repo",
                    pathHint = subPath,
                    fallbackApiUrl = buildContentsApiUrl(owner, repo, subPath, branch),
                )
            } else {
                GitHubSkillTarget.RepoTree(owner = owner, repo = repo, branch = branch, subPath = subPath)
            }
        }

        val normalizedShorthand = input
            .removePrefix("github.com/")
            .removePrefix("www.github.com/")
        SHORTHAND_RE.matchEntire(normalizedShorthand)?.let { m ->
            return GitHubSkillTarget.RepoTree(owner = m.groupValues[1], repo = m.groupValues[2])
        }

        if ((input.startsWith("https://") || input.startsWith("http://")) && input.lowercase().endsWith(".md")) {
            val host = input.substringAfter("://").substringBefore('/')
            val fileName = input.substringAfterLast('/')
            return GitHubSkillTarget.DirectFile(rawUrl = input, repoLabel = host, pathHint = fileName)
        }

        return null
    }

    /** Detects explicit chat commands asking the agent to download/import skills from a GitHub repo/URL. */
    fun extractChatImportRequest(message: String): String? {
        val clean = message.trim()
        if (clean.length < 8) return null
        val wantsImport = Regex("下载|导入|安装|拉取|添加|同步|获取").containsMatchIn(clean)
        val mentionsSkill = Regex("skill|技能", RegexOption.IGNORE_CASE).containsMatchIn(clean)
        if (!wantsImport || !mentionsSkill) return null

        val urlMatch = Regex("https?://[^\\s\\u4e00-\\u9fa5，,。）)》>\"']+").find(clean)?.value
            ?.trimEnd('.', ',', ';', ')', ']', '。', '，')
        if (urlMatch != null && parseTarget(urlMatch) != null) return urlMatch

        val bareGh = Regex("(?:www\\.)?github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:/(?:tree|blob)/[^\\s\\u4e00-\\u9fa5，,。）)]+)?", RegexOption.IGNORE_CASE)
            .find(clean)?.value
        if (bareGh != null) return "https://$bareGh"

        return null
    }

    fun parseSkillMarkdown(rawMarkdown: String, fallbackName: String): ParsedSkillMarkdown {
        val normalized = rawMarkdown.replace("\r\n", "\n").trim()
        var fmName = ""
        var fmDesc = ""
        var body = normalized

        if (normalized.startsWith("---\n") || normalized == "---") {
            val closeIdx = normalized.indexOf("\n---", startIndex = 3)
            if (closeIdx > 3) {
                val fmBlock = normalized.substring(4, closeIdx)
                body = normalized.substring(closeIdx + 4).trim()
                val parsed = parseSimpleYamlFrontmatter(fmBlock)
                fmName = parsed["name"].orEmpty().trim()
                fmDesc = parsed["description"].orEmpty().trim()
            }
        }

        val headingName = body.lines().firstOrNull { it.trim().startsWith("# ") }
            ?.trim()?.removePrefix("# ")?.trim().orEmpty()
        val finalName = fmName.ifBlank { headingName }.ifBlank { fallbackName }.ifBlank { "GitHub 技能" }.take(40)

        val firstPara = body.lines()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("```") && !it.startsWith("---") }
            .orEmpty()
            .replace(Regex("[*_`\\[\\]]"), "")
        val finalDesc = fmDesc.ifBlank { firstPara }.ifBlank { "从 GitHub 导入的技能说明" }.take(120)

        val cleanInstruction = body.ifBlank { finalDesc }.take(2400)
        return ParsedSkillMarkdown(
            name = finalName,
            description = finalDesc,
            instruction = cleanInstruction,
        )
    }

    private fun parseSimpleYamlFrontmatter(block: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val lines = block.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val m = Regex("^([A-Za-z0-9_-]+)\\s*:\\s*(.*)$").matchEntire(line)
            if (m != null) {
                val key = m.groupValues[1].lowercase()
                val rawVal = m.groupValues[2].trim()
                if (rawVal == "|" || rawVal == ">" || rawVal == "|-" || rawVal == ">-") {
                    val buf = mutableListOf<String>()
                    i++
                    while (i < lines.size && (lines[i].startsWith(" ") || lines[i].startsWith("\t") || lines[i].isBlank())) {
                        buf += lines[i].trim()
                        i++
                    }
                    out[key] = buf.filter { it.isNotBlank() }.joinToString(" ")
                    continue
                } else {
                    out[key] = rawVal.trim().removeSurrounding("\"").removeSurrounding("'")
                }
            }
            i++
        }
        return out
    }

    private fun buildRawUrl(owner: String, repo: String, branch: String, path: String): String {
        val encodedPath = path.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        val encodedBranch = URLEncoder.encode(branch, "UTF-8").replace("+", "%20")
        return "https://raw.githubusercontent.com/$owner/$repo/$encodedBranch/$encodedPath"
    }

    private fun buildContentsApiUrl(owner: String, repo: String, path: String, branch: String): String {
        val encodedPath = path.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        val encodedBranch = URLEncoder.encode(branch, "UTF-8").replace("+", "%20")
        return "https://api.github.com/repos/$owner/$repo/contents/$encodedPath?ref=$encodedBranch"
    }

    private fun nameHintFromPath(path: String): String {
        val clean = path.trim('/')
        val parts = clean.split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return "skill"
        val last = parts.last()
        return if (last.equals("SKILL.md", ignoreCase = true) && parts.size >= 2) {
            parts[parts.size - 2]
        } else {
            last.removeSuffix(".md").removeSuffix(".MD")
        }
    }

    private suspend fun httpGetText(url: String, token: String, accept: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "PersonalAssistantAndroid/0.13.0")
            .header("Accept", accept)
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer ${token.trim()}") }
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val bodyBytes = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) {
                val errHint = bodyBytes.toString(Charsets.UTF_8).take(140)
                if (resp.code == 403 && errHint.contains("rate limit", ignoreCase = true)) {
                    error("GitHub API 触发匿名限流，请稍后再试或在下方填写 GitHub Token。")
                }
                if (resp.code == 404) {
                    error("未找到目标仓库、分支或文件（HTTP 404），请确认仓库公开且地址正确。")
                }
                error("请求 GitHub 失败（HTTP ${resp.code}）")
            }
            if (bodyBytes.size > MAX_SKILL_BYTES * 8) {
                // Allow large tree JSON responses up to 512 KiB
                bodyBytes.copyOf(MAX_SKILL_BYTES * 8).toString(Charsets.UTF_8)
            } else {
                bodyBytes.toString(Charsets.UTF_8)
            }
        }
    }

    suspend fun discover(rawInput: String, token: String = ""): List<GitHubSkillCandidate> {
        val target = parseTarget(rawInput)
            ?: error("无法识别 GitHub 地址，请输入如 owner/repo、https://github.com/owner/repo 或 SKILL.md 链接。")
        return when (target) {
            is GitHubSkillTarget.DirectFile -> listOf(
                GitHubSkillCandidate(
                    path = target.pathHint,
                    nameHint = nameHintFromPath(target.pathHint),
                    rawUrl = target.rawUrl,
                    repoLabel = target.repoLabel,
                    fallbackApiUrl = target.fallbackApiUrl,
                ),
            )
            is GitHubSkillTarget.RepoTree -> discoverRepoTree(target, token)
        }
    }

    private suspend fun discoverRepoTree(target: GitHubSkillTarget.RepoTree, token: String): List<GitHubSkillCandidate> {
        val branch = target.branch ?: runCatching {
            val metaText = httpGetText(
                "https://api.github.com/repos/${target.owner}/${target.repo}",
                token,
                "application/vnd.github+json",
            )
            val obj = json.parseToJsonElement(metaText) as? JsonObject
            obj?.str("default_branch")?.ifBlank { null }
        }.getOrNull() ?: "main"

        val treeUrl = "https://api.github.com/repos/${target.owner}/${target.repo}/git/trees/${URLEncoder.encode(branch, "UTF-8")}?recursive=1"
        val treeText = httpGetText(treeUrl, token, "application/vnd.github+json")
        val treeObj = json.parseToJsonElement(treeText) as? JsonObject
            ?: error("GitHub 目录树响应格式异常")
        val items = (treeObj["tree"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

        val prefix = target.subPath.trim('/')
        val scopedBlobs = items.filter { el ->
            el.str("type") == "blob" && el.str("path").let { p ->
                prefix.isEmpty() || p.equals(prefix, ignoreCase = true) || p.startsWith("$prefix/", ignoreCase = true)
            }
        }.map { it.str("path") }

        val skillMdPaths = scopedBlobs.filter { p ->
            val file = p.substringAfterLast('/')
            file.equals("SKILL.md", ignoreCase = true)
        }

        val selectedPaths = if (skillMdPaths.isNotEmpty()) {
            skillMdPaths
        } else {
            scopedBlobs.filter { p ->
                val lower = p.lowercase()
                lower.endsWith(".md") &&
                    !lower.endsWith("/readme.md") &&
                    lower != "readme.md" &&
                    (lower.contains("skills/") || prefix.isNotEmpty())
            }
        }

        if (selectedPaths.isEmpty()) {
            error("仓库 ${target.owner}/${target.repo} 中未发现 SKILL.md 或技能 Markdown 文件。")
        }

        val repoLabel = "${target.owner}/${target.repo}"
        return selectedPaths.take(MAX_DISCOVER_CANDIDATES).map { path ->
            GitHubSkillCandidate(
                path = path,
                nameHint = nameHintFromPath(path),
                rawUrl = buildRawUrl(target.owner, target.repo, branch, path),
                repoLabel = repoLabel,
                fallbackApiUrl = buildContentsApiUrl(target.owner, target.repo, path, branch),
            )
        }
    }

    suspend fun downloadSkill(candidate: GitHubSkillCandidate, token: String = ""): AssistantSkill {
        val rawText = try {
            httpGetText(candidate.rawUrl, token, "text/plain, text/markdown;q=0.9, */*;q=0.1")
        } catch (primaryErr: Exception) {
            val fallback = candidate.fallbackApiUrl ?: throw primaryErr
            httpGetText(fallback, token, "application/vnd.github.raw+json")
        }
        val trimmed = rawText.take(MAX_SKILL_BYTES)
        if (trimmed.trimStart().startsWith("<!DOCTYPE html", ignoreCase = true) ||
            trimmed.trimStart().startsWith("<html", ignoreCase = true)
        ) {
            error("下载到的内容是网页而非 Markdown 技能文件，请确认链接指向原始文件或仓库。")
        }
        val parsed = parseSkillMarkdown(trimmed, candidate.nameHint)
        return AssistantSkill(
            id = "gh_${UUID.randomUUID().toString().take(8)}",
            name = parsed.name,
            icon = "📦",
            description = parsed.description,
            instruction = parsed.instruction,
            enabled = true,
            builtIn = false,
            sourceRepo = candidate.repoLabel,
            sourceUrl = candidate.rawUrl,
        )
    }
}
