package com.example.data.remote

import androidx.compose.runtime.Immutable
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

@Immutable
@Serializable
data class WebSearchResult(
  val title: String,
  val url: String,
  val snippet: String,
)

@JsonClass(generateAdapter = true)
data class TavilySearchRequest(
  @param:Json(name = "api_key") val apiKey: String,
  val query: String,
  @param:Json(name = "search_depth") val searchDepth: String = "basic",
  @param:Json(name = "max_results") val maxResults: Int = 5,
)

@JsonClass(generateAdapter = true)
data class TavilySearchResponse(
  val query: String? = null,
  val results: List<TavilyResultDto> = emptyList(),
)

@JsonClass(generateAdapter = true)
data class TavilyResultDto(
  val title: String? = null,
  val url: String? = null,
  val content: String? = null,
)

interface TavilyApiService {
  @POST("search")
  suspend fun search(@Body request: TavilySearchRequest): TavilySearchResponse
}

@JsonClass(generateAdapter = true)
data class SerpApiResponse(
  @param:Json(name = "organic_results") val organicResults: List<SerpApiOrganicResultDto> = emptyList(),
  val error: String? = null,
)

@JsonClass(generateAdapter = true)
data class SerpApiOrganicResultDto(
  val title: String? = null,
  val link: String? = null,
  val snippet: String? = null,
)

interface SerpApiService {
  @GET("search.json")
  suspend fun search(
    @Query("q") query: String,
    @Query("api_key") apiKey: String,
    @Query("engine") engine: String = "google",
    @Query("num") num: Int = 5,
  ): SerpApiResponse
}
