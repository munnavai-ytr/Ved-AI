package com.example.data.remote

import android.util.Log
import com.example.BuildConfig
import com.example.data.preferences.UserPreferencesRepository
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.Storage
import io.github.jan.supabase.storage.UploadStatus
import io.github.jan.supabase.storage.storage
import io.github.jan.supabase.storage.uploadAsFlow
import io.ktor.http.ContentType
import java.io.File
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Build-time Supabase configuration wired via Secrets Gradle Plugin (`BuildConfig.SUPABASE_URL`
 * and `BuildConfig.SUPABASE_ANON_KEY`).
 *
 * Manual dashboard setup is required before using cloud attachment offload — see `SUPABASE_SETUP.md`
 * and `supabase/migrations/001_chat_attachments_storage.sql` for bucket creation and RLS policies:
 *   1. Enable Anonymous Sign-Ins in Supabase Authentication -> Providers.
 *   2. Run `supabase/migrations/001_chat_attachments_storage.sql` in the Supabase SQL Editor to
 *      create the `chat-attachments` bucket and per-user RLS policies (`<auth.uid()>/<id>/<file>`).
 *   3. Configure `SUPABASE_URL` and `SUPABASE_ANON_KEY` in GitHub Secrets / AI Studio Secrets panel.
 */
object SupabaseConfig {
  const val ATTACHMENTS_BUCKET = "chat-attachments"
  private const val PLACEHOLDER_URL = "MY_SUPABASE_URL"
  private const val PLACEHOLDER_ANON_KEY = "MY_SUPABASE_ANON_KEY"

  val supabaseUrl: String
    get() =
      BuildConfig.SUPABASE_URL
        .trim()
        .takeIf { it.isNotEmpty() && it != PLACEHOLDER_URL }
        .orEmpty()

  val supabaseAnonKey: String
    get() =
      BuildConfig.SUPABASE_ANON_KEY
        .trim()
        .takeIf { it.isNotEmpty() && it != PLACEHOLDER_ANON_KEY }
        .orEmpty()

  val isConfigured: Boolean
    get() = supabaseUrl.startsWith("https://", ignoreCase = true) && supabaseAnonKey.isNotEmpty()
}

/**
 * Manages anonymous Supabase Auth sessions (persisted in DataStore) and background large-file
 * uploads to the `chat-attachments` Supabase Storage bucket.
 */
open class SupabaseStorageManager(
  private val preferencesRepository: UserPreferencesRepository,
) {
  private val authMutex = Mutex()
  @Volatile private var cachedClient: SupabaseClient? = null

  private fun getOrCreateClient(): SupabaseClient? {
    if (!SupabaseConfig.isConfigured) return null
    cachedClient?.let { return it }
    return synchronized(this) {
      cachedClient?.let { return it }
      createSupabaseClient(
          supabaseUrl = SupabaseConfig.supabaseUrl,
          supabaseKey = SupabaseConfig.supabaseAnonKey,
        ) {
          requestTimeout = 5.minutes
          install(Auth)
          install(Storage)
          install(Postgrest)
        }
        .also { cachedClient = it }
    }
  }

  /**
   * Ensures an anonymous Supabase user session is active and returns the anonymous `auth.uid()`,
   * persisting the resulting ID in DataStore across launches.
   */
  open suspend fun ensureAnonymousSession(): Result<String> =
    withContext(Dispatchers.IO) {
      val client =
        getOrCreateClient()
          ?: return@withContext Result.failure(
            IllegalStateException(
              "Supabase is not configured. Add SUPABASE_URL and SUPABASE_ANON_KEY secrets (see SUPABASE_SETUP.md)."
            )
          )

      authMutex.withLock {
        runCatching {
          // Wait briefly for Auth plugin to load any persisted session from storage
          runCatching { client.auth.awaitInitialization() }

          val existingUserId = client.auth.currentUserOrNull()?.id
          if (!existingUserId.isNullOrBlank()) {
            persistUserIdIfChanged(existingUserId)
            return@runCatching existingUserId
          }

          client.auth.signInAnonymously()
          val signedInId =
            client.auth.currentUserOrNull()?.id
              ?: throw IllegalStateException("Supabase anonymous sign-in returned no user ID.")
          persistUserIdIfChanged(signedInId)
          Log.i(TAG, "Authenticated anonymous Supabase session uid=${signedInId.take(8)}…")
          signedInId
        }
      }
    }

  /**
   * Best-effort warm-up called at app startup so the anonymous session is ready before large
   * attachments are selected. Fails silently when unconfigured or offline.
   */
  suspend fun warmUpAnonymousSession() {
    if (!SupabaseConfig.isConfigured) return
    ensureAnonymousSession().onFailure { err ->
      Log.w(TAG, "Deferred Supabase anonymous session warm-up: ${err.message}")
    }
  }

  /**
   * Uploads [localPath] into `<anonUserId>/<attachmentId>/<sanitizedDisplayName>` inside
   * [SupabaseConfig.ATTACHMENTS_BUCKET], emitting normalized progress `[0f, 1f]` and returning a
   * signed (or public fallback) URL.
   */
  open suspend fun uploadAttachment(
    attachmentId: String,
    localPath: String,
    displayName: String,
    mimeType: String,
    onProgress: (Float) -> Unit = {},
  ): Result<String> =
    withContext(Dispatchers.IO) {
      val client =
        getOrCreateClient()
          ?: return@withContext Result.failure(
            IllegalStateException(
              "Supabase is not configured. Large files (>15 MB) require SUPABASE_URL and SUPABASE_ANON_KEY."
            )
          )

      val file = File(localPath)
      if (!file.exists() || file.length() <= 0L) {
        return@withContext Result.failure(IllegalArgumentException("Local attachment file is missing."))
      }

      val userIdResult = ensureAnonymousSession()
      val userId = userIdResult.getOrElse { return@withContext Result.failure(it) }

      val objectPath = buildObjectPath(userId, attachmentId, displayName)
      runCatching {
        val bucket = client.storage.from(SupabaseConfig.ATTACHMENTS_BUCKET)
        val parsedContentType =
          runCatching { ContentType.parse(mimeType) }.getOrDefault(ContentType.Application.OctetStream)

        bucket
          .uploadAsFlow(objectPath, file) {
            upsert = true
            contentType = parsedContentType
          }
          .collect { status ->
            when (status) {
              is UploadStatus.Progress -> {
                val total = status.contentLength
                if (total > 0L) {
                  val fraction =
                    (status.totalBytesSend.toFloat() / total.toFloat()).coerceIn(0f, 0.99f)
                  onProgress(fraction)
                }
              }
              is UploadStatus.Success -> {
                onProgress(1f)
              }
            }
          }

        runCatching { bucket.createSignedUrl(path = objectPath, expiresIn = 365.days) }
          .getOrElse { bucket.publicUrl(objectPath) }
      }
    }

  private suspend fun persistUserIdIfChanged(userId: String) {
    val stored = runCatching { preferencesRepository.preferencesFlow.first().supabaseAnonymousUserId }.getOrNull()
    if (stored != userId) {
      preferencesRepository.setSupabaseAnonymousUserId(userId)
    }
  }

  companion object {
    private const val TAG = "SupabaseStorageManager"
    private val UNSAFE_PATH_CHARS = Regex("[^A-Za-z0-9._-]")

    internal fun buildObjectPath(
      userId: String,
      attachmentId: String,
      displayName: String,
    ): String {
      val safeName =
        displayName
          .substringAfterLast('/')
          .substringAfterLast('\\')
          .replace(UNSAFE_PATH_CHARS, "_")
          .trim('_')
          .ifBlank { "attachment.bin" }
          .take(80)
      return "$userId/$attachmentId/$safeName"
    }
  }
}
