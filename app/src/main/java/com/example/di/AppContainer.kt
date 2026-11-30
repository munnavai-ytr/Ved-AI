package com.example.di

import android.content.Context
import com.example.data.local.VedDatabase
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.remote.E2bApiService
import com.example.data.remote.GeminiApiService
import com.example.data.remote.GeminiFilesApiService
import com.example.data.remote.GeminiFilesUploader
import com.example.data.remote.OpenRouterApiService
import com.example.data.remote.SerpApiService
import com.example.data.remote.StreamingAiClient
import com.example.data.remote.SupabaseStorageManager
import com.example.data.remote.TavilyApiService
import com.example.data.repository.ChatRepository
import com.example.data.repository.CodeSandboxRepository
import com.example.data.repository.WebSearchRepository
import com.example.data.security.ApiKeyStore
import com.example.service.AiGenerationCoordinator
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/**
 * Lightweight manual dependency container for fast cold start and zero DI reflection overhead.
 * Separates bounded SSE streaming, non-streaming RPC, and large-file upload OkHttp pools so no
 * socket read can hang indefinitely.
 */
class AppContainer(context: Context) {
  private val appContext = context.applicationContext

  private val sharedConnectionPool = ConnectionPool(5, 5, TimeUnit.MINUTES)

  val streamingOkHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(50, TimeUnit.SECONDS)
      .writeTimeout(30, TimeUnit.SECONDS)
      .callTimeout(0, TimeUnit.SECONDS)
      .connectionPool(sharedConnectionPool)
      .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
      .retryOnConnectionFailure(false)
      .build()
  }

  val standardOkHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(30, TimeUnit.SECONDS)
      .writeTimeout(30, TimeUnit.SECONDS)
      .callTimeout(45, TimeUnit.SECONDS)
      .connectionPool(sharedConnectionPool)
      .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
      .retryOnConnectionFailure(false)
      .build()
  }

  val uploadOkHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(20, TimeUnit.SECONDS)
      .readTimeout(120, TimeUnit.SECONDS)
      .writeTimeout(120, TimeUnit.SECONDS)
      .callTimeout(0, TimeUnit.SECONDS)
      .connectionPool(sharedConnectionPool)
      .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
      .retryOnConnectionFailure(false)
      .build()
  }

  val okHttpClient: OkHttpClient
    get() = standardOkHttpClient

  private val moshi: Moshi by lazy {
    Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
  }

  private val geminiApi: GeminiApiService by lazy {
    Retrofit.Builder()
      .baseUrl("https://generativelanguage.googleapis.com/")
      .client(standardOkHttpClient)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(GeminiApiService::class.java)
  }

  private val geminiFilesApi: GeminiFilesApiService by lazy {
    Retrofit.Builder()
      .baseUrl("https://generativelanguage.googleapis.com/")
      .client(uploadOkHttpClient)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(GeminiFilesApiService::class.java)
  }

  private val openRouterApi: OpenRouterApiService by lazy {
    Retrofit.Builder()
      .baseUrl("https://openrouter.ai/")
      .client(standardOkHttpClient)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(OpenRouterApiService::class.java)
  }

  private val tavilyApi: TavilyApiService by lazy {
    Retrofit.Builder()
      .baseUrl("https://api.tavily.com/")
      .client(standardOkHttpClient)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(TavilyApiService::class.java)
  }

  private val serpApi: SerpApiService by lazy {
    Retrofit.Builder()
      .baseUrl("https://serpapi.com/")
      .client(standardOkHttpClient)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(SerpApiService::class.java)
  }

  private val e2bApi: E2bApiService by lazy {
    Retrofit.Builder()
      .baseUrl("https://api.e2b.app/")
      .client(standardOkHttpClient)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(E2bApiService::class.java)
  }

  private val sandboxOkHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(65, TimeUnit.SECONDS)
      .writeTimeout(30, TimeUnit.SECONDS)
      .callTimeout(70, TimeUnit.SECONDS)
      .connectionPool(sharedConnectionPool)
      .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
      .retryOnConnectionFailure(false)
      .build()
  }

  val webSearchRepository: WebSearchRepository by lazy {
    WebSearchRepository(
      tavilyApi = tavilyApi,
      serpApi = serpApi,
      apiKeyStore = apiKeyStore,
      preferencesRepository = preferencesRepository,
    )
  }

  val codeSandboxRepository: CodeSandboxRepository by lazy {
    CodeSandboxRepository(
      e2bApi = e2bApi,
      okHttpClient = sandboxOkHttpClient,
      apiKeyStore = apiKeyStore,
    )
  }

  val database: VedDatabase by lazy { VedDatabase.create(appContext) }

  val preferencesRepository: UserPreferencesRepository by lazy {
    UserPreferencesRepository(appContext)
  }

  val apiKeyStore: ApiKeyStore by lazy { ApiKeyStore(appContext) }

  val supabaseStorageManager: SupabaseStorageManager by lazy {
    SupabaseStorageManager(preferencesRepository)
  }

  val geminiFilesUploader: GeminiFilesUploader by lazy {
    GeminiFilesUploader(geminiFilesApi)
  }

  private val streamingAiClient: StreamingAiClient by lazy {
    StreamingAiClient(
      okHttpClient = streamingOkHttpClient,
      nonStreamingClient = standardOkHttpClient,
    )
  }

  val chatRepository: ChatRepository by lazy {
    ChatRepository(
      appContext = appContext,
      chatDao = database.chatDao(),
      memoryDao = database.memoryDao(),
      skillDao = database.skillDao(),
      streamingClient = streamingAiClient,
      geminiApi = geminiApi,
      openRouterApi = openRouterApi,
      apiKeyStore = apiKeyStore,
      preferencesRepository = preferencesRepository,
      supabaseStorageManager = supabaseStorageManager,
      geminiFilesUploader = geminiFilesUploader,
      webSearchRepository = webSearchRepository,
      codeSandboxRepository = codeSandboxRepository,
    )
  }

  val aiGenerationCoordinator: AiGenerationCoordinator by lazy {
    AiGenerationCoordinator(
      appContext = appContext,
      repository = chatRepository,
    )
  }
}
