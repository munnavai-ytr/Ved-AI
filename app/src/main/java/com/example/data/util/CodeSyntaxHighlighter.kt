package com.example.data.util

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.example.ui.theme.VedSyntaxColors

/**
 * Lightweight, pure-Kotlin regex syntax highlighter for fenced code blocks in Jetpack Compose.
 * Supports Kotlin, Python, JavaScript/TypeScript, Java, XML/HTML, JSON, SQL, and Bash with
 * zero external parser overhead.
 */
object CodeSyntaxHighlighter {

  private const val MAX_HIGHLIGHT_CHARS = 24_000

  private enum class Lang {
    KOTLIN,
    JAVA,
    PYTHON,
    JS_TS,
    XML_HTML,
    JSON,
    SQL,
    BASH,
    GENERIC,
  }

  private val KOTLIN_KEYWORDS =
    setOf(
      "package", "import", "class", "interface", "object", "fun", "val", "var", "if", "else",
      "when", "for", "while", "do", "return", "break", "continue", "throw", "try", "catch",
      "finally", "in", "is", "as", "by", "true", "false", "null", "this", "super", "data",
      "sealed", "enum", "annotation", "private", "public", "protected", "internal", "open",
      "override", "abstract", "companion", "suspend", "inline", "lateinit", "const", "typealias",
    )

  private val JAVA_KEYWORDS =
    setOf(
      "package", "import", "class", "interface", "enum", "extends", "implements", "void", "int",
      "long", "double", "float", "boolean", "char", "byte", "short", "if", "else", "switch",
      "case", "default", "for", "while", "do", "return", "break", "continue", "throw", "throws",
      "try", "catch", "finally", "new", "static", "final", "private", "public", "protected",
      "abstract", "synchronized", "true", "false", "null", "this", "super", "record", "var",
    )

  private val PYTHON_KEYWORDS =
    setOf(
      "def", "class", "import", "from", "as", "if", "elif", "else", "for", "while", "break",
      "continue", "return", "yield", "try", "except", "finally", "raise", "with", "pass",
      "lambda", "async", "await", "in", "is", "not", "and", "or", "True", "False", "None",
      "global", "nonlocal", "assert", "del",
    )

  private val JS_TS_KEYWORDS =
    setOf(
      "import", "export", "from", "default", "function", "const", "let", "var", "if", "else",
      "switch", "case", "for", "while", "do", "return", "break", "continue", "throw", "try",
      "catch", "finally", "new", "class", "extends", "implements", "interface", "type", "enum",
      "async", "await", "typeof", "instanceof", "in", "of", "true", "false", "null", "undefined",
      "this", "super", "readonly", "public", "private", "protected",
    )

  private val SQL_KEYWORDS =
    setOf(
      "select", "from", "where", "insert", "into", "values", "update", "set", "delete",
      "create", "table", "alter", "drop", "index", "if", "not", "exists", "join", "inner",
      "left", "right", "on", "group", "by", "order", "asc", "desc", "limit", "offset",
      "and", "or", "in", "is", "null", "as", "distinct", "primary", "key", "foreign",
      "references", "cascade", "default", "unique", "having", "union", "all",
    )

  private val BASH_KEYWORDS =
    setOf(
      "if", "then", "else", "elif", "fi", "for", "do", "done", "while", "case", "esac", "in",
      "function", "return", "export", "local", "echo", "exit", "cd", "ls", "grep", "curl",
      "chmod", "mkdir", "rm", "cp", "mv", "cat", "true", "false",
    )

  private val C_STYLE_REGEX =
    Regex(
      """(//[^\n]*|/\*[\s\S]*?\*/)|("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`)|(@[A-Za-z_][A-Za-z0-9_]*)|(\b\d+(?:\.\d+)?[fFlLuU]?\b|\b0x[0-9a-fA-F]+\b)|(\b[A-Za-z_][A-Za-z0-9_]*\b)(?=\s*\()|(\b[A-Z][A-Za-z0-9_]*\b)|(\b[A-Za-z_][A-Za-z0-9_]*\b)"""
    )

  private val HASH_LANG_REGEX =
    Regex(
      """(#[^\n]*)|("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')|(@[A-Za-z_][A-Za-z0-9_]*|\$[A-Za-z_][A-Za-z0-9_]*|\$\{[^}]+\})|(\b\d+(?:\.\d+)?\b)|(\b[A-Za-z_][A-Za-z0-9_]*\b)(?=\s*\()|(\b[A-Z][A-Za-z0-9_]*\b)|(\b[A-Za-z_][A-Za-z0-9_]*\b)"""
    )

  private val SQL_REGEX =
    Regex(
      """(--[^\n]*|/\*[\s\S]*?\*/)|('(?:''|[^'])*'|"[^"]*")|(\b\d+(?:\.\d+)?\b)|(\b[A-Za-z_][A-Za-z0-9_]*\b)(?=\s*\()|(\b[A-Za-z_][A-Za-z0-9_]*\b)"""
    )

  private val XML_REGEX =
    Regex(
      """(<!--[\s\S]*?-->)|("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')|(</?[A-Za-z_:][A-Za-z0-9_.:-]*|/?>)|(\b[A-Za-z_:][A-Za-z0-9_.:-]*(?==))"""
    )

  private val JSON_REGEX =
    Regex(
      """("(?:\\.|[^"\\])*")(\s*:)?|(\b(?:true|false|null)\b)|(-?\b\d+(?:\.\d+)?(?:[eE][+-]?\d+)?\b)"""
    )

  fun highlight(code: String, language: String, colors: VedSyntaxColors): AnnotatedString {
    if (code.isEmpty() || code.length > MAX_HIGHLIGHT_CHARS) {
      return AnnotatedString(code)
    }
    return when (resolveLang(language)) {
      Lang.KOTLIN -> highlightTokenStream(code, C_STYLE_REGEX, KOTLIN_KEYWORDS, colors, false)
      Lang.JAVA -> highlightTokenStream(code, C_STYLE_REGEX, JAVA_KEYWORDS, colors, false)
      Lang.JS_TS -> highlightTokenStream(code, C_STYLE_REGEX, JS_TS_KEYWORDS, colors, false)
      Lang.PYTHON -> highlightTokenStream(code, HASH_LANG_REGEX, PYTHON_KEYWORDS, colors, false)
      Lang.BASH -> highlightTokenStream(code, HASH_LANG_REGEX, BASH_KEYWORDS, colors, false)
      Lang.SQL -> highlightSql(code, colors)
      Lang.XML_HTML -> highlightXml(code, colors)
      Lang.JSON -> highlightJson(code, colors)
      Lang.GENERIC -> highlightTokenStream(code, C_STYLE_REGEX, KOTLIN_KEYWORDS + JS_TS_KEYWORDS, colors, false)
    }
  }

  private fun resolveLang(language: String): Lang {
    return when (language.trim().lowercase()) {
      "kotlin", "kt", "kts" -> Lang.KOTLIN
      "java" -> Lang.JAVA
      "python", "py" -> Lang.PYTHON
      "javascript", "js", "jsx", "typescript", "ts", "tsx" -> Lang.JS_TS
      "xml", "html", "htm", "svg" -> Lang.XML_HTML
      "json", "jsonc" -> Lang.JSON
      "sql", "sqlite", "postgres", "postgresql" -> Lang.SQL
      "bash", "sh", "shell", "zsh" -> Lang.BASH
      else -> Lang.GENERIC
    }
  }

  private fun highlightTokenStream(
    code: String,
    regex: Regex,
    keywords: Set<String>,
    colors: VedSyntaxColors,
    caseInsensitiveKeywords: Boolean,
  ): AnnotatedString = buildAnnotatedString {
    append(code)
    for (match in regex.findAll(code)) {
      val start = match.range.first
      val end = match.range.last + 1
      when {
        match.groups[1] != null -> {
          addStyle(SpanStyle(color = colors.comment, fontStyle = FontStyle.Italic), start, end)
        }
        match.groups[2] != null -> {
          addStyle(SpanStyle(color = colors.string), start, end)
        }
        match.groups[3] != null -> {
          addStyle(SpanStyle(color = colors.typeOrTag), start, end)
        }
        match.groups[4] != null -> {
          addStyle(SpanStyle(color = colors.number), start, end)
        }
        match.groups[5] != null -> {
          val word = match.groups[5]!!.value
          val isKw =
            if (caseInsensitiveKeywords) word.lowercase() in keywords else word in keywords
          if (isKw) {
            addStyle(SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium), start, end)
          } else {
            addStyle(SpanStyle(color = colors.function), start, end)
          }
        }
        match.groups[6] != null -> {
          val word = match.groups[6]!!.value
          val isKw =
            if (caseInsensitiveKeywords) word.lowercase() in keywords else word in keywords
          if (isKw) {
            addStyle(SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium), start, end)
          } else {
            addStyle(SpanStyle(color = colors.typeOrTag), start, end)
          }
        }
        match.groups[7] != null -> {
          val word = match.groups[7]!!.value
          val isKw =
            if (caseInsensitiveKeywords) word.lowercase() in keywords else word in keywords
          if (isKw) {
            addStyle(SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium), start, end)
          }
        }
      }
    }
  }

  private fun highlightSql(code: String, colors: VedSyntaxColors): AnnotatedString =
    buildAnnotatedString {
      append(code)
      for (match in SQL_REGEX.findAll(code)) {
        val start = match.range.first
        val end = match.range.last + 1
        when {
          match.groups[1] != null ->
            addStyle(SpanStyle(color = colors.comment, fontStyle = FontStyle.Italic), start, end)
          match.groups[2] != null -> addStyle(SpanStyle(color = colors.string), start, end)
          match.groups[3] != null -> addStyle(SpanStyle(color = colors.number), start, end)
          match.groups[4] != null -> {
            val word = match.groups[4]!!.value.lowercase()
            if (word in SQL_KEYWORDS) {
              addStyle(SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium), start, end)
            } else {
              addStyle(SpanStyle(color = colors.function), start, end)
            }
          }
          match.groups[5] != null -> {
            if (match.groups[5]!!.value.lowercase() in SQL_KEYWORDS) {
              addStyle(SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium), start, end)
            }
          }
        }
      }
    }

  private fun highlightXml(code: String, colors: VedSyntaxColors): AnnotatedString =
    buildAnnotatedString {
      append(code)
      for (match in XML_REGEX.findAll(code)) {
        val start = match.range.first
        val end = match.range.last + 1
        when {
          match.groups[1] != null ->
            addStyle(SpanStyle(color = colors.comment, fontStyle = FontStyle.Italic), start, end)
          match.groups[2] != null -> addStyle(SpanStyle(color = colors.string), start, end)
          match.groups[3] != null ->
            addStyle(SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium), start, end)
          match.groups[4] != null -> addStyle(SpanStyle(color = colors.typeOrTag), start, end)
        }
      }
    }

  private fun highlightJson(code: String, colors: VedSyntaxColors): AnnotatedString =
    buildAnnotatedString {
      append(code)
      for (match in JSON_REGEX.findAll(code)) {
        when {
          match.groups[1] != null -> {
            val g = match.groups[1]!!
            val color = if (match.groups[2] != null) colors.typeOrTag else colors.string
            addStyle(SpanStyle(color = color), g.range.first, g.range.last + 1)
          }
          match.groups[3] != null -> {
            val g = match.groups[3]!!
            addStyle(
              SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium),
              g.range.first,
              g.range.last + 1,
            )
          }
          match.groups[4] != null -> {
            val g = match.groups[4]!!
            addStyle(SpanStyle(color = colors.number), g.range.first, g.range.last + 1)
          }
        }
      }
    }
}
