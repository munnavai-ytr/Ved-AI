package com.example.data.util

/**
 * Helpers for Ved's mobile Code Mode: system-prompt instructions (explicitly scoping capabilities
 * to conversational code review, generation, and export without claiming sandbox execution),
 * code/archive detection, export file naming, and bounded multi-file prompt assembly with an
 * explicit manifest of included vs omitted files.
 */
object CodeModeHelper {

  const val CODE_MODE_SYSTEM_INSTRUCTION: String =
    "## Code Mode Active (Conversational Coding Assistant)\n" +
      "You are operating in Code Mode on a mobile client without a local compiler, shell, or execution sandbox.\n" +
      "Follow these rules strictly:\n" +
      "1. Read all attached or extracted source files carefully before answering. Reference exact file paths, symbol names, and line-level logic.\n" +
      "2. Provide complete, copy-pasteable code blocks (with accurate language tags like ```kotlin, ```python, ```ts) or clearly scoped file-by-file diffs.\n" +
      "3. Break multi-file edits into clear per-file sections so the user can export or apply each file cleanly.\n" +
      "4. NEVER claim that you compiled, executed, or ran tests on code unless the user explicitly pasted the build/test output. Be transparent about assumptions and state what the user should verify manually."

  val CODE_EXTENSIONS: Set<String> =
    setOf(
      "kt",
      "kts",
      "java",
      "py",
      "js",
      "jsx",
      "ts",
      "tsx",
      "xml",
      "html",
      "htm",
      "css",
      "scss",
      "json",
      "yaml",
      "yml",
      "toml",
      "sql",
      "sh",
      "bash",
      "c",
      "cc",
      "cpp",
      "h",
      "hpp",
      "rs",
      "go",
      "rb",
      "php",
      "swift",
      "gradle",
      "properties",
      "dart",
    )

  private val CODE_SNIPPET_PATTERNS =
    listOf(
      Regex("```[a-zA-Z0-9_+-]*"),
      Regex("\\b(?:fun|val|var|suspend\\s+fun|data\\s+class|sealed\\s+interface)\\s+[A-Za-z_]"),
      Regex("\\b(?:def|async\\s+def|elif|__init__|from\\s+\\w+\\s+import)\\b"),
      Regex("\\b(?:function|const|let|export\\s+(?:default|const|function)|interface)\\s+[A-Za-z_]"),
      Regex("\\b(?:public|private|protected)\\s+(?:class|static|void|final)\\b"),
      Regex("\\b(?:SELECT|INSERT\\s+INTO|CREATE\\s+TABLE|ALTER\\s+TABLE)\\b", RegexOption.IGNORE_CASE),
      Regex("<\\?xml|<[A-Za-z]+Layout\\b|<manifest\\b"),
      Regex("(?:Exception:|Traceback \\(most recent call last\\)|\\bat\\s+[\\w.$]+\\([^)]+:\\d+\\))"),
    )

  fun isCodeFileName(fileName: String): Boolean {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext in CODE_EXTENSIONS
  }

  fun looksLikeCode(input: String): Boolean {
    val trimmed = input.trim()
    if (trimmed.length < 18) return false
    var hits = 0
    for (regex in CODE_SNIPPET_PATTERNS) {
      if (regex.containsMatchIn(trimmed)) {
        hits++
        if (hits >= 1) return true
      }
    }
    // Secondary structural heuristic: multiple lines containing braces/semicolons/assignments
    if (trimmed.contains('\n')) {
      val codePunctuation = trimmed.count { it == '{' || it == '}' || it == ';' }
      if (codePunctuation >= 3 && trimmed.contains('(') && trimmed.contains(')')) {
        return true
      }
    }
    return false
  }

  fun isPrimarilyCodeArchive(attachments: List<PendingAttachment>): Boolean {
    if (attachments.isEmpty()) return false
    val textOrCodeCandidates = attachments.filter { it.type == AttachmentTypes.TEXT }
    if (textOrCodeCandidates.isEmpty()) return false
    val codeCount = textOrCodeCandidates.count { isCodeFileName(it.displayName) }
    if (codeCount == 0) return false
    return (codeCount.toFloat() / attachments.size.toFloat()) > 0.70f
  }

  fun defaultFileNameForLanguage(language: String): String {
    return when (language.trim().lowercase()) {
      "kotlin", "kt", "kts" -> "Untitled.kt"
      "java" -> "Main.java"
      "python", "py" -> "script.py"
      "javascript", "js" -> "index.js"
      "jsx" -> "Component.jsx"
      "typescript", "ts" -> "index.ts"
      "tsx" -> "Component.tsx"
      "xml" -> "layout.xml"
      "html", "htm" -> "index.html"
      "css", "scss" -> "styles.css"
      "json" -> "data.json"
      "yaml", "yml" -> "config.yaml"
      "sql" -> "query.sql"
      "bash", "sh", "shell", "zsh" -> "script.sh"
      "rust", "rs" -> "main.rs"
      "go", "golang" -> "main.go"
      "swift" -> "Main.swift"
      "cpp", "c++", "cc" -> "main.cpp"
      "c" -> "main.c"
      "dart" -> "main.dart"
      "md", "markdown" -> "README.md"
      else -> "snippet.txt"
    }
  }

  data class CombinedTextResult(
    val combinedText: String,
    val includedNames: List<String>,
    val excludedNames: List<String>,
  )

  /**
   * Formats text/code attachments into the prompt while respecting [maxTotalChars]. When files
   * exceed the character budget, appends an explicit manifest listing included and omitted file
   * names so neither the model nor the user experiences silent truncation.
   */
  fun assembleCombinedTextAttachmentsWithCap(
    baseContent: String,
    textAttachments: List<Pair<String, String>>,
    maxTotalChars: Int = 180_000,
  ): CombinedTextResult {
    if (textAttachments.isEmpty()) {
      return CombinedTextResult(
        combinedText = baseContent,
        includedNames = emptyList(),
        excludedNames = emptyList(),
      )
    }

    val sb = StringBuilder()
    if (baseContent.isNotBlank()) {
      sb.append(baseContent.trimEnd())
    }

    val included = ArrayList<String>(textAttachments.size)
    val excluded = ArrayList<String>()

    for ((displayName, content) in textAttachments) {
      val formatted = AttachmentProcessor.formatTextAttachmentForPrompt(displayName, content)
      val separatorLen = if (sb.isNotEmpty()) 2 else 0
      if (included.isEmpty() || sb.length + separatorLen + formatted.length <= maxTotalChars) {
        if (sb.isNotEmpty()) sb.append("\n\n")
        if (sb.length + formatted.length <= maxTotalChars) {
          sb.append(formatted)
          included.add(displayName)
        } else {
          val budget = (maxTotalChars - sb.length - 64).coerceAtLeast(256)
          val truncatedBody = content.take(budget)
          sb.append(
            AttachmentProcessor.formatTextAttachmentForPrompt(
              displayName,
              "$truncatedBody\n... [truncated due to prompt limit]",
            )
          )
          included.add("$displayName (truncated)")
        }
      } else {
        excluded.add(displayName)
      }
    }

    if (excluded.isNotEmpty()) {
      sb.append("\n\n")
      sb.append("[Attachment manifest — prompt size limit reached]\n")
      sb.append("Included (${included.size}): ${included.joinToString(", ")}\n")
      sb.append("Omitted (${excluded.size}): ${excluded.joinToString(", ")}")
    }

    return CombinedTextResult(
      combinedText = sb.toString(),
      includedNames = included,
      excludedNames = excluded,
    )
  }
}
