package com.example.ui

import com.example.data.network.FileEntry

data class FileTreeState(
    val rootPath: String = "/root/workspace",
    val parentPath: String? = null,
    val childrenByPath: Map<String, List<FileEntry>> = emptyMap(),
    val expandedPaths: Set<String> = emptySet(),
    val loadingPaths: Set<String> = emptySet(),
    val selectedFilePath: String? = null,
    val pinnedContextPaths: Set<String> = emptySet(),
    val searchQuery: String = "",
    val showHidden: Boolean = false,
    val sourceCodeOnly: Boolean = false,
    val isLoadingRoot: Boolean = false,
    val error: String? = null
) {
    val totalLoadedFiles: Int
        get() = childrenByPath.values.sumOf { entries -> entries.count { !it.isDir } }

    val totalLoadedFolders: Int
        get() = childrenByPath.values.sumOf { entries -> entries.count { it.isDir } }
}

data class TreeRowNode(
    val entry: FileEntry,
    val depth: Int,
    val isExpanded: Boolean,
    val isLoading: Boolean,
    val isSelected: Boolean,
    val isPinnedForAgent: Boolean,
    val knownChildCount: Int?,
    val ancestorHasNextSibling: List<Boolean>,
    val isLastChild: Boolean
)

object SourceFileClassifier {
    private val sourceExtensions = setOf(
        "kt", "kts", "java", "py", "ts", "tsx", "js", "jsx", "mjs", "cjs",
        "rs", "go", "c", "cpp", "cc", "cxx", "h", "hpp", "cs", "rb", "php",
        "swift", "dart", "sh", "bash", "zsh", "json", "yaml", "yml", "toml",
        "xml", "html", "htm", "css", "scss", "sql", "md", "gradle", "cmake",
        "ini", "conf", "env", "lua", "r", "zig", "ex", "exs"
    )

    private val specialSourceNames = setOf(
        "dockerfile", "makefile", "cmakelists.txt", "gemfile", "procfile", "justfile", "rakefile"
    )

    fun isSourceCodeFile(name: String): Boolean {
        val lower = name.lowercase()
        if (lower in specialSourceNames) return true
        val ext = lower.substringAfterLast('.', "")
        return ext.isNotEmpty() && ext in sourceExtensions
    }

    fun shortLanguageTag(name: String): String {
        val lower = name.lowercase()
        if (lower == "dockerfile") return "DOC"
        if (lower == "makefile") return "MK"
        return when (lower.substringAfterLast('.', "")) {
            "kt", "kts" -> "KT"
            "py" -> "PY"
            "ts", "tsx" -> "TS"
            "js", "jsx", "mjs" -> "JS"
            "java" -> "JV"
            "rs" -> "RS"
            "go" -> "GO"
            "c", "h" -> "C"
            "cpp", "cc", "hpp" -> "C++"
            "json" -> "{}"
            "yaml", "yml" -> "YML"
            "toml" -> "TML"
            "md" -> "MD"
            "sh", "bash", "zsh" -> "SH"
            "xml", "html" -> "<>"
            "css", "scss" -> "CSS"
            "sql" -> "SQL"
            else -> ""
        }
    }
}

fun buildVisibleTreeRows(state: FileTreeState): List<TreeRowNode> {
    val rootEntries = state.childrenByPath[state.rootPath] ?: return emptyList()
    val query = state.searchQuery.trim().lowercase()
    val isSearching = query.isNotEmpty()

    fun matchesEntry(entry: FileEntry): Boolean {
        if (!state.showHidden && entry.name.startsWith(".")) return false
        if (!entry.isDir && state.sourceCodeOnly && !SourceFileClassifier.isSourceCodeFile(entry.name)) {
            return false
        }
        return true
    }

    fun hasMatchingDescendant(dirPath: String): Boolean {
        val children = state.childrenByPath[dirPath] ?: return false
        return children.any { child ->
            if (!matchesEntry(child)) return@any false
            val selfMatch = child.name.lowercase().contains(query)
            if (selfMatch) true else (child.isDir && hasMatchingDescendant(child.path))
        }
    }

    val result = mutableListOf<TreeRowNode>()

    fun appendLevel(
        entries: List<FileEntry>,
        depth: Int,
        ancestorTracks: List<Boolean>
    ) {
        val filtered = entries.filter { entry ->
            if (!matchesEntry(entry)) return@filter false
            if (!isSearching) return@filter true
            entry.name.lowercase().contains(query) ||
                (entry.isDir && hasMatchingDescendant(entry.path))
        }

        filtered.forEachIndexed { index, entry ->
            val isLast = index == filtered.lastIndex
            val isExpanded = entry.isDir && (
                (isSearching && hasMatchingDescendant(entry.path)) ||
                    entry.path in state.expandedPaths
                )
            val loadedChildren = state.childrenByPath[entry.path]
            result.add(
                TreeRowNode(
                    entry = entry,
                    depth = depth,
                    isExpanded = isExpanded,
                    isLoading = entry.path in state.loadingPaths,
                    isSelected = entry.path == state.selectedFilePath,
                    isPinnedForAgent = entry.path in state.pinnedContextPaths,
                    knownChildCount = loadedChildren?.size,
                    ancestorHasNextSibling = ancestorTracks,
                    isLastChild = isLast
                )
            )
            if (entry.isDir && isExpanded && !loadedChildren.isNullOrEmpty()) {
                appendLevel(
                    entries = loadedChildren,
                    depth = depth + 1,
                    ancestorTracks = ancestorTracks + (!isLast)
                )
            }
        }
    }

    appendLevel(rootEntries, depth = 0, ancestorTracks = emptyList())
    return result
}
