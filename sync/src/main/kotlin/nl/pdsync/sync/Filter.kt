package nl.pdsync.sync

import kotlinx.serialization.Serializable

@Serializable
enum class FilterCondition {
    FOLDER_NAME_EQUALS, FOLDER_NAME_CONTAINS,
    FILE_NAME_EQUALS, FILE_NAME_CONTAINS, FILE_NAME_STARTS_WITH, FILE_NAME_ENDS_WITH;

    val onFolders get() = this == FOLDER_NAME_EQUALS || this == FOLDER_NAME_CONTAINS
}

/** Matches one name, ignoring case. Only names: size or time can differ between the two sides. */
@Serializable
data class Filter(val include: Boolean, val condition: FilterCondition, val text: String) {
    fun matches(name: String): Boolean = when (condition) {
        FilterCondition.FOLDER_NAME_EQUALS, FilterCondition.FILE_NAME_EQUALS -> name.equals(text, ignoreCase = true)
        FilterCondition.FOLDER_NAME_CONTAINS, FilterCondition.FILE_NAME_CONTAINS -> name.contains(text, ignoreCase = true)
        FilterCondition.FILE_NAME_STARTS_WITH -> name.startsWith(text, ignoreCase = true)
        FilterCondition.FILE_NAME_ENDS_WITH -> name.endsWith(text, ignoreCase = true)
    }
}

/**
 * The paths that filters take out of the sync. [paths] must hold every path known on either side or in the
 * history, with whether it is a folder: a path is filtered for all three or for none, otherwise "filtered"
 * would read as "deleted".
 *
 * An excluded folder hides everything below it, and exclude beats include. With include filters only
 * matching files (or files below a matching folder) are synced, plus the folders that lead to them.
 */
fun filteredPaths(paths: Map<String, Boolean>, filters: List<Filter>): Set<String> {
    val active = filters.filter { it.text.isNotEmpty() }
    if (active.isEmpty()) return emptySet()
    val (includes, excludes) = active.partition { it.include }

    fun folders(path: String, isDir: Boolean) = path.split('/').let { if (isDir) it else it.dropLast(1) }
    fun matches(filter: Filter, path: String, isDir: Boolean) =
        if (filter.condition.onFolders) folders(path, isDir).any(filter::matches)
        else !isDir && filter.matches(path.substringAfterLast('/'))

    val excluded = paths.filter { (path, isDir) -> excludes.any { matches(it, path, isDir) } }.keys
    if (includes.isEmpty()) return excluded
    val included = paths.filter { (path, isDir) ->
        path !in excluded && includes.any { matches(it, path, isDir) }
    }.keys
    val leading = included.flatMap(::parents).toSet()
    return paths.keys - (included + leading) + excluded
}
