package com.example.data.preferences

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.AiProvider
import com.example.data.model.FallbackGeminiModels
import com.example.data.model.FallbackOpenRouterModels
import com.example.data.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.vedDataStore: DataStore<Preferences> by preferencesDataStore(name = "ved_prefs")

/**
 * Snapshot of persisted user preferences.
 */
@Immutable
data class UserPreferences(
  val activeProvider: AiProvider = AiProvider.GEMINI,
  val geminiModel: String = FallbackGeminiModels.first().id,
  val openRouterModel: String = FallbackOpenRouterModels.first().id,
  val themeMode: ThemeMode = ThemeMode.SYSTEM,
  val onboardingCompleted: Boolean = false,
  val systemPrompt: String = "",
  val showSuggestedReplies: Boolean = true,
  val voiceInputLanguage: String = "system",
  val supabaseAnonymousUserId: String = "",
  val webSearchEnabled: Boolean = false,
  val preferredSearchProvider: String = "auto",
  val codeExecutionEnabled: Boolean = false,
  val codeExecutionDisclaimerShown: Boolean = false,
) {
  val activeModelId: String
    get() =
      when (activeProvider) {
        AiProvider.GEMINI -> geminiModel
        AiProvider.OPENROUTER -> openRouterModel
      }
}

/**
 * Jetpack DataStore repository for lightweight app configuration and preferences.
 */
class UserPreferencesRepository(private val context: Context) {

  val preferencesFlow: Flow<UserPreferences> =
    context.vedDataStore.data.map { prefs ->
      UserPreferences(
        activeProvider = AiProvider.fromId(prefs[KEY_ACTIVE_PROVIDER]),
        geminiModel = prefs[KEY_GEMINI_MODEL] ?: FallbackGeminiModels.first().id,
        openRouterModel = prefs[KEY_OPENROUTER_MODEL] ?: FallbackOpenRouterModels.first().id,
        themeMode = ThemeMode.fromId(prefs[KEY_THEME_MODE]),
        onboardingCompleted = prefs[KEY_ONBOARDING_COMPLETED] ?: false,
        systemPrompt = prefs[KEY_SYSTEM_PROMPT] ?: "",
        showSuggestedReplies = prefs[KEY_SHOW_SUGGESTED_REPLIES] ?: true,
        voiceInputLanguage = prefs[KEY_VOICE_INPUT_LANGUAGE] ?: "system",
        supabaseAnonymousUserId = prefs[KEY_SUPABASE_ANON_USER_ID] ?: "",
        webSearchEnabled = prefs[KEY_WEB_SEARCH_ENABLED] ?: false,
        preferredSearchProvider = prefs[KEY_PREFERRED_SEARCH_PROVIDER] ?: "auto",
        codeExecutionEnabled = prefs[KEY_CODE_EXECUTION_ENABLED] ?: false,
        codeExecutionDisclaimerShown = prefs[KEY_CODE_EXECUTION_DISCLAIMER_SHOWN] ?: false,
      )
    }

  suspend fun setActiveProvider(provider: AiProvider) {
    context.vedDataStore.edit { it[KEY_ACTIVE_PROVIDER] = provider.id }
  }

  suspend fun setGeminiModel(modelId: String) {
    context.vedDataStore.edit { it[KEY_GEMINI_MODEL] = modelId }
  }

  suspend fun setOpenRouterModel(modelId: String) {
    context.vedDataStore.edit { it[KEY_OPENROUTER_MODEL] = modelId }
  }

  suspend fun setThemeMode(mode: ThemeMode) {
    context.vedDataStore.edit { it[KEY_THEME_MODE] = mode.id }
  }

  suspend fun setOnboardingCompleted(completed: Boolean) {
    context.vedDataStore.edit { it[KEY_ONBOARDING_COMPLETED] = completed }
  }

  suspend fun setSystemPrompt(prompt: String) {
    context.vedDataStore.edit { it[KEY_SYSTEM_PROMPT] = prompt }
  }

  suspend fun setShowSuggestedReplies(enabled: Boolean) {
    context.vedDataStore.edit { it[KEY_SHOW_SUGGESTED_REPLIES] = enabled }
  }

  suspend fun setVoiceInputLanguage(lang: String) {
    context.vedDataStore.edit { it[KEY_VOICE_INPUT_LANGUAGE] = lang }
  }

  suspend fun setSupabaseAnonymousUserId(userId: String) {
    context.vedDataStore.edit { it[KEY_SUPABASE_ANON_USER_ID] = userId }
  }

  suspend fun setWebSearchEnabled(enabled: Boolean) {
    context.vedDataStore.edit { it[KEY_WEB_SEARCH_ENABLED] = enabled }
  }

  suspend fun setPreferredSearchProvider(provider: String) {
    val normalized =
      when (provider.trim().lowercase()) {
        "tavily" -> "tavily"
        "serpapi" -> "serpapi"
        else -> "auto"
      }
    context.vedDataStore.edit { it[KEY_PREFERRED_SEARCH_PROVIDER] = normalized }
  }

  suspend fun setCodeExecutionEnabled(enabled: Boolean) {
    context.vedDataStore.edit { it[KEY_CODE_EXECUTION_ENABLED] = enabled }
  }

  suspend fun setCodeExecutionDisclaimerShown(shown: Boolean) {
    context.vedDataStore.edit { it[KEY_CODE_EXECUTION_DISCLAIMER_SHOWN] = shown }
  }

  private companion object {
    val KEY_ACTIVE_PROVIDER = stringPreferencesKey("active_provider")
    val KEY_GEMINI_MODEL = stringPreferencesKey("gemini_model")
    val KEY_OPENROUTER_MODEL = stringPreferencesKey("openrouter_model")
    val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
    val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
    val KEY_SYSTEM_PROMPT = stringPreferencesKey("system_prompt")
    val KEY_SHOW_SUGGESTED_REPLIES = booleanPreferencesKey("show_suggested_replies")
    val KEY_VOICE_INPUT_LANGUAGE = stringPreferencesKey("voice_input_language")
    val KEY_SUPABASE_ANON_USER_ID = stringPreferencesKey("supabase_anon_user_id")
    val KEY_WEB_SEARCH_ENABLED = booleanPreferencesKey("web_search_enabled")
    val KEY_PREFERRED_SEARCH_PROVIDER = stringPreferencesKey("preferred_search_provider")
    val KEY_CODE_EXECUTION_ENABLED = booleanPreferencesKey("code_execution_enabled")
    val KEY_CODE_EXECUTION_DISCLAIMER_SHOWN =
      booleanPreferencesKey("code_execution_disclaimer_shown")
  }
}
