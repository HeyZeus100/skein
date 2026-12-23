package app.skein.feature.chat

import app.skein.core.model.DocId
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * A local Markdown-defined skill or prompt workflow stored as an ordinary
 * encrypted note in Knowledge (T3 Code-inspired slash workflows, 100% offline).
 */
public data class LocalSkill(
    val docId: DocId,
    val slash: String,
    val title: String,
    val description: String,
    val promptTemplate: String,
)

/**
 * Pure parser for Markdown notes that declare a Skein skill via either:
 * - JSON `document.frontmatter` (`skein_skill: true`, `type: "skill"|"workflow"`, or `slash: "/..."`), or
 * - Leading YAML frontmatter (`--- ... ---`) inside `document.bodyMd`.
 */
public object LocalSkills {
    public const val STARTER_SKILL_TITLE: String = "Skill: Summarize notes"
    public const val STARTER_SKILL_SLASH: String = "/summarize-notes"

    public val STARTER_SKILL_FRONTMATTER: JsonObject =
        JsonObject(
            mapOf(
                "skein_skill" to JsonPrimitive(true),
                "slash" to JsonPrimitive(STARTER_SKILL_SLASH),
                "description" to JsonPrimitive("Summarize linked Knowledge notes into bullet points and next steps"),
            ),
        )

    public const val STARTER_SKILL_BODY: String =
        """---
skein_skill: true
slash: /summarize-notes
description: Summarize linked Knowledge notes into bullet points and next steps
---

Summarize the relevant Knowledge notes into:
1. Key facts and dates
2. Open questions or blockers
3. Concrete next actions

Keep citations to the source notes inline."""

    public fun parseAll(documents: List<Document>): List<LocalSkill> =
        documents
            .asSequence()
            .filter { it.kind == DocumentKind.NOTE }
            .mapNotNull(::parse)
            .distinctBy { it.slash.lowercase() }
            .toList()

    public fun parse(document: Document): LocalSkill? {
        if (document.kind != DocumentKind.NOTE) return null
        val rawBody = document.bodyMd.orEmpty()
        val (yamlFields, strippedBody) = splitLeadingYamlFrontmatter(rawBody)

        val jsonSkillFlag = (document.frontmatter["skein_skill"] as? JsonPrimitive)?.booleanOrNull == true
        val jsonType = (document.frontmatter["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        val jsonSlash = (document.frontmatter["slash"] as? JsonPrimitive)?.contentOrNull?.trim()
        val jsonName = (document.frontmatter["name"] as? JsonPrimitive)?.contentOrNull?.trim()
        val jsonDesc = (document.frontmatter["description"] as? JsonPrimitive)?.contentOrNull?.trim()

        val yamlSkillFlag = yamlFields["skein_skill"]?.equals("true", ignoreCase = true) == true
        val yamlType = yamlFields["type"]?.trim()?.lowercase()
        val yamlSlash = yamlFields["slash"]?.trim()
        val yamlName = yamlFields["name"]?.trim()
        val yamlDesc = yamlFields["description"]?.trim()

        val hasTypedSkill = jsonType in SKILL_TYPES || yamlType in SKILL_TYPES
        val hasExplicitSlash = !jsonSlash.isNullOrBlank() || !yamlSlash.isNullOrBlank()
        val declaredSkill =
            jsonSkillFlag ||
                yamlSkillFlag ||
                (hasTypedSkill && hasExplicitSlash)
        if (!declaredSkill) return null

        val prompt = strippedBody.trim().take(MAX_PROMPT_CHARS)
        if (prompt.isEmpty()) return null

        val title =
            listOfNotNull(yamlName, jsonName, document.title.trim())
                .firstOrNull { it.isNotBlank() }
                ?: return null
        val rawSlash = yamlSlash?.takeIf { it.isNotBlank() } ?: jsonSlash?.takeIf { it.isNotBlank() }
        val slash = normalizeSlash(rawSlash ?: title) ?: return null
        if (slash in RESERVED_SLASHES) return null
        val description =
            listOfNotNull(yamlDesc, jsonDesc)
                .firstOrNull { it.isNotBlank() }
                ?: prompt
                    .lineSequence()
                    .map(String::trim)
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
                    .take(MAX_DESCRIPTION_CHARS)

        return LocalSkill(
            docId = document.id,
            slash = slash,
            title = title,
            description = description,
            promptTemplate = prompt,
        )
    }

    internal fun normalizeSlash(raw: String): String? {
        val cleaned =
            raw
                .trim()
                .removePrefix("/")
                .removePrefix("skill:")
                .removePrefix("Skill:")
                .trim()
                .lowercase()
                .replace(NON_SLUG, "-")
                .trim('-')
        if (cleaned.isEmpty()) return null
        return "/${cleaned.take(MAX_SLASH_CHARS)}"
    }

    internal fun splitLeadingYamlFrontmatter(markdown: String): Pair<Map<String, String>, String> {
        val normalized = markdown.replace("\r\n", "\n")
        if (!normalized.startsWith("---\n")) return emptyMap<String, String>() to normalized
        val endIdx = normalized.indexOf("\n---", startIndex = 4)
        if (endIdx < 0) return emptyMap<String, String>() to normalized
        val afterClose = endIdx + 4
        val bodyStart =
            when {
                afterClose >= normalized.length -> normalized.length
                normalized[afterClose] == '\n' -> afterClose + 1
                else -> return emptyMap<String, String>() to normalized
            }
        val headerBlock = normalized.substring(4, endIdx)
        val fields = linkedMapOf<String, String>()
        for (line in headerBlock.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val colon = trimmed.indexOf(':')
            if (colon <= 0) continue
            val key = trimmed.substring(0, colon).trim().lowercase()
            val value =
                trimmed
                    .substring(colon + 1)
                    .trim()
                    .removeSurrounding("\"")
                    .removeSurrounding("'")
            if (key.isNotEmpty() && value.isNotEmpty()) {
                fields[key] = value
            }
        }
        return fields to normalized.substring(bodyStart)
    }

    private val SKILL_TYPES = setOf("skill", "workflow")
    private val RESERVED_SLASHES =
        setOf(
            "/new",
            "/temp",
            "/note",
            "/side",
            "/fork",
            "/find",
            "/knowledge",
            "/rename",
            "/snooze",
            "/pin",
            "/archive",
            "/create-skill",
            "/models",
            "/notes",
            "/graph",
            "/import",
            "/settings",
            "/mac",
            "/extra-work",
            "/plan",
            "/agent",
            "/compact",
            "/branches",
            "/compare",
        )
    private val NON_SLUG = Regex("""[^a-z0-9_-]+""")
    private const val MAX_SLASH_CHARS = 36
    private const val MAX_DESCRIPTION_CHARS = 90
    private const val MAX_PROMPT_CHARS = 8_000
}
