package com.az.notes.data.storage

import com.az.notes.domain.markdown.PreviewExtractor
import com.az.notes.domain.model.FileNode
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 全局搜索命中：
 * - [snippet] 为正文命中位置的上下文片段（null = 仅文件名命中）；
 * - [rank] 为排序权重：0 = 标题前缀命中、1 = 标题包含、2 = 正文命中；
 * - [ranges] 为命中区间（相对 [snippet]；仅文件名命中时相对文件名），供列表底色高亮。
 */
data class SearchHit(
    val node: FileNode,
    val snippet: String? = null,
    val rank: Int = 2,
    val ranges: List<IntRange> = emptyList(),
    /** 命中的查询词（仅多词检索填充，按查询词顺序） */
    val matchedTerms: List<String> = emptyList(),
    /** 相关度得分（仅多词检索填充，越高越相关） */
    val score: Int = 0
)

/**
 * Vault 文件存储仓库（§4.1 / §2.1）。
 *
 * 直接用 `java.io.File` API（MANAGE_EXTERNAL_STORAGE 已授权），
 * 扫描 / 读写性能与桌面 Obsidian 一致。所有耗时方法均为 `suspend`，
 * 由调用方在 `Dispatchers.IO` 上执行。
 */
@Singleton
class VaultRepository @Inject constructor() {

    companion object {
        /** 忽略的配置目录（§1.1） */
        private val IGNORED_DIRS = setOf(".obsidian", ".trash", ".git")

        /**
         * 数据安全红线：本应用持有“所有文件访问”权限，
         * 破坏性操作（删除 / 重命名 / 新建）绝不允许触碰以下系统与存储根路径。
         */
        private val PROTECTED_PATHS = setOf(
            "/", "/sdcard", "/mnt", "/storage", "/storage/emulated",
            "/system", "/data", "/vendor", "/proc", "/sys"
        )

        private val MARKDOWN_EXT = setOf("md", "markdown", "mdown", "mkd")
        private val ATTACHMENT_EXT = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp",
            "pdf", "mp3", "mp4", "mov", "webm", "avif"
        )

        /**
         * 位图图片扩展名（可参与导入压缩）。不含 svg / gif / webp / avif / heic：
         * 前三个重编码会丢动画或矢量信息，heic 交系统解码不可靠，均按原样复制。
         */
        private val BITMAP_IMAGE_EXT = setOf("png", "jpg", "jpeg", "bmp")

        /** 可作为「图片」导入的扩展名（含位图与常见网络图）。 */
        private val IMAGE_EXT = setOf(
            "png", "jpg", "jpeg", "bmp", "gif", "webp", "avif", "svg", "heic", "heif"
        )

        /** 笔记旁的规范附件夹名（与 Obsidian 常见附件目录惯例一致）。 */
        const val ATTACHMENT_DIR = "assets"

        /**
         * 列表展示层面额外隐藏的目录（笔记列表 / 搜索 / 移动目标不显示）：
         * 附件夹 [ATTACHMENT_DIR] 的内容改由图库菜单浏览。仅影响展示，
         * 附件引用扫描（AttachmentRepository）与同步（按用户忽略规则）不受影响。
         */
        private val LIST_HIDDEN_DIRS = IGNORED_DIRS + ATTACHMENT_DIR

        /** 日期变量：`$...$` 包裹的片段（内容按 SimpleDateFormat 语法解析）。 */
        private val DATE_VAR = Regex("\\$([^$]+)\\$")

        /** 正文搜索 / 附件引用扫描：超过该大小的文件跳过正文匹配（仅参与文件名匹配）。 */
        const val CONTENT_SEARCH_MAX_BYTES = 262_144L

        /**
         * 链接 / 标签索引的解析预算（与搜索上限刻意分开）：
         * 搜索可以跳过超大文件，但索引不能——否则大笔记的双链 / 标签会"忽有忽无"。
         * 该上限与 dirty 状态无关，超限的笔记始终不参与索引（结果稳定可预期）。
         */
        const val INDEX_MAX_BYTES = 4L * 1024 * 1024

        /** 残留临时文件清理阀值：超过该年龄的 `.tmp` / `.bak` 才删除，避开并发写盘。 */
        private const val STALE_TEMP_MS = 60_000L

        /** 大文件索引缓存：覆盖整个索引预算（4MB × 2 篇上上限 ≈ 8MB），超出就弃。 */
        private const val INDEX_CACHE_MAX_BYTES = INDEX_MAX_BYTES
        private const val INDEX_CACHE_ENTRIES = 2

        /** 正文搜索缓存上限：超过后整体清空，控制内存占用。 */
        private const val CONTENT_CACHE_LIMIT = 512

        /** 片段压缩用的连续空白。 */
        private val WHITESPACE_RUN = Regex("\\s+")

        /** 多词检索的候选词分隔符：空白 / 中英文逗号 / 分号 / 顿号。 */
        private val QUERY_TERM_SEPARATORS = Regex("[\\s,，;；、]+")

        /** 命中片段的前后取字符数。 */
        private const val SNIPPET_BEFORE = 30
        private const val SNIPPET_AFTER = 50

        /** 文件名（不含扩展）对应的 Markdown 判断 */
        fun isMarkdownName(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in MARKDOWN_EXT

        fun isAttachmentName(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in ATTACHMENT_EXT

        /** 是否可导入的图片（含不可压缩的矢量/动图格式）。 */
        fun isImageName(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in IMAGE_EXT

        /** 是否为可重编码压缩的位图图片。 */
        fun isBitmapImageName(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in BITMAP_IMAGE_EXT

        /** 清洗用户输入的文件 / 文件夹名：过滤路径分隔符与非法字符；空或 '.' 开头返回 null。 */
        fun sanitizeEntryName(input: String): String? = input.trim()
            .filterNot { it in "\\/:*?\"<>|" }
            .trim()
            .takeIf { it.isNotEmpty() && !it.startsWith(".") }

        /** 笔记名补全 .md 后缀（已带 Markdown 扩展则保留）。 */
        fun ensureMarkdownName(name: String): String =
            if (isMarkdownName(name)) name else "$name.md"

        /**
         * 解析新建笔记名：仅 `$...$` 包裹的片段按 Android/Java 的 SimpleDateFormat
         * 语法用当前时间格式化（如 `日记$yyyyMMdd$` → `日记20261005`）。
         * 其余字符（含普通英文字母）一律原样保留；片段模式非法时保留原样（含 `$`），
         * 便于用户在列表中直接看出写错了变量。
         */
        fun resolveDateName(pattern: String): String =
            DATE_VAR.replace(pattern) { match ->
                runCatching {
                    SimpleDateFormat(match.groupValues[1], Locale.getDefault()).format(Date())
                }.getOrDefault(match.value)
            }

        /**
         * 敏感路径护栏：delete / rename / createFile 等破坏性操作前的最后一道防线。
         * 命中系统目录、外部存储根或其祖先路径时返回 false（禁止操作）。
         */
        fun isSafeTarget(path: String): Boolean {
            val abs = File(path).absolutePath
            if (abs.isBlank() || abs == "/") return false
            if (abs in PROTECTED_PATHS) return false
            val segments = abs.split('/').filter { it.isNotEmpty() }
            if (segments.size < 3) return false
            val storageRoot = runCatching {
                android.os.Environment.getExternalStorageDirectory().absolutePath
            }.getOrNull()
            if (storageRoot != null && (abs == storageRoot || storageRoot.startsWith("$abs/"))) return false
            return true
        }
    }

    /** 校验目录存在且可读。 */
    fun isValidVault(path: String): Boolean {
        val dir = File(path)
        return dir.exists() && dir.isDirectory && dir.canRead()
    }

    /**
     * 递归扫描 Vault，产出扁平化的 [FileNode] 列表（含 depth）。
     * 目录在前、按名称排序；排除 [IGNORED_DIRS]。
     */
    fun scanTree(rootPath: String): List<FileNode> {
        val root = File(rootPath)
        if (!root.isDirectory) return emptyList()
        val out = ArrayList<FileNode>()
        walk(root, root.absolutePath, depth = 0, out)
        return out
    }

    private fun walk(dir: File, rootPath: String, depth: Int, out: MutableList<FileNode>) {
        val children = dir.listFiles() ?: return
        val sorted = children.sortedWith(
            compareByDescending<File> { it.isDirectory }
                .thenBy { it.name.lowercase() }
        )
        for (f in sorted) {
            if (f.isDirectory && f.name in IGNORED_DIRS) continue
            val relative = relativize(rootPath, f.absolutePath)
            out += toNode(f, relative, rootPath, depth)
            if (f.isDirectory) {
                walk(f, rootPath, depth + 1, out)
            }
        }
    }

    private fun toNode(f: File, relative: String, rootPath: String, depth: Int): FileNode {
        return FileNode(
            relativePath = relative,
            absolutePath = f.absolutePath,
            name = f.name,
            isDirectory = f.isDirectory,
            size = if (f.isDirectory) 0L else f.length(),
            lastModified = f.lastModified(),
            depth = depth,
            isMarkdown = !f.isDirectory && isMarkdownName(f.name),
            isAttachment = !f.isDirectory && isAttachmentName(f.name)
        )
    }

    /**
     * 单层列出目录内容（主页笔记列表）：仅返回子目录与 Markdown 笔记，
     * 过滤名称以 '.' 开头的隐藏文件/文件夹（含 [IGNORED_DIRS]）。
     * [rootPath] 用于计算相对路径；排序由调用方按用户偏好执行。
     */
    fun listChildren(dirPath: String, rootPath: String): List<FileNode> {
        val dir = File(dirPath)
        if (!dir.isDirectory) return emptyList()
        val children = dir.listFiles() ?: return emptyList()
        return children
            .filter { it.isVisibleEntry() }
            .filter { it.isDirectory || isMarkdownName(it.name) }
            .map { toNode(it, relativize(rootPath, it.absolutePath), rootPath, depth = 0) }
    }

    /**
     * 递归搜索 Vault 中的 Markdown 笔记（主页全局搜索）：
     * 查询按空白分词，**所有词都命中**才算命中（标题优先，其次正文）；
     * 结果按「标题前缀 → 标题包含 → 正文」再按修改时间从新到旧排序，表头高亮区间随命中返回。
     * 正文读取走 mtime 增量缓存（见 [contentFor]），大文件跳过正文匹配。
     */
    fun searchNotes(rootPath: String, query: String, limit: Int = 100): List<SearchHit> {
        val root = File(rootPath)
        val trimmed = query.trim()
        if (!root.isDirectory || trimmed.isEmpty()) return emptyList()
        val terms = trimmed.split(WHITESPACE_RUN).filter { it.isNotBlank() }
        if (terms.isEmpty()) return emptyList()
        val ordered = listAllNotes(rootPath).sortedByDescending { it.lastModified }
        val matched = ArrayList<SearchHit>()
        // 先收集比限额多一些的命中再排序，避免先到的正文命中把标题命中挤出去
        val cap = limit * 4
        for (node in ordered) {
            if (matched.size >= cap) break
            val titleHits = termHits(node.name, terms)
            if (titleHits != null) {
                val rank = if (terms.all { node.name.startsWith(it, ignoreCase = true) }) 0 else 1
                matched += SearchHit(node, null, rank, rangesIn(node.name, terms))
                continue
            }
            val text = contentFor(node) ?: continue
            val hits = termHits(text, terms) ?: continue
            val anchor = hits.minOrNull() ?: continue
            val start = (anchor - SNIPPET_BEFORE).coerceAtLeast(0)
            val end = (anchor + terms[0].length + SNIPPET_AFTER).coerceAtMost(text.length)
            val snippet = text.substring(start, end)
            matched += SearchHit(node, snippet, rank = 2, ranges = rangesIn(snippet, terms))
        }
        return matched.sortedWith(compareBy({ it.rank }, { -it.node.lastModified })).take(limit)
    }

    /** 每个词在 [text] 中的首次命中位置；任一词未命中返回 null。 */
    private fun termHits(text: String, terms: List<String>): IntArray? {
        val out = IntArray(terms.size)
        terms.forEachIndexed { index, term ->
            val hit = text.indexOf(term, ignoreCase = true)
            if (hit < 0) return null
            out[index] = hit
        }
        return out
    }

    /**
     * 多词宽松检索（AI 搜索工具使用）：查询按空白 / 常用分隔符拆成候选词（最多 [maxTerms] 个），
     * 任一词命中文件名或正文即返回；按命中词数、标题命中（含前缀加分）、正文/标题词频与
     * 标题层级命中综合打分，得分降序、修改时间降序排列。
     * 与 [searchNotes] 的全词命中语义相互独立，不改变主页搜索行为。
     */
    fun searchNotesRanked(
        rootPath: String,
        query: String,
        limit: Int = 20,
        maxTerms: Int = 12
    ): List<SearchHit> {
        val root = File(rootPath)
        if (!root.isDirectory || limit <= 0) return emptyList()
        val terms = splitQueryTerms(query, maxTerms)
        if (terms.isEmpty()) return emptyList()
        val termPairs = terms.map { it to it.lowercase(Locale.ROOT) }
        val scored = ArrayList<SearchHit>()
        for (node in listAllNotes(rootPath)) {
            val title = node.name
            val titleLower = title.lowercase(Locale.ROOT)
            val text = contentFor(node)
            val headingLines = if (text != null) {
                text.lineSequence().filter { isAtxHeading(it) }.toList()
            } else emptyList()
            var score = 0
            var firstAnchor = -1
            var firstAnchorLength = 0
            val matched = ArrayList<String>()
            for ((term, termLower) in termPairs) {
                val titleCount = countOccurrences(titleLower, termLower, ignoreCase = false)
                val contentCount = if (text != null) {
                    countOccurrences(text, term, ignoreCase = true)
                } else 0
                if (titleCount == 0 && contentCount == 0) continue
                matched += term
                // 命中不同候选词有基础分，title/正文再分别叠加权重
                var termScore = 18
                if (titleCount > 0) {
                    termScore += 40
                    if (titleLower.startsWith(termLower)) termScore += 15
                    termScore += (titleCount - 1).coerceAtMost(3) * 8
                }
                if (text != null && contentCount > 0) {
                    termScore += 10
                    termScore += (contentCount - 1).coerceAtMost(4) * 2
                    if (headingLines.any { it.contains(term, ignoreCase = true) }) termScore += 8
                    val anchor = text.indexOf(term, ignoreCase = true)
                    if (anchor >= 0 && (firstAnchor < 0 || anchor < firstAnchor)) {
                        firstAnchor = anchor
                        firstAnchorLength = term.length
                    }
                }
                score += termScore
            }
            if (matched.isEmpty()) continue
            val snippet = if (text != null && firstAnchor >= 0) {
                val start = (firstAnchor - SNIPPET_BEFORE).coerceAtLeast(0)
                val end = (firstAnchor + firstAnchorLength + SNIPPET_AFTER).coerceAtMost(text.length)
                text.substring(start, end)
            } else null
            val titleMatched = matched.any { titleLower.contains(it.lowercase(Locale.ROOT)) }
            val rank = when {
                titleMatched && matched.any { titleLower.startsWith(it.lowercase(Locale.ROOT)) } -> 0
                titleMatched -> 1
                else -> 2
            }
            scored += SearchHit(
                node = node,
                snippet = snippet,
                rank = rank,
                matchedTerms = matched,
                score = score
            )
        }
        return scored.sortedWith(
            compareByDescending<SearchHit> { it.score }
                .thenByDescending { it.node.lastModified }
                .thenBy { it.node.relativePath }
        ).take(limit)
    }

    /** 拆分多词检索的候选词：支持中英文逗号/分号/顿号，去重并截断到 [maxTerms] 个。 */
    private fun splitQueryTerms(query: String, maxTerms: Int): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || maxTerms <= 0) return emptyList()
        val seen = HashSet<String>()
        val terms = ArrayList<String>()
        for (raw in trimmed.split(QUERY_TERM_SEPARATORS)) {
            val term = raw.trim().trim('"', '\'', '“', '”', '‘', '’', '「', '」', '《', '》')
            if (term.isEmpty()) continue
            if (seen.add(term.lowercase(Locale.ROOT))) {
                terms += term
                if (terms.size >= maxTerms) break
            }
        }
        return terms
    }

    /** 大小写不敏感（按需）统计 [term] 在 [text] 中出现的次数（不重叠）。 */
    private fun countOccurrences(text: String, term: String, ignoreCase: Boolean): Int {
        if (term.isEmpty() || text.length < term.length) return 0
        var count = 0
        var from = 0
        while (from <= text.length - term.length) {
            val hit = text.indexOf(term, from, ignoreCase)
            if (hit < 0) break
            count++
            from = hit + term.length
        }
        return count
    }

    /** 是否为 Markdown ATX 标题行（`#`~`######` + 空白）；`#tag` 不算标题。 */
    private fun isAtxHeading(line: String): Boolean {
        val trimmed = line.trimStart()
        if (!trimmed.startsWith("#")) return false
        var level = 0
        while (level < trimmed.length && level < 6 && trimmed[level] == '#') level++
        if (level == 0) return false
        return level == trimmed.length || trimmed[level] == ' ' || trimmed[level] == '\t'
    }

    /** 每个词在 [text] 中的全部命中区间（大小写不敏感，重叠不管，按起点排序）。 */
    private fun rangesIn(text: String, terms: List<String>): List<IntRange> {
        val out = ArrayList<IntRange>()
        terms.forEach { term ->
            var from = 0
            while (from <= text.length) {
                val hit = text.indexOf(term, from, ignoreCase = true)
                if (hit < 0) break
                out += hit until (hit + term.length)
                from = hit + term.length.coerceAtLeast(1)
            }
        }
        return out.sortedBy { it.first }
    }

    /** 递归收集全部 Markdown 笔记（忽略隐藏项），标签索引等全库扫描场景复用。 */
    fun listAllNotes(rootPath: String): List<FileNode> {
        val root = File(rootPath)
        if (!root.isDirectory) return emptyList()
        val out = ArrayList<FileNode>()
        collectNotes(root, rootPath, out)
        return out
    }

    /** 递归收集全部 Markdown 笔记（忽略隐藏项）。 */
    internal fun collectNotes(dir: File, rootPath: String, out: MutableList<FileNode>) {
        val children = dir.listFiles() ?: return
        for (f in children) {
            if (!f.isVisibleEntry()) continue
            if (f.isDirectory) {
                collectNotes(f, rootPath, out)
            } else if (isMarkdownName(f.name)) {
                out += toNode(f, relativize(rootPath, f.absolutePath), rootPath, depth = 0)
            }
        }
    }

    /**
     * 正文缓存条目：mtime 与体积都一致才可复用。
     *
     * 单看 mtime 不够——同秒写盘时部分文件系统的 mtime 不会变，
     * 长度变了的正文会被误当成旧文本复用（索引与搜索都会读到陈旧内容）。
     */
    private data class CachedContent(val lastModified: Long, val size: Long, val text: String)

    private val contentCache = ConcurrentHashMap<String, CachedContent>()

    /**
     * 大文件正文缓存（256KB～2MB）：搜索缓存放不下，但索引侧（链接 / 标签 / 未链接提及）
     * 会反复读同一批大笔记——独立的小容量 LRU 收敛重复 IO；超过 [INDEX_CACHE_MAX_BYTES]
     * 的文件读完即弃，避免内存失控。
     */
    private val indexContentCache = object : java.util.LinkedHashMap<String, CachedContent>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedContent>?): Boolean =
            size > INDEX_CACHE_ENTRIES
    }

    /**
     * 读取文件正文（默认搜索口径，mtime 增量缓存）；超大文件返回 null。
     *
     * [maxBytes] 为本次调用的解析预算：搜索用 [CONTENT_SEARCH_MAX_BYTES]，链接 / 标签
     * 索引用 [INDEX_MAX_BYTES]（同一读取路径，不再有"dirty 直读磁盘"的分叉）。
     * [forceRead] 强制重读磁盘（绕过 mtime 缓存，写盘后同秒 mtime 未变的场景使用）。
     * 超过搜索上限的正文不进缓存，避免单篇大文件把 512 条缓存挤空。
     */
    internal fun contentFor(
        node: FileNode,
        maxBytes: Long = CONTENT_SEARCH_MAX_BYTES,
        forceRead: Boolean = false
    ): String? {
        if (node.size > maxBytes) return null
        val cacheable = node.size <= CONTENT_SEARCH_MAX_BYTES
        val indexCacheable = !cacheable && node.size <= INDEX_CACHE_MAX_BYTES
        if (!forceRead) {
            if (cacheable) {
                val cached = contentCache[node.absolutePath]
                if (cached != null && cached.lastModified == node.lastModified && cached.size == node.size) {
                    return cached.text
                }
            } else if (indexCacheable) {
                val cached = synchronized(indexContentCache) { indexContentCache[node.absolutePath] }
                if (cached != null && cached.lastModified == node.lastModified && cached.size == node.size) {
                    return cached.text
                }
            }
        }
        val text = runCatching { readText(node.absolutePath) }.getOrNull() ?: return null
        val entry = CachedContent(node.lastModified, node.size, text)
        when {
            cacheable -> {
                if (contentCache.size >= CONTENT_CACHE_LIMIT) contentCache.clear()
                contentCache[node.absolutePath] = entry
            }
            indexCacheable -> synchronized(indexContentCache) {
                indexContentCache[node.absolutePath] = entry
            }
        }
        return text
    }

    /** 递归收集全部子目录（忽略隐藏项，含 depth），供批量移动选择目标文件夹。 */
    fun listAllDirectories(rootPath: String): List<FileNode> {
        val root = File(rootPath)
        if (!root.isDirectory) return emptyList()
        val out = ArrayList<FileNode>()
        walkDirs(root, rootPath, depth = 0, out)
        return out
    }

    private fun walkDirs(dir: File, rootPath: String, depth: Int, out: MutableList<FileNode>) {
        val children = dir.listFiles() ?: return
        val sorted = children.filter { it.isDirectory && it.isVisibleEntry() }
            .sortedBy { it.name.lowercase() }
        for (f in sorted) {
            out += toNode(f, relativize(rootPath, f.absolutePath), rootPath, depth)
            walkDirs(f, rootPath, depth + 1, out)
        }
    }

    /** 隐藏项判定：'.' 开头的名字、[IGNORED_DIRS] 与展示层隐藏的 [LIST_HIDDEN_DIRS]。 */
    private fun File.isVisibleEntry(): Boolean =
        !name.startsWith(".") && name !in LIST_HIDDEN_DIRS

    /** 读取文本文件内容（UTF-8 无 BOM，§5.3）。 */
    fun readText(absolutePath: String): String {
        val text = File(absolutePath).readText(StandardCharsets.UTF_8)
        return stripBom(text).normalizeToLf()
    }

    /**
     * 读取列表预览：剥离 Markdown 标记后截取前 [maxChars] 个字符。
     *
     * 性能：只读取文件头部有限字节（maxChars × 6 + 2KB 上限），
     * 避免为生成预览而整读大文件——笔记数量多 / 单文件大时显著省 IO。
     * 读取失败（编码异常等）时返回空串，不影响列表渲染。
     */
    fun readPreview(absolutePath: String, maxChars: Int): String {
        val text = runCatching { readPrefix(absolutePath, maxChars) }.getOrElse { return "" }
        return PreviewExtractor.extract(text, maxChars)
    }

    /** 读取文件头部有限字节并解码为 UTF-8 文本（剔除末尾被截断的多字节字符）。 */
    private fun readPrefix(absolutePath: String, maxChars: Int): String {
        val file = File(absolutePath)
        if (!file.isFile) return ""
        val byteLimit = (maxChars.toLong() * 6 + 2048)
            .coerceAtMost(file.length().coerceAtLeast(1L))
            .toInt()
        val buffer = ByteArray(byteLimit)
        val read = file.inputStream().use { input ->
            var offset = 0
            while (offset < buffer.size) {
                val n = input.read(buffer, offset, buffer.size - offset)
                if (n < 0) break
                offset += n
            }
            offset
        }
        if (read <= 0) return ""
        return String(buffer, 0, read, StandardCharsets.UTF_8).trimEnd('\uFFFD')
    }

    /**
     * 原子写盘（§5.3）：先写 `.tmp` 再 rename，避免崩溃损坏原文件；
     * 统一 UTF-8 无 BOM、LF 换行。
     *
     * rename 失败（部分 FUSE / 外置存储不接受覆盖式 rename）时**不再直接覆盖写**——那会在
     * 写到一半崩溃时留下半截原文件。改为 `.bak` 三步交换：目标→`.bak` → `.tmp`→目标，
     * 任一步失败立即回滚并抛出异常（笔记宁可不写，也不要半截文件）。
     */
    fun writeTextAtomically(absolutePath: String, content: String) {
        val target = File(absolutePath).absoluteFile
        val dir = target.parentFile ?: return
        dir.mkdirs()
        val tmp = File(dir, target.name + ".tmp")
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        tmp.writeText(normalized, StandardCharsets.UTF_8)
        // 直接 rename 覆盖目标（Linux rename(2) 对已存在目标是原子替换）：不再先 delete 目标，
        // 消除「删旧完成、rename 前进程被杀」原文件已丢失的窗口（.tmp 仍在，可人工找回）
        if (tmp.renameTo(target)) {
            cleanStaleTempFiles(dir)
            return
        }
        if (!target.exists()) {
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("write failed: $absolutePath")
            }
            cleanStaleTempFiles(dir)
            return
        }
        val bak = File(dir, target.name + ".bak")
        runCatching { bak.delete() }
        if (!target.renameTo(bak)) {
            tmp.delete()
            throw IOException("write failed: $absolutePath")
        }
        if (!tmp.renameTo(target)) {
            // 回滚：原文件复位，绝不半截覆盖
            bak.renameTo(target)
            tmp.delete()
            throw IOException("write failed: $absolutePath")
        }
        bak.delete()
        cleanStaleTempFiles(dir)
    }

    /** 清理同目录残留的临时文件（跳过一分钟内可能仍在写入的，避免误删并发写盘）。 */
    private fun cleanStaleTempFiles(dir: File) {
        val now = System.currentTimeMillis()
        runCatching {
            dir.listFiles()?.forEach { f ->
                val stale = f.isFile && (f.name.endsWith(".tmp") || f.name.endsWith(".bak"))
                if (stale && now - f.lastModified() > STALE_TEMP_MS) f.delete()
            }
        }
    }

    /** 新建 Markdown 文件（§5.1 长按菜单）；敏感路径护栏兜底。 */
    fun createFile(absolutePath: String, initialContent: String = ""): Boolean {
        if (!isSafeTarget(absolutePath)) return false
        val f = File(absolutePath)
        if (f.exists()) return false
        return runCatching { writeTextAtomically(absolutePath, initialContent); true }
            .getOrDefault(false)
    }

    /**
     * 生成不与现有文件冲突的新笔记绝对路径：
     * `新建笔记.md` → `新建笔记 2.md` → `新建笔记 3.md` …
     */
    fun uniqueNotePath(dirPath: String, baseName: String = "新建笔记"): String {
        val safeBase = sanitizeEntryName(baseName) ?: "新建笔记"
        var candidate = File(dirPath, "$safeBase.md")
        var index = 2
        while (candidate.exists()) {
            candidate = File(dirPath, "$safeBase $index.md")
            index++
        }
        return candidate.absolutePath
    }

    /** 新建目录。 */
    fun createDirectory(absolutePath: String): Boolean =
        File(absolutePath).mkdirs()

    /** 重命名 / 移动。破坏性操作，先经敏感路径护栏校验（数据安全红线）。 */
    fun rename(oldPath: String, newPath: String): Boolean {
        if (!isSafeTarget(oldPath) || !isSafeTarget(newPath)) return false
        val src = File(oldPath)
        if (!src.exists()) return false
        val dest = File(newPath)
        if (dest.exists()) return false
        if (src.renameTo(dest)) return true
        // 跨文件系统回退：renameTo 底层是 rename(2)，跨挂载点（如 外部存储 ↔ 默认仓库
        // App 私有目录）返回 EXDEV 必然失败。改为“先完整复制、成功后再删除源”：
        // 复制失败不删源（优先防数据丢失），并清理可能残留的半成品副本。
        val copied = runCatching {
            if (src.isDirectory) {
                src.copyRecursively(dest, overwrite = false)
            } else {
                val mtime = src.lastModified()
                src.copyTo(dest, overwrite = false)
                if (mtime > 0) dest.setLastModified(mtime)
                true
            }
        }.getOrDefault(false)
        if (!copied) {
            runCatching { if (dest.exists()) dest.deleteRecursively() }
            return false
        }
        return runCatching { src.deleteRecursively() }.getOrDefault(false)
    }

    /**
     * 复制一篇笔记到同目录：`原名_副本.md`；已存在时追加序号（`原名_副本2.md`、`原名_副本3.md`…）。
     * @return 新文件绝对路径；源文件不存在或复制失败返回 null
     */
    fun duplicateNote(sourcePath: String): String? {
        if (!isSafeTarget(sourcePath)) return null
        val src = File(sourcePath)
        if (!src.isFile) return null
        val dir = src.parentFile ?: return null
        val name = src.name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, "${base}_副本$ext")
        var index = 2
        while (candidate.exists()) {
            candidate = File(dir, "${base}_副本$index$ext")
            index++
        }
        return runCatching {
            src.copyTo(candidate, overwrite = false)
            candidate.absolutePath
        }.getOrNull()
    }

    /** 删除（二次确认由 UI 层负责；敏感路径护栏兜底，绝不触碰 Vault 之外的系统文件）。 */
    fun delete(absolutePath: String): Boolean {
        if (!isSafeTarget(absolutePath)) return false
        val f = File(absolutePath)
        return if (f.isDirectory) f.deleteRecursively() else f.delete()
    }

    private fun relativize(rootPath: String, absPath: String): String {
        val rel = absPath.removePrefix(rootPath).trimStart('/', '\\')
        return rel.ifEmpty { "." }
    }

    private fun stripBom(s: String): String =
        if (s.isNotEmpty() && s[0] == '\uFEFF') s.substring(1) else s

    private fun String.normalizeToLf(): String =
        replace("\r\n", "\n").replace("\r", "\n")
}
