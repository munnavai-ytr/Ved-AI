package com.example.data.remote

import com.example.data.model.FallbackOpenRouterModels
import com.example.data.model.ModelCapabilities
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import retrofit2.http.GET

@JsonClass(generateAdapter = true)
data class OpenRouterModelsResponse(
  @param:Json(name = "data") val data: List<OpenRouterModelDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class OpenRouterModelDto(
  @param:Json(name = "id") val id: String,
  @param:Json(name = "name") val name: String? = null,
  @param:Json(name = "context_length") val contextLength: Int? = null,
  @param:Json(name = "pricing") val pricing: OpenRouterPricingDto? = null,
  @param:Json(name = "architecture") val architecture: OpenRouterArchitectureDto? = null,
)

@JsonClass(generateAdapter = true)
data class OpenRouterArchitectureDto(
  @param:Json(name = "modality") val modality: String? = null,
  @param:Json(name = "input_modalities") val inputModalities: List<String>? = null,
  @param:Json(name = "output_modalities") val outputModalities: List<String>? = null,
)

@JsonClass(generateAdapter = true)
data class OpenRouterPricingDto(
  @param:Json(name = "prompt") val prompt: String? = null,
  @param:Json(name = "completion") val completion: String? = null,
)

/**
 * Extracts supported input modalities from OpenRouter's `/api/v1/models` `architecture` metadata.
 * Never assumes vision or audio/video support when metadata is absent or text-only.
 */
object OpenRouterCapabilityParser {
  private val TOKEN_SPLIT_REGEX = Regex("[+,\\s]+")

  fun parse(dto: OpenRouterModelDto): ModelCapabilities {
    val arch = dto.architecture
    val inputModalities =
      arch?.inputModalities
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.toSet()
        .orEmpty()

    if (inputModalities.isNotEmpty()) {
      return ModelCapabilities(
        supportsImage = "image" in inputModalities,
        supportsAudio = "audio" in inputModalities,
        supportsVideo = "video" in inputModalities,
        supportsPdfNative = "file" in inputModalities || "pdf" in inputModalities,
      )
    }

    val rawModality = arch?.modality?.trim()?.lowercase().orEmpty()
    if (rawModality.isNotEmpty()) {
      val inputPart = rawModality.substringBefore("->")
      val tokens =
        inputPart
          .split(TOKEN_SPLIT_REGEX)
          .map { it.trim() }
          .filter { it.isNotEmpty() }
          .toSet()
      if (tokens.isNotEmpty()) {
        return ModelCapabilities(
          supportsImage = "image" in tokens,
          supportsAudio = "audio" in tokens,
          supportsVideo = "video" in tokens,
          supportsPdfNative = "file" in tokens || "pdf" in tokens,
        )
      }
    }

    return FallbackOpenRouterModels.firstOrNull { it.id == dto.id }?.capabilities
      ?: ModelCapabilities.TEXT_ONLY
  }
}

/**
 * Retrofit service for OpenRouter catalog metadata.
 */
interface OpenRouterApiService {
  @GET("api/v1/models")
  suspend fun getModels(): OpenRouterModelsResponse
}
