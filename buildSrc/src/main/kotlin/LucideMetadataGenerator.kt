import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object LucideMetadataGenerator {

    fun iconNameToKotlinName(iconName: String): String =
        iconName
            .trimStart('-', '_')
            .removePrefix("ic_")
            .removePrefix("ic-")
            .replace(Regex("[^a-zA-Z0-9\\-_ ]"), "_")
            .split(Regex("(?<!^)(?=[A-Z])|(?<=\\D)(?=\\d)|(?<=\\d)(?=\\D)"))
            .joinToString("") { it.replaceFirstChar(Char::uppercase) }
            .split("_", " ", "-")
            .joinToString("") { it.replaceFirstChar(Char::uppercase) }

    fun generate(
        assetsDir: File,
        srcDir: File,
        basePackage: String,
        chunkSize: Int = 200,
    ) {
        require(assetsDir.isDirectory) { "assetsDir must be a directory: $assetsDir" }
        val packageDir = basePackage.replace('.', '/')
        val outputDir = File(srcDir, packageDir).apply { mkdirs() }
        outputDir.listFiles { file ->
            file.isFile && file.name.endsWith(".generated.kt")
        }?.forEach { it.delete() }

        val entries = mutableListOf<String>()
        val iconNames = mutableListOf<String>()
        val resolved = resolveMetadata(assetsDir)

        resolved.toSortedMap().forEach { (iconName, metadata) ->
            val kotlinName = iconNameToKotlinName(iconName)
            val entry = buildString {
                append(
                    """
                    IconMetadata(name = "$kotlinName", tags = listOf(${metadata.tags.toCodeList()}), categories = listOf(${metadata.categories.toCodeList()}))
                    """.trimIndent()
                )
            }
            entries += entry
        }

        assetsDir.walkTopDown()
            .filter { it.isFile && it.extension == "svg" }
            .sortedBy { it.relativeTo(assetsDir).path }
            .forEach { svgFile ->
                iconNames += iconNameToKotlinName(svgFile.nameWithoutExtension)
            }

        writeMainMetadataFile(basePackage, outputDir, entries.size, chunkSize, iconNames)
        writeChunkFiles(basePackage, outputDir, entries, chunkSize)
    }

    private fun writeMainMetadataFile(
        basePackage: String,
        outputDir: File,
        totalCount: Int,
        chunkSize: Int,
        iconNames: List<String>,
    ) {
        val chunkCount = (totalCount + chunkSize - 1) / chunkSize
        val mainFile = File(outputDir, "LucideMetadata.generated.kt")

        val imports = buildString {
            for (i in 0 until chunkCount) {
                appendLine("import $basePackage.LucideMetadataChunk$i.chunk as chunk$i")
            }
        }

        val chunksJoin = (0 until chunkCount).joinToString(", ") { "chunk$it" }

        val content = """
            |package $basePackage
            |
            |$imports
            |
            |import androidx.compose.ui.graphics.vector.ImageVector
            |
            |val Lucide.AllIcons: List<ImageVector> by lazy(LazyThreadSafetyMode.NONE) {
            |    listOf(${iconNames.joinToString(", ") { "Lucide.$it" }})
            |}
            |
            |internal val allMetadata: List<IconMetadata> = listOf($chunksJoin).flatten()
            |
        """.trimMargin()

        mainFile.writeText(content)
    }

    private fun writeChunkFiles(
        basePackage: String,
        outputDir: File,
        entries: List<String>,
        chunkSize: Int,
    ) {
        var chunkIndex = 0
        var from = 0

        while (from < entries.size) {
            val to = (from + chunkSize).coerceAtMost(entries.size)
            val chunkEntries = entries.subList(from, to)

            val file = File(outputDir, "LucideMetadataChunk$chunkIndex.generated.kt")

            val body = chunkEntries.joinToString(", ") { it }

            val content = """
                |package $basePackage
                |
                |object LucideMetadataChunk$chunkIndex {
                |    val chunk: List<IconMetadata> = listOf($body)
                |}
                |
            """.trimMargin()

            file.writeText(content)

            from = to
            chunkIndex++
        }
    }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).map { getString(it) }

    private fun List<String>.toCodeList(): String = joinToString(", ") { "\"${kotlinLiteral(it)}\"" }

    private fun kotlinLiteral(value: String): String =
        buildString(value.length) {
            value.forEach { char ->
                when (char) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '$' -> append("\\$")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    else -> append(char)
                }
            }
        }

    private data class ResolvedMetadata(val tags: List<String>, val categories: List<String>)

    /**
     * Lucide stores inheritance as `$extends:<icon>` and reusable tag sets as `$group:<name>`. Both have to be expanded
     * before the values become Kotlin string literals.
     */
    private fun resolveMetadata(assetsDir: File): Map<String, ResolvedMetadata> {
        val groups = readGroups(assetsDir.resolve("../groups"))
        val raw = linkedMapOf<String, Pair<List<String>, List<String>>>()
        assetsDir.walkTopDown()
            .filter { it.isFile && it.extension == "json" }
            .sortedBy { it.name }
            .forEach { file ->
                val json = JSONObject(file.readText())
                raw[file.nameWithoutExtension] =
                    (json.optJSONArray("tags")?.toStringList() ?: emptyList()) to
                        (json.optJSONArray("categories")?.toStringList() ?: emptyList())
            }
        val resolved = linkedMapOf<String, ResolvedMetadata>()
        val visiting = mutableSetOf<String>()

        fun resolve(name: String): ResolvedMetadata {
            resolved[name]?.let { return it }
            check(name in raw) { "Lucide metadata references missing icon '$name'" }
            check(visiting.add(name)) { "Lucide metadata extends itself through '$name'" }
            val (tags, categories) = raw.getValue(name)
            val metadata =
                ResolvedMetadata(
                    expand(name, tags, groups, ::resolve, includeGroups = true),
                    expand(name, categories, groups, ::resolve, includeGroups = false),
                )
            visiting.remove(name)
            resolved[name] = metadata
            return metadata
        }

        raw.keys.forEach(::resolve)
        return resolved
    }

    private fun expand(
        iconName: String,
        values: List<String>,
        groups: Map<String, List<String>>,
        resolve: (String) -> ResolvedMetadata,
        includeGroups: Boolean,
    ): List<String> {
        val expanded = mutableListOf<String>()
        values.forEach { value ->
            when {
                value.startsWith("\$extends:") -> {
                    val parent = resolve(value.removePrefix("\$extends:"))
                    expanded += if (includeGroups) parent.tags else parent.categories
                }
                value.startsWith("\$group:") -> {
                    check(includeGroups) { "Icon '$iconName' uses a group marker outside tags" }
                    val group = value.removePrefix("\$group:")
                    expanded += groups[group] ?: error("Icon '$iconName' references missing group '$group'")
                }
                else -> expanded += value
            }
        }
        return expanded.distinct()
    }

    private fun readGroups(directory: File): Map<String, List<String>> {
        if (!directory.isDirectory) return emptyMap()
        return directory.listFiles { file -> file.isFile && file.extension == "json" }
            ?.associate { file ->
                val tags = JSONObject(file.readText()).optJSONArray("tags")?.toStringList()
                check(tags != null) { "Group '${file.nameWithoutExtension}' is missing a tags array" }
                file.nameWithoutExtension to tags
            }
            .orEmpty()
    }
}
