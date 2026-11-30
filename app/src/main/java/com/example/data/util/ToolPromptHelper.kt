package com.example.data.util

import com.example.data.remote.WebSearchResult
import com.example.data.repository.CodeExecutionRecord
import com.example.data.repository.CodeExecutionResult
import com.example.data.repository.CodeSandboxRepository
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

data class ParsedRunCodeTag(
  val language: String,
  val code: String,
)

/**
 * Pure helpers for Pass 1/Pass 2 Web Search (`[WEB_SEARCH: ...]`) and Cloud Sandbox Code Execution
 * (`[RUN_CODE lang="..."]...[/RUN_CODE]`) prompting, sole-tag parsing, streaming flicker
 * suppression, and Room JSON serialization.
 */
object ToolPromptHelper {

  const val WEB_SEARCH_SYSTEM_INSTRUCTION: String =
    "## Web Search Tool\n" +
      "You have access to a live web search tool. If the user's question requires current/real-time " +
      "information, recent news, prices, sports scores, documentation updates, or facts you are " +
      "uncertain about, respond with ONLY this single line and nothing else:\n" +
      "[WEB_SEARCH: concise search query]\n" +
      "Do not include any explanation before or after the tag. Once search results are provided to " +
      "you, synthesize a clear, accurate answer citing relevant sources. Maximum one web search per turn."

  const val CODE_EXECUTION_SYSTEM_INSTRUCTION: String =
    "## Cloud Code Sandbox Execution\n" +
      "You have access to an isolated E2B cloud sandbox (Python 3, Node.js, Bash). When executing " +
      "code will accurately compute an answer, verify logic, transform data, or test a script, " +
      "respond with ONLY this block and nothing else:\n" +
      "[RUN_CODE lang=\"python\"]\n" +
      "code here\n" +
      "[/RUN_CODE]\n" +
      "Supported `lang` values: \"python\", \"node\", \"bash\". Wait for stdout/stderr output " +
      "before writing your final answer. Maximum one execution per turn."

  private val SOLE_WEB_SEARCH_REGEX =
    Regex("^\\s*\\[WEB_SEARCH:\\s*(.+?)\\s*\\]\\s*$", RegexOption.DOT_MATCHES_ALL)

  private val SOLE_RUN_CODE_REGEX =
    Regex(
      "^\\s*\\[RUN_CODE(?:\\s+lang\\s*=\\s*\"([^\"]+)\")?\\s*\\]\\s*\\r?\\n?(.*?)\\r?\\n?\\s*\\[/RUN_CODE\\]\\s*$",
      setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun parseSoleWebSearchTag(rawText: String): String? {
    val match = SOLE_WEB_SEARCH_REGEX.matchEntire(rawText) ?: return null
    val query = match.groupValues[1].trim()
    return query.takeIf { it.isNotEmpty() }
  }

  fun parseSoleRunCodeTag(rawText: String): ParsedRunCodeTag? {
    val match = SOLE_RUN_CODE_REGEX.matchEntire(rawText) ?: return null
    val rawLang = match.groupValues[1].trim().ifEmpty { "python" }
    val code = match.groupValues[2].trim('\r', '\n')
    if (code.isBlank()) return null
    return ParsedRunCodeTag(
      language = CodeSandboxRepository.normalizeLanguage(rawLang),
      code = code,
    )
  }

  /**
   * Hides a streaming Pass 1 response while it starts with a tool-invocation tag prefix
   * (`[WEB_SEARCH:` or `[RUN_CODE`) so raw control tags never flicker on screen.
   */
  fun stripStreamingToolTags(snapshot: String): String {
    val trimmed = snapshot.trimStart()
    if (!trimmed.startsWith("[")) return snapshot

    val upper = trimmed.uppercase()
    val candidates = listOf("[WEB_SEARCH:", "[RUN_CODE")
    val isPossiblePrefix =
      candidates.any { prefix ->
        if (upper.length < prefix.length) prefix.startsWith(upper)
        else upper.startsWith(prefix)
      }
    if (!isPossiblePrefix) return snapshot

    if (upper.startsWith("[WEB_SEARCH:")) {
      // If text continues on a new line outside a sole tag, allow normal text after closing bracket
      val closeBracket = trimmed.indexOf(']')
      if (closeBracket >= 0) {
        val after = trimmed.substring(closeBracket + 1).trimStart()
        return after
      }
      return ""
    }

    if (upper.startsWith("[RUN_CODE")) {
      val closeTagIdx = upper.indexOf("[/RUN_CODE]")
      if (closeTagIdx >= 0) {
        return trimmed.substring(closeTagIdx + "[/RUN_CODE]".length).trimStart()
      }
      return ""
    }

    return ""
  }

  fun formatWebSearchResultsForModel(query: String, results: List<WebSearchResult>): String {
    if (results.isEmpty()) {
      return "[WEB_SEARCH_RESULTS for \"$query\"]\n" +
        "No matching results were found. Answer honestly based on what you know and do not fabricate sources."
    }
    val sb = StringBuilder("[WEB_SEARCH_RESULTS for \"$query\"]\n")
    results.forEachIndexed { index, item ->
      sb.append("${index + 1}. ${item.title}\n")
      sb.append("   URL: ${item.url}\n")
      if (item.snippet.isNotBlank()) {
        sb.append("   Snippet: ${item.snippet}\n")
      }
    }
    sb.append(
      "\nUse these results to answer the user accurately. Do not emit [WEB_SEARCH: ...] again."
    )
    return sb.toString()
  }

  fun formatWebSearchFailureForModel(query: String, reason: String): String =
    "[WEB_SEARCH_FAILED for \"$query\"]\n" +
      "Search could not be completed ($reason). Answer the user transparently, noting live web lookup was unavailable, and do not emit [WEB_SEARCH: ...] again."

  fun formatCodeExecutionForModel(language: String, result: CodeExecutionResult): String =
    buildString {
      appendLine("[CODE_EXECUTION_RESULT lang=\"$language\" exitCode=${result.exitCode}]")
      appendLine("stdout:")
      appendLine(result.stdout.ifBlank { "(empty)" })
      if (result.stderr.isNotBlank()) {
        appendLine("stderr:")
        appendLine(result.stderr)
      }
      append(
        "Use this execution output to answer the user clearly. Do not emit [RUN_CODE] again."
      )
    }

  fun formatCodeExecutionFailureForModel(language: String, reason: String): String =
    "[CODE_EXECUTION_FAILED lang=\"$language\"]\n" +
      "Sandbox execution failed: $reason\n" +
      "Explain the failure honestly to the user and do not claim the code succeeded. Do not emit [RUN_CODE] again."

  fun runningStatusLabel(language: String): String =
    when (CodeSandboxRepository.normalizeLanguage(language)) {
      "node" -> "⚡ Running Node.js…"
      "bash" -> "⚡ Running Bash…"
      else -> "⚡ Running Python…"
    }

  fun encodeWebSearchSources(sources: List<WebSearchResult>): String? {
    if (sources.isEmpty()) return null
    return runCatching {
      json.encodeToString(ListSerializer(WebSearchResult.serializer()), sources)
    }.getOrNull()
  }

  fun decodeWebSearchSources(rawJson: String?): List<WebSearchResult> {
    if (rawJson.isNullOrBlank()) return emptyList()
    return runCatching {
      json.decodeFromString(ListSerializer(WebSearchResult.serializer()), rawJson)
    }.getOrDefault(emptyList())
  }

  fun encodeCodeExecutionRecord(record: CodeExecutionRecord): String? =
    runCatching { json.encodeToString(CodeExecutionRecord.serializer(), record) }.getOrNull()

  fun decodeCodeExecutionRecord(rawJson: String?): CodeExecutionRecord? {
    if (rawJson.isNullOrBlank()) return null
    return runCatching { json.decodeFromString(CodeExecutionRecord.serializer(), rawJson) }
      .getOrNull()
  }
}
