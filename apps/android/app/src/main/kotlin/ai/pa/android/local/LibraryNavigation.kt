package ai.pa.android.local

/** Display-only metadata. Paths remain the identity; no file is moved or rewritten. */
internal data class LibrarySource(
    val path: String,
    val size: Long,
    val content: String = "",
    val todoTitle: String = ""
)

internal data class LibraryDocument(
    val path: String,
    val title: String,
    val summary: String,
    val size: Long,
    val isIndex: Boolean,
    val categoryId: String?,
    val searchableText: String = "",
)

internal data class LibraryCategory(val id: String, val title: String, val description: String)
internal data class LibraryCategoryCard(val category: LibraryCategory, val count: Int)
internal data class LibraryFolder(val path: String, val title: String, val count: Int)
internal data class LibraryFolderContents(
    val folders: List<LibraryFolder>,
    val documents: List<LibraryDocument>,
    val descriptions: List<LibraryDocument>
)

internal val libraryCategories = listOf(
    LibraryCategory("profile", "个人资料", "已确认的个人信息与申请表字段"),
    LibraryCategory("awards", "获奖与佐证", "已确认获奖、日期索引与原始佐证链接"),
    LibraryCategory("life", "生活", "生活记录与日常资料"),
    LibraryCategory("learning", "学习", "学习笔记与知识整理"),
    LibraryCategory("projects", "项目", "项目资料与工作记录"),
    LibraryCategory("todo", "待办", "当前事项与添加/截止/完成日期索引")
)

internal fun libraryCategoryId(path: String): String? {
    val root = path.substringBefore('/')
    return libraryCategories.firstOrNull { it.id == root || "${it.id}.md" == path }?.id
}

internal fun libraryDocument(source: LibrarySource): LibraryDocument {
    // Metadata uses a bounded prefix only. The editor always reads the full original from the store.
    val lines = source.content.take(8192).replace("\r\n", "\n").lineSequence().toList()
    var frontMatter = lines.firstOrNull()?.trim() == "---"
    var fence: String? = null
    val body = mutableListOf<String>()
    lines.forEachIndexed { index, raw ->
        val line = raw.trim()
        when {
            index == 0 && frontMatter -> Unit
            frontMatter -> if(line == "---" || line == "...") frontMatter = false
            line.startsWith("```") || line.startsWith("~~~") -> {
                val marker = line.take(3)
                if(fence == null) fence = marker else if(fence == marker) fence = null
            }
            fence == null -> body.add(line)
        }
    }
    val headingPattern = Regex("^#{1,6}\\s+(.+?)(?:\\s+#+)?$")
    val ignoredTitleHeadings = setOf("来源摘录", "佐证附件", "已更新 / 历史记录")
    val heading = body.indices.firstNotNullOfOrNull { index ->
        val candidate = headingPattern.matchEntire(body[index])?.groupValues?.get(1)?.trim()
            ?: body[index].takeIf { it.isNotBlank() && index < body.lastIndex && Regex("^(=+|-+)\\s*$").matches(body[index + 1]) }
        candidate?.takeUnless { it in ignoredTitleHeadings }
    }
    val fileName = source.path.substringAfterLast('/')
    val stem = fileName.substringBeforeLast('.', fileName)
    val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    val title = source.todoTitle.trim().ifBlank { heading.orEmpty() }.ifBlank {
        when {
            source.path == "profile.md" -> "个人资料"
            uuid.matches(stem) -> "未命名文档"
            else -> stem
        }
    }.replace(Regex("[\\r\\n]+"), " ").take(160)
    val summary = body.asSequence().filterNot { line ->
        LibraryPresentation.isAuxiliaryMetadataLine(line)
    }.map { line ->
        LibraryPresentation.cleanMemoryText(line).removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim()
    }.filter { line ->
        line.isNotBlank() && !headingPattern.matches(line) && line != heading &&
            !Regex("^(=+|-+)\\s*$").matches(line) && !line.startsWith("<!--")
    }.take(3).joinToString(" · ").take(140)
    val searchable = stripMemoryHistory(source.content.take(8192)).trim()
    return LibraryDocument(source.path, title, summary, source.size,
        fileName.equals("index.md", true) || fileName.equals("readme.md", true), libraryCategoryId(source.path), searchable)
}

internal fun libraryCategoryCards(documents: List<LibraryDocument>): List<LibraryCategoryCard> =
    libraryCategories.map { category -> LibraryCategoryCard(category, documents.count { it.categoryId == category.id && !it.isIndex }) }

/** Immediate children only; counts include all descendant content documents, excluding indexes. */
internal fun libraryFolderContents(documents: List<LibraryDocument>, folder: String): LibraryFolderContents {
    val prefix = if(folder.isBlank()) "" else "${folder.trimEnd('/')}/"
    val descendants = documents.filter { it.path.startsWith(prefix) }
    val childPaths = descendants.mapNotNull { document ->
        val relative = document.path.removePrefix(prefix)
        if('/' in relative) prefix + relative.substringBefore('/') else null
    }.distinct().sorted()
    val folders = childPaths.map { path -> LibraryFolder(path,
        if(path == "todo/active") "当前事项" else path.substringAfterLast('/'),
        documents.count { it.path.startsWith("$path/") && !it.isIndex }) }
    val direct = descendants.filter { '/' !in it.path.removePrefix(prefix) }
    // Legacy root-level category documents remain visible without migration.
    val legacy = if(libraryCategories.any { it.id == folder }) documents.filter { it.path == "$folder.md" } else emptyList()
    return LibraryFolderContents(folders, (direct + legacy).filterNot { it.isIndex }.sortedBy { it.title },
        direct.filter { it.isIndex }.sortedBy { it.path })
}
