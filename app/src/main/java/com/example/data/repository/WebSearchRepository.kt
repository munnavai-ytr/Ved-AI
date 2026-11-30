package com.example.data.repository

import com.example.data.preferences.UserPreferencesRepository
import com.example.data.remote.SerpApiService
import com.example.data.remote.TavilyApiService
import com.example.data.remote.TavilySearchRequest
import com.example.data.remote.WebSearchResult
import com.example.data.security.ApiKeyStore
import com.example.data.security.ToolApiKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/**
 * Coordinates live web search queries across Tavily and SerpAPI using user-supplied encrypted keys,
 * supporting explicit provider preference or automatic fallback (`tavily -> serpapi`).
 */
class WebSearchRepository(
  private val tavilyApi: TavilyApiService,
  private val serpApi: SerpApiService,
  private val apiKeyStore: ApiKeyStore,
  private val preferencesRepository: UserPreferencesRepository,
) {

  suspend fun hasAnySearchKey(): Boolean =
    apiKeyStore.hasToolKey(ToolApiKey.TAVILY) || apiKeyStore.hasToolKey(ToolApiKey.SERP_API)

  suspend fun search(query: String): Result<List<WebSearchResult>> =
    withContext(Dispatchers.IO) {
      val trimmedQuery = query.trim()
      if (trimmedQuery.isEmpty()) {
        return@withContext Result.failure(IllegalArgumentException("Search query cannot be empty."))
      }

      val prefs = preferencesRepository.preferencesFlow.first()
      val tavilyKey = apiKeyStore.getToolKey(ToolApiKey.TAVILY)
      val serpKey = apiKeyStore.getToolKey(ToolApiKey.SERP_API)

      when (prefs.preferredSearchProvider.lowercase()) {
        PROVIDER_TAVILY -> {
          if (tavilyKey.isBlank()) {
            return@withContext Result.failure(
              IllegalStateException("Tavily API key is not configured.")
            )
          }
          searchWithTavily(trimmedQuery, tavilyKey)
        }
        PROVIDER_SERPAPI -> {
          if (serpKey.isBlank()) {
            return@withContext Result.failure(
              IllegalStateException("SerpAPI key is not configured.")
            )
          }
          searchWithSerpApi(trimmedQuery, serpKey)
        }
        else -> {
          // Auto: try Tavily first, fall back to SerpAPI if Tavily fails or has no key.
          if (tavilyKey.isBlank() && serpKey.isBlank()) {
            return@withContext Result.failure(
              IllegalStateException("No search API key configured in Settings.")
            )
          }
          var lastError: Throwable? = null
          if (tavilyKey.isNotBlank()) {
            val tavilyResult = searchWithTavily(trimmedQuery, tavilyKey)
            if (tavilyResult.isSuccess) {
              return@withContext tavilyResult
            }
            lastError = tavilyResult.exceptionOrNull()
          }
          if (serpKey.isNotBlank()) {
            val serpResult = searchWithSerpApi(trimmedQuery, serpKey)
            if (serpResult.isSuccess) {
              return@withContext serpResult
            }
            lastError = serpResult.exceptionOrNull() ?: lastError
          }
          Result.failure(
            lastError ?: IllegalStateException("Web search failed across configured providers.")
          )
        }
      }
    }

  private suspend fun searchWithTavily(query: String, apiKey: String): Result<List<WebSearchResult>> =
    runCatching {
      val response =
        tavilyApi.search(
          TavilySearchRequest(
            apiKey = apiKey,
            query = query,
            searchDepth = "basic",
            maxResults = MAX_RESULTS,
          )
        )
      response.results
        .asSequence()
        .mapNotNull { item ->
          val url = item.url?.trim().orEmpty()
          if (url.isBlank()) return@mapNotNull null
          WebSearchResult(
            title = item.title?.trim().orEmpty().ifBlank { url },
            url = url,
            snippet = item.content?.trim().orEmpty().replace('\n', ' ').take(MAX_SNIPPET_CHARS),
          )
        }
        .take(MAX_RESULTS)
        .toList()
    }.recoverCatching { err ->
      throw IllegalStateException(formatHttpFailure("Tavily", err), err)
    }

  private suspend fun searchWithSerpApi(
    query: String,
    apiKey: String,
  ): Result<List<WebSearchResult>> =
    runCatching {
      val response = serpApi.search(query = query, apiKey = apiKey, engine = "google", num = MAX_RESULTS)
      if (!response.error.isNullOrBlank()) {
        throw IllegalStateException(response.error)
      }
      response.organicResults
        .asSequence()
        .mapNotNull { item ->
          val url = item.link?.trim().orEmpty()
          if (url.isBlank()) return@mapNotNull null
          WebSearchResult(
            title = item.title?.trim().orEmpty().ifBlank { url },
            url = url,
            snippet = item.snippet?.trim().orEmpty().replace('\n', ' ').take(MAX_SNIPPET_CHARS),
          )
        }
        .take(MAX_RESULTS)
        .toList()
    }.recoverCatching { err ->
      throw IllegalStateException(formatHttpFailure("SerpAPI", err), err)
    }

  private fun formatHttpFailure(providerName: String, err: Throwable): String {
    if (err is HttpException) {
      return when (err.code()) {
        401,
        403 -> "$providerName authentication failed (${err.code()}). Check your key in Settings."
        429 -> "$providerName rate limit reached (429)."
        else -> "$providerName request failed (HTTP ${err.code()})."
      }
    }
    return err.message?.takeIf { it.isNotBlank() } ?: "$providerName search error"
  }

  companion object {
    const val PROVIDER_AUTO = "auto"
    const val PROVIDER_TAVILY = "tavily"
    const val PROVIDER_SERPAPI = "serpapi"
    private const val MAX_RESULTS = 5
    private const val MAX_SNIPPET_CHARS = 320
  }
}
