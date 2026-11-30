package com.example

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.VedDatabase
import com.example.data.local.entity.ConversationEntity
import com.example.data.local.entity.FolderEntity
import com.example.data.local.entity.MessageEntity
import com.example.data.model.ThemeMode
import com.example.ui.components.ChatDrawerContent
import com.example.ui.components.ChatInputBar
import com.example.ui.components.ChatMessageItem
import com.example.ui.components.IncrementalMarkdownParser
import com.example.ui.components.MarkdownBlock
import com.example.ui.components.StreamingChatMessageItem
import com.example.ui.components.extractPlainTextFromMarkdown
import com.example.ui.screens.OnboardingScreen
import com.example.ui.screens.SuggestedRepliesSettingRow
import com.example.ui.theme.VedTheme
import com.example.ui.viewmodel.ChatUiState
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.example.data.local.entity.MemoryEntity
import com.example.data.local.entity.MessageAttachmentEntity
import com.example.data.local.entity.MessageWithAttachments
import com.example.data.local.entity.SkillEntity
import com.example.data.local.entity.SkillFileEntity
import com.example.data.local.entity.SkillWithFiles
import com.example.data.model.AiModelInfo
import com.example.data.model.AiProvider
import com.example.data.model.ChatBackup
import com.example.data.model.FallbackGeminiModels
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.remote.E2bApiService
import com.example.data.remote.E2bConnectFraming
import com.example.data.remote.GeminiApiService
import com.example.data.remote.GeminiModelDto
import com.example.data.remote.OpenRouterApiService
import com.example.data.remote.SerpApiService
import com.example.data.remote.StreamChunk
import com.example.data.remote.StreamingAiClient
import com.example.data.remote.TavilyApiService
import com.example.data.remote.WebSearchResult
import com.example.data.repository.ChatRepository
import com.example.data.repository.CodeExecutionRecord
import com.example.data.repository.CodeSandboxRepository
import com.example.data.repository.SandboxExpiredException
import com.example.data.repository.WebSearchRepository
import com.example.data.security.ApiKeyStore
import com.example.data.security.ToolApiKey
import com.example.data.util.AttachmentFailureReason
import com.example.data.util.AttachmentPrepareResult
import com.example.data.util.AttachmentProcessor
import com.example.data.util.AttachmentTypes
import com.example.data.util.AttachmentUploadStatus
import com.example.data.util.CodeModeHelper
import com.example.data.util.CodeSyntaxHighlighter
import com.example.data.util.MemoryPromptHelper
import com.example.data.util.PendingAttachment
import com.example.data.util.SkillCreateParseResult
import com.example.data.util.SkillCreatorHelper
import com.example.data.util.SkillMatcher
import com.example.data.util.SpeechAndTtsUtils
import com.example.data.util.ThinkingStatusFormatter
import com.example.data.util.ToolPromptHelper
import com.example.service.AiGenerationCoordinator
import com.example.service.GenerationRequest
import com.example.service.VedNotifications
import com.example.ui.components.MarkdownText
import com.example.ui.screens.MemoryScreen
import com.example.ui.screens.SkillsScreen
import com.example.ui.theme.LocalVedColors
import com.example.ui.viewmodel.MemoryViewModel
import com.example.ui.viewmodel.SkillsViewModel
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @get:Rule val composeTestRule = createComposeRule()

  @Test
  fun `app name resolves to Ved`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Ved", appName)
  }

  @Test
  fun `room dao inserts updates and cascades delete`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
    try {
      val dao = db.chatDao()
      val conv =
        ConversationEntity(
          id = "conv-1",
          title = "Initial title",
          provider = "gemini",
          modelId = "gemini-2.5-flash",
          createdAt = 100L,
          updatedAt = 100L,
        )
      dao.insertConversation(conv)
      dao.insertMessage(
        MessageEntity(
          id = "msg-1",
          conversationId = "conv-1",
          role = MessageEntity.ROLE_USER,
          content = "Hello Ved",
          createdAt = 101L,
        )
      )

      dao.updateConversationTitle("conv-1", "Kotlin Flows", 200L)
      val conversations = dao.observeConversations().first()
      assertEquals(1, conversations.size)
      assertEquals("Kotlin Flows", conversations.first().title)

      val messages = dao.observeMessages("conv-1").first()
      assertEquals(1, messages.size)

      dao.deleteConversationById("conv-1")
      assertTrue(dao.observeConversations().first().isEmpty())
      assertTrue(dao.observeMessages("conv-1").first().isEmpty())
    } finally {
      db.close()
    }
  }

  @Test
  fun `room migration 1 to 2 preserves messages and adds image and token columns`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "migration_test_ved.db"
    context.deleteDatabase(dbName)

    val helper =
      FrameworkSQLiteOpenHelperFactory()
        .create(
          SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(
              object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `conversations` (
                      `id` TEXT NOT NULL,
                      `title` TEXT NOT NULL,
                      `provider` TEXT NOT NULL,
                      `modelId` TEXT NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      `updatedAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages` (
                      `id` TEXT NOT NULL,
                      `conversationId` TEXT NOT NULL,
                      `role` TEXT NOT NULL,
                      `content` TEXT NOT NULL,
                      `modelId` TEXT,
                      `isError` INTEGER NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`),
                      FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_conversationId_createdAt` ON `messages` (`conversationId`, `createdAt`)"
                  )
                  db.execSQL(
                    "INSERT INTO conversations VALUES ('c1', 'Legacy Chat', 'gemini', 'gemini-2.5-flash', 100, 100)"
                  )
                  db.execSQL(
                    "INSERT INTO messages VALUES ('m1', 'c1', 'user', 'Saved prompt', NULL, 0, 101)"
                  )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
              }
            )
            .build()
        )
    helper.writableDatabase.close()
    helper.close()

    val migratedDb =
      Room.databaseBuilder(context, VedDatabase::class.java, dbName)
        .addMigrations(
          VedDatabase.MIGRATION_1_2,
          VedDatabase.MIGRATION_2_3,
          VedDatabase.MIGRATION_3_4,
          VedDatabase.MIGRATION_4_5,
          VedDatabase.MIGRATION_5_6,
          VedDatabase.MIGRATION_6_7,
        )
        .build()
    try {
      val dao = migratedDb.chatDao()
      val msgs = dao.getMessagesSync("c1")
      assertEquals(1, msgs.size)
      assertEquals("Saved prompt", msgs.first().content)
      assertNull(msgs.first().imageUri)
      assertNull(msgs.first().completionTokens)

      dao.insertMessage(
        MessageEntity(
          id = "m2",
          conversationId = "c1",
          role = MessageEntity.ROLE_ASSISTANT,
          content = "Reply",
          modelId = "gemini-2.5-flash",
          createdAt = 102L,
          imageUri = "file:///tmp/test.jpg",
          promptTokens = 12,
          completionTokens = 34,
        )
      )
      val after = dao.getMessagesSync("c1")
      assertEquals(2, after.size)
      assertEquals("file:///tmp/test.jpg", after[1].imageUri)
      assertEquals(12, after[1].promptTokens)
      assertEquals(34, after[1].completionTokens)
    } finally {
      migratedDb.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `searchConversations matches titles and message contents and deleteMessagesFrom trims tail`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      try {
        val dao = db.chatDao()
        dao.insertConversation(
          ConversationEntity("c1", "Kotlin Tips", "gemini", "gemini-2.5-flash", 10L, 100L)
        )
        dao.insertConversation(
          ConversationEntity("c2", "Weekend Recipe", "gemini", "gemini-2.5-flash", 20L, 200L)
        )
        dao.insertMessage(MessageEntity("m1", "c1", MessageEntity.ROLE_USER, "Explain flows", createdAt = 1L))
        dao.insertMessage(MessageEntity("m2", "c1", MessageEntity.ROLE_ASSISTANT, "Flows emit sequentially", createdAt = 2L))
        dao.insertMessage(MessageEntity("m3", "c1", MessageEntity.ROLE_USER, "Second turn", createdAt = 3L))
        dao.insertMessage(MessageEntity("m4", "c2", MessageEntity.ROLE_USER, "Use room temperature butter", createdAt = 4L))

        val titleHits = dao.searchConversations("Kotlin").first()
        assertEquals(listOf("c1"), titleHits.map { it.id })

        val contentHits = dao.searchConversations("butter").first()
        assertEquals(listOf("c2"), contentHits.map { it.id })

        dao.deleteMessagesFrom("c1", fromTimestamp = 2L)
        val remaining = dao.getMessagesSync("c1")
        assertEquals(listOf("m1"), remaining.map { it.id })
      } finally {
        db.close()
      }
    }

  @Test
  fun `backup serialization round trip and importBackup merges without wiping existing chats`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      try {
        val dao = db.chatDao()
        dao.insertConversation(
          ConversationEntity("existing", "Existing Chat", "gemini", "gemini-2.5-flash", 10L, 10L)
        )

        val backup =
          ChatBackup(
            version = ChatBackup.CURRENT_VERSION,
            exportedAt = 500L,
            conversations =
              listOf(
                ConversationEntity(
                  "imported",
                  "Imported Chat",
                  "openrouter",
                  "openai/gpt-4o",
                  20L,
                  200L,
                )
              ),
            messages =
              listOf(
                MessageEntity(
                  id = "imp-m1",
                  conversationId = "imported",
                  role = MessageEntity.ROLE_ASSISTANT,
                  content = "Restored reply",
                  createdAt = 21L,
                  promptTokens = 10,
                  completionTokens = 42,
                )
              ),
          )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val encoded = json.encodeToString(ChatBackup.serializer(), backup)
        val decoded = json.decodeFromString(ChatBackup.serializer(), encoded)

        dao.importBackup(decoded.conversations, decoded.messages)

        val allConvs = dao.getAllConversationsSync()
        assertEquals(2, allConvs.size)
        assertEquals(setOf("existing", "imported"), allConvs.map { it.id }.toSet())
        val importedMsgs = dao.getMessagesSync("imported")
        assertEquals(42, importedMsgs.first().completionTokens)
      } finally {
        db.close()
      }
    }

  @Test
  fun `chat message item displays edit on user message and token count on assistant message`() {
    val userMsg =
      MessageEntity(
        id = "u1",
        conversationId = "c1",
        role = MessageEntity.ROLE_USER,
        content = "Hello Ved",
        createdAt = 1L,
      )
    val assistantMsg =
      MessageEntity(
        id = "a1",
        conversationId = "c1",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "Hi there!",
        modelId = "gemini-2.5-flash",
        createdAt = 2L,
        completionTokens = 42,
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        LazyColumn {
          item {
            ChatMessageItem(
              message = userMsg,
              displayContent = userMsg.content,
              isStreaming = false,
              isLastAssistantMessage = false,
              onRegenerate = {},
              onEditMessage = {},
            )
          }
          item {
            ChatMessageItem(
              message = assistantMsg,
              displayContent = assistantMsg.content,
              isStreaming = false,
              isLastAssistantMessage = true,
              onRegenerate = {},
            )
          }
        }
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("edit_message_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("message_token_count").assertIsDisplayed()
    composeTestRule.onNodeWithText("42 tokens").assertIsDisplayed()
  }

  @Test
  fun `room migration 2 to 3 creates memories table and preserves v2 chats`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "migration_v2_v3_ved.db"
    context.deleteDatabase(dbName)

    val helper =
      FrameworkSQLiteOpenHelperFactory()
        .create(
          SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(
              object : SupportSQLiteOpenHelper.Callback(2) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `conversations` (
                      `id` TEXT NOT NULL,
                      `title` TEXT NOT NULL,
                      `provider` TEXT NOT NULL,
                      `modelId` TEXT NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      `updatedAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages` (
                      `id` TEXT NOT NULL,
                      `conversationId` TEXT NOT NULL,
                      `role` TEXT NOT NULL,
                      `content` TEXT NOT NULL,
                      `modelId` TEXT,
                      `isError` INTEGER NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      `imageUri` TEXT,
                      `promptTokens` INTEGER,
                      `completionTokens` INTEGER,
                      PRIMARY KEY(`id`),
                      FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_conversationId_createdAt` ON `messages` (`conversationId`, `createdAt`)"
                  )
                  db.execSQL(
                    "INSERT INTO conversations VALUES ('c2', 'Existing v2 Chat', 'gemini', 'gemini-2.5-flash', 200, 200)"
                  )
                  db.execSQL(
                    "INSERT INTO messages VALUES ('m2', 'c2', 'user', 'Remember this chat', NULL, 0, 201, NULL, NULL, NULL)"
                  )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
              }
            )
            .build()
        )
    helper.writableDatabase.close()
    helper.close()

    val migratedDb =
      Room.databaseBuilder(context, VedDatabase::class.java, dbName)
        .addMigrations(
          VedDatabase.MIGRATION_1_2,
          VedDatabase.MIGRATION_2_3,
          VedDatabase.MIGRATION_3_4,
          VedDatabase.MIGRATION_4_5,
          VedDatabase.MIGRATION_5_6,
          VedDatabase.MIGRATION_6_7,
        )
        .build()
    try {
      val msgs = migratedDb.chatDao().getMessagesSync("c2")
      assertEquals(1, msgs.size)
      assertEquals("Remember this chat", msgs.first().content)

      val memoryDao = migratedDb.memoryDao()
      memoryDao.insertMemory(
        MemoryEntity(
          id = "mem-1",
          content = "User builds Android apps in Kotlin",
          category = "profile",
          source = MemoryEntity.SOURCE_AI,
          createdAt = 300L,
          updatedAt = 300L,
        )
      )
      val allMemories = memoryDao.getAllMemoriesSync()
      assertEquals(1, allMemories.size)
      assertEquals("User builds Android apps in Kotlin", allMemories.first().content)
    } finally {
      migratedDb.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `memory dao supports CRUD search update and clear all`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
    try {
      val dao = db.memoryDao()
      dao.insertMemory(
        MemoryEntity("1", "Name is M", "profile", MemoryEntity.SOURCE_AI, 10L, 100L)
      )
      dao.insertMemory(
        MemoryEntity("2", "Prefers concise replies", "preference", MemoryEntity.SOURCE_USER, 20L, 200L)
      )

      val ordered = dao.observeAllMemories().first()
      assertEquals(listOf("2", "1"), ordered.map { it.id })

      val hits = dao.searchMemories("concise").first()
      assertEquals(listOf("2"), hits.map { it.id })

      dao.updateMemoryContent("1", "User name is M", updatedAt = 300L)
      val afterUpdate = dao.getAllMemoriesSync()
      assertEquals("User name is M", afterUpdate.first().content)

      dao.deleteMemoryById("2")
      assertEquals(1, dao.getAllMemoriesSync().size)

      dao.deleteAllMemories()
      assertTrue(dao.getAllMemoriesSync().isEmpty())
    } finally {
      db.close()
    }
  }

  @Test
  fun `memory prompt helper strips tags caps budget and builds combined system prompt`() {
    val raw =
      "Nice to meet you, M!\n" +
        "[MEMORY_SAVE:profile] User's name is M [/MEMORY_SAVE]\n\n" +
        "I'll keep answers short.\n" +
        "[MEMORY_SAVE:preference] Prefers concise replies [/MEMORY_SAVE]"

    val parsed = MemoryPromptHelper.extractAndStripMemories(raw)
    assertEquals(2, parsed.extractedMemories.size)
    assertEquals("profile", parsed.extractedMemories[0].category)
    assertEquals("User's name is M", parsed.extractedMemories[0].content)
    assertEquals("preference", parsed.extractedMemories[1].category)
    assertEquals("Prefers concise replies", parsed.extractedMemories[1].content)
    assertTrue(!parsed.cleanText.contains("MEMORY_SAVE"))
    assertEquals("Nice to meet you, M!\n\nI'll keep answers short.", parsed.cleanText)

    // Partial streaming tag hiding
    val partialStream = "Got it! [MEMORY_SAVE:project] Building Ved"
    assertEquals("Got it!", MemoryPromptHelper.stripStreamingTags(partialStream))

    // Empty memories -> empty context block
    assertEquals("", MemoryPromptHelper.formatMemoryContextBlock(emptyList()))

    // Budget cap enforcement (4000 chars)
    val hugeMemories =
      (1..60).map { i ->
        MemoryEntity(
          id = "m$i",
          content = "Memory item $i " + "x".repeat(120),
          category = "fact",
          source = MemoryEntity.SOURCE_AI,
          createdAt = i.toLong(),
          updatedAt = i.toLong(),
        )
      }
    val block = MemoryPromptHelper.formatMemoryContextBlock(hugeMemories)
    assertTrue(block.length <= 4000)
    assertTrue(block.startsWith("## What you remember about this user"))

    // Combined prompt ordering: custom -> memory instructions -> memory context
    val combined =
      MemoryPromptHelper.buildCombinedSystemInstruction(
        customSystemPrompt = "Be friendly.",
        memoryContextBlock = "## What you remember about this user (long-term memory):\n- [profile] Name is M",
      )
    assertTrue(combined.indexOf("Be friendly.") < combined.indexOf("[MEMORY_SAVE:category]"))
    assertTrue(
      combined.indexOf("[MEMORY_SAVE:category]") < combined.indexOf("What you remember about this user")
    )
  }

  @Test
  fun `memory screen renders empty state and saved memories`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
    try {
      val fakeRetrofit =
        Retrofit.Builder().baseUrl("https://openrouter.ai/").client(OkHttpClient()).build()
      val fakeOpenRouterApi = fakeRetrofit.create(OpenRouterApiService::class.java)
      val fakeGeminiApi = fakeRetrofit.create(GeminiApiService::class.java)
      val repo =
        ChatRepository(
          appContext = context,
          chatDao = db.chatDao(),
          memoryDao = db.memoryDao(),
          skillDao = db.skillDao(),
          streamingClient = StreamingAiClient(OkHttpClient()),
          geminiApi = fakeGeminiApi,
          openRouterApi = fakeOpenRouterApi,
          apiKeyStore = ApiKeyStore(context),
          preferencesRepository = UserPreferencesRepository(context),
        )
      val vm = MemoryViewModel(repo)

      composeTestRule.setContent {
        VedTheme(themeMode = ThemeMode.LIGHT) {
          MemoryScreen(viewModel = vm, onNavigateBack = {})
        }
      }
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("add_memory_button").assertIsDisplayed()
      composeTestRule.onNodeWithText("No memories yet").assertIsDisplayed()

      repo.addMemory("Building Play Nexa", "project", MemoryEntity.SOURCE_USER)
      composeTestRule.waitUntil(timeoutMillis = 5_000L) {
        composeTestRule.onAllNodesWithText("Building Play Nexa").fetchSemanticsNodes().isNotEmpty()
      }
      composeTestRule.onNodeWithText("Building Play Nexa").assertIsDisplayed()
      composeTestRule.onNodeWithTag("clear_all_memories_button").assertIsDisplayed()
    } finally {
      db.close()
    }
  }

  @Test
  fun `streaming client prepends accuracy instruction before custom prompt and memory for chat but skips it for titles`() {
    val client = StreamingAiClient(OkHttpClient())
    val history =
      listOf(
        MessageEntity(
          id = "u1",
          conversationId = "c1",
          role = MessageEntity.ROLE_USER,
          content = "What is the population of Mars?",
          createdAt = 1L,
        )
      )
    val customPrompt = "Respond in concise bullet points."
    val memoryBlock = "## What you remember about this user (long-term memory):\n- [profile] Name is M"

    // 1. Gemini chat request includes Accuracy -> Custom -> Memory in exact order
    val geminiReq =
      client.buildGeminiRequest(
        modelId = "gemini-2.5-flash",
        apiKey = "test-key",
        history = history,
        stream = true,
        systemPrompt = customPrompt,
        memoryContext = memoryBlock,
        includeAccuracyAndMemory = true,
      )
    val geminiBody = Buffer().also { geminiReq.body!!.writeTo(it) }.readUtf8()
    val geminiSystem =
      JSONObject(geminiBody)
        .getJSONObject("systemInstruction")
        .getJSONArray("parts")
        .getJSONObject(0)
        .getString("text")

    assertTrue(geminiSystem.startsWith("Follow these standards for every response:"))
    assertTrue(geminiSystem.contains("7. When giving code, technical steps, or instructions"))
    val accIdx = geminiSystem.indexOf("Follow these standards for every response:")
    val customIdx = geminiSystem.indexOf(customPrompt)
    val memIdx = geminiSystem.indexOf(memoryBlock)
    assertTrue(accIdx == 0 && accIdx < customIdx && customIdx < memIdx)

    // 2. OpenRouter chat request includes Accuracy -> Custom -> Memory in exact order
    val orReq =
      client.buildOpenRouterRequest(
        modelId = "openai/gpt-4o",
        apiKey = "test-key",
        history = history,
        stream = true,
        systemPrompt = customPrompt,
        memoryContext = memoryBlock,
        includeAccuracyAndMemory = true,
      )
    val orBody = Buffer().also { orReq.body!!.writeTo(it) }.readUtf8()
    val orFirstMsg = JSONObject(orBody).getJSONArray("messages").getJSONObject(0)
    assertEquals("system", orFirstMsg.getString("role"))
    val orSystem = orFirstMsg.getString("content")
    assertEquals(geminiSystem, orSystem)

    // 3. Title generation mode excludes accuracy & memory instructions
    val geminiTitleReq =
      client.buildGeminiRequest(
        modelId = "gemini-2.5-flash",
        apiKey = "test-key",
        history = history,
        stream = false,
        systemPrompt = "",
        includeAccuracyAndMemory = false,
      )
    val geminiTitleJson = JSONObject(Buffer().also { geminiTitleReq.body!!.writeTo(it) }.readUtf8())
    assertTrue(!geminiTitleJson.has("systemInstruction"))

    val orTitleReq =
      client.buildOpenRouterRequest(
        modelId = "openai/gpt-4o",
        apiKey = "test-key",
        history = history,
        stream = false,
        systemPrompt = "",
        includeAccuracyAndMemory = false,
      )
    val orTitleMessages =
      JSONObject(Buffer().also { orTitleReq.body!!.writeTo(it) }.readUtf8()).getJSONArray("messages")
    assertEquals("user", orTitleMessages.getJSONObject(0).getString("role"))
  }

  @Test
  fun `onboarding screen renders skip and next controls`() {
    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) { OnboardingScreen(onFinish = {}) }
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("onboarding_skip_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("onboarding_next_button").assertIsDisplayed()
  }

  @Test
  fun `incremental markdown parser settles earlier blocks and scales with delta`() {
    val parser = IncrementalMarkdownParser()

    val chunk1 = "# Title\n\nFirst paragraph with **bold** text.\n\n```kotlin\nval a = 1\n```\n\n"
    val res1 = parser.parse(chunk1)
    assertEquals(3, res1.blocks.size)
    assertEquals(3, res1.settledCount)
    assertTrue(res1.blocks[0] is MarkdownBlock.Heading)
    assertTrue(res1.blocks[1] is MarkdownBlock.Paragraph)
    assertTrue(res1.blocks[2] is MarkdownBlock.CodeBlock)

    // Append 1000+ words across multiple paragraphs while streaming token by token
    val longTail = buildString {
      append(chunk1)
      repeat(20) { p ->
        append("## Section $p\n\n")
        repeat(60) { w -> append("word$w ") }
        append("\n\n")
      }
    }
    val step1 = longTail.dropLast(40)
    val res2 = parser.parse(step1)
    assertTrue("Expected settled blocks to advance past prefix", res2.settledCount > res1.settledCount)

    // Final token append only scans from settledLength (trailing paragraph), not offset 0
    val res3 = parser.parse(longTail)
    assertTrue(
      "Expected final append to resume near end (${parser.lastScannedOffset}) instead of 0",
      parser.lastScannedOffset > longTail.length - 500,
    )
    assertEquals(res3.blocks, IncrementalMarkdownParser().parse(longTail).blocks)
  }

  @Test
  fun `streaming tokens recompose only the active streaming message item`() {
    val settledUser =
      MessageEntity(
        id = "msg-user",
        conversationId = "conv-1",
        role = MessageEntity.ROLE_USER,
        content = "Write a long answer",
        createdAt = 1L,
      )
    val settledAssistant =
      MessageEntity(
        id = "msg-old-assistant",
        conversationId = "conv-1",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "Earlier settled answer with **markdown**.",
        modelId = "gemini-2.5-flash",
        createdAt = 2L,
      )
    val streamingAssistant =
      MessageEntity(
        id = "msg-streaming",
        conversationId = "conv-1",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "",
        modelId = "gemini-2.5-flash",
        createdAt = 3L,
      )

    val uiStateFlow =
      MutableStateFlow(
        ChatUiState(
          messages =
            listOf(
              MessageWithAttachments(settledUser),
              MessageWithAttachments(settledAssistant),
              MessageWithAttachments(streamingAssistant),
            ),
          streamingMessageId = streamingAssistant.id,
          isGenerating = true,
        )
      )
    val streamingTextFlow = MutableStateFlow("")

    var settledUserRecompositions = 0
    var settledAssistantRecompositions = 0
    var streamingItemRecompositions = 0
    val stableRegenerate = {}

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        val state by uiStateFlow.collectAsState()
        LazyColumn {
          itemsIndexed(
            items = state.messages,
            key = { _, m -> m.message.id },
            contentType = { _, m -> m.message.role },
          ) { _, item ->
            val message = item.message
            if (message.id == state.streamingMessageId) {
              SideEffect { streamingItemRecompositions++ }
              StreamingChatMessageItem(
                message = message,
                attachments = item.attachments,
                streamingTextFlow = streamingTextFlow,
                isLastAssistantMessage = true,
                onRegenerate = stableRegenerate,
              )
            } else {
              SideEffect {
                if (message.id == settledUser.id) settledUserRecompositions++
                if (message.id == settledAssistant.id) settledAssistantRecompositions++
              }
              ChatMessageItem(
                message = message,
                attachments = item.attachments,
                displayContent = message.content,
                isStreaming = false,
                isLastAssistantMessage = false,
                onRegenerate = stableRegenerate,
              )
            }
          }
        }
      }
    }

    composeTestRule.waitForIdle()
    val initialUserCount = settledUserRecompositions
    val initialOldAssistantCount = settledAssistantRecompositions
    val initialStreamingCount = streamingItemRecompositions

    // Stream 25 incremental token bursts up to 1000+ words
    val sb = StringBuilder()
    repeat(25) { burst ->
      repeat(45) { w -> sb.append("token${burst}_$w ") }
      if (burst % 5 == 4) sb.append("\n\n")
      streamingTextFlow.value = sb.toString()
      composeTestRule.waitForIdle()
    }

    assertEquals(
      "Settled user bubble must not recompose during streaming",
      initialUserCount,
      settledUserRecompositions,
    )
    assertEquals(
      "Earlier settled assistant message must not recompose during streaming",
      initialOldAssistantCount,
      settledAssistantRecompositions,
    )
    assertTrue(
      "Active streaming item should have updated (initial=$initialStreamingCount)",
      streamingItemRecompositions >= initialStreamingCount,
    )
  }

  @Test
  fun `gemini model mapping filters generateContent strips prefix and fallback excludes deprecated ids`() {
    val dtos =
      listOf(
        GeminiModelDto(
          name = "models/embedding-001",
          displayName = "Embedding 001",
          supportedGenerationMethods = listOf("embedContent"),
        ),
        GeminiModelDto(
          name = "models/gemini-3-flash-preview",
          displayName = "Gemini 3 Flash Preview",
          inputTokenLimit = 1_048_576,
          supportedGenerationMethods = listOf("generateContent", "countTokens"),
        ),
        GeminiModelDto(
          name = "models/gemini-flash-latest",
          displayName = "Gemini Flash Latest",
          inputTokenLimit = 1_048_576,
          supportedGenerationMethods = listOf("generateContent"),
        ),
      )

    val mapped = ChatRepository.mapGeminiModels(dtos)
    assertEquals(2, mapped.size)
    assertEquals("gemini-flash-latest", mapped[0].id)
    assertEquals("gemini-3-flash-preview", mapped[1].id)
    assertTrue(FallbackGeminiModels.none { it.id == "gemini-2.5-flash" })
    assertTrue(FallbackGeminiModels.any { it.id == "gemini-flash-latest" })
  }

  @Test
  fun `room migration 3 to 4 creates attachments and skills tables and migrates legacy imageUri`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val dbName = "migration_v3_v4_ved.db"
      context.deleteDatabase(dbName)

      val helper =
        FrameworkSQLiteOpenHelperFactory()
          .create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
              .name(dbName)
              .callback(
                object : SupportSQLiteOpenHelper.Callback(3) {
                  override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                      """
                      CREATE TABLE IF NOT EXISTS `conversations` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `provider` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                      )
                      """.trimIndent()
                    )
                    db.execSQL(
                      """
                      CREATE TABLE IF NOT EXISTS `messages` (
                        `id` TEXT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `modelId` TEXT,
                        `isError` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `imageUri` TEXT,
                        `promptTokens` INTEGER,
                        `completionTokens` INTEGER,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                      )
                      """.trimIndent()
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_messages_conversationId_createdAt` ON `messages` (`conversationId`, `createdAt`)"
                    )
                    db.execSQL(
                      """
                      CREATE TABLE IF NOT EXISTS `memories` (
                        `id` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                      )
                      """.trimIndent()
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_memories_updatedAt` ON `memories` (`updatedAt`)"
                    )
                    db.execSQL(
                      "INSERT INTO conversations VALUES ('c3', 'Image Chat', 'gemini', 'gemini-flash-latest', 300, 300)"
                    )
                    db.execSQL(
                      "INSERT INTO messages VALUES ('m3', 'c3', 'user', 'Analyze photo', NULL, 0, 301, 'file:///legacy.jpg', NULL, NULL)"
                    )
                  }

                  override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }
              )
              .build()
          )
      helper.writableDatabase.close()
      helper.close()

      val migratedDb =
        Room.databaseBuilder(context, VedDatabase::class.java, dbName)
          .addMigrations(
            VedDatabase.MIGRATION_1_2,
            VedDatabase.MIGRATION_2_3,
            VedDatabase.MIGRATION_3_4,
            VedDatabase.MIGRATION_4_5,
            VedDatabase.MIGRATION_5_6,
            VedDatabase.MIGRATION_6_7,
          )
          .build()
      try {
        val withAttachments = migratedDb.chatDao().getMessagesWithAttachmentsSync("c3")
        assertEquals(1, withAttachments.size)
        assertEquals(1, withAttachments.first().attachments.size)
        assertEquals("file:///legacy.jpg", withAttachments.first().attachments.first().localPath)
        assertEquals(AttachmentTypes.IMAGE, withAttachments.first().attachments.first().type)

        val skillDao = migratedDb.skillDao()
        val skill =
          SkillEntity(
            id = "sk-1",
            name = "Compose Expert",
            description = "Use when writing Jetpack Compose layouts and animations",
            skillMarkdown = "Always prefer Modifier parameters.",
            isEnabled = true,
            source = SkillEntity.SOURCE_USER,
            createdAt = 10L,
            updatedAt = 20L,
          )
        val file =
          SkillFileEntity(
            id = "sf-1",
            skillId = "sk-1",
            fileName = "rules.txt",
            content = "Use 8dp spacing grid.",
          )
        skillDao.saveSkillWithFiles(skill, listOf(file))
        val loaded = skillDao.getSkillWithFiles("sk-1")!!
        assertEquals("Compose Expert", loaded.skill.name)
        assertEquals(1, loaded.files.size)
        assertEquals("rules.txt", loaded.files.first().fileName)
      } finally {
        migratedDb.close()
        context.deleteDatabase(dbName)
      }
    }

  @Test
  fun `attachment processor rejects binary utf8 and streaming client serializes pdf and text attachments`() {
    val validText = "fun hello() = \"Ved\"".toByteArray(Charsets.UTF_8)
    assertEquals("fun hello() = \"Ved\"", AttachmentProcessor.decodeStrictUtf8OrNull(validText))

    val binaryWithNul = byteArrayOf(0x50, 0x4B, 0x00, 0x04)
    assertNull(AttachmentProcessor.decodeStrictUtf8OrNull(binaryWithNul))

    val client = StreamingAiClient(OkHttpClient())
    val msg =
      MessageEntity(
        id = "msg-att",
        conversationId = "c1",
        role = MessageEntity.ROLE_USER,
        content = "Review these files",
        createdAt = 1L,
      )
    val attachments =
      mapOf(
        msg.id to
          listOf(
            MessageAttachmentEntity(
              id = "a1",
              messageId = msg.id,
              type = AttachmentTypes.TEXT,
              displayName = "Main.kt",
              mimeType = "text/plain",
              localPath = "/tmp/Main.kt",
              sizeBytes = 20L,
            ),
            MessageAttachmentEntity(
              id = "a2",
              messageId = msg.id,
              type = AttachmentTypes.PDF,
              displayName = "spec.pdf",
              mimeType = "application/pdf",
              localPath = "/tmp/spec.pdf",
              sizeBytes = 128L,
            ),
          )
      )

    val req =
      client.buildGeminiRequest(
        modelId = "gemini-flash-latest",
        apiKey = "test-key",
        history = listOf(msg),
        stream = true,
        attachmentsByMessageId = attachments,
        binaryBase64ByPath = mapOf("/tmp/spec.pdf" to "JVBERi0xLjQ="),
        textContentByPath = mapOf("/tmp/Main.kt" to "val x = 42"),
      )
    val json = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
    val parts = json.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
    assertEquals(2, parts.length())
    val textPart = parts.getJSONObject(0).getString("text")
    assertTrue(textPart.contains("[Attached file: Main.kt]"))
    assertTrue(textPart.contains("val x = 42"))
    val inlinePdf = parts.getJSONObject(1).getJSONObject("inlineData")
    assertEquals("application/pdf", inlinePdf.getString("mimeType"))
    assertEquals("JVBERi0xLjQ=", inlinePdf.getString("data"))
  }

  @Test
  fun `skill matcher parses YAML frontmatter matches keywords and appends skills after memory`() {
    val rawMd =
      """
      ---
      name: Kotlin SQLite Tuner
      description: Use when optimizing SQLite queries, Room indices, or database migrations
      ---

      Always add indexes on foreign keys and filter columns.
      """.trimIndent()

    val parsed = SkillMatcher.parseSkillMarkdown(rawMd, fallbackFileName = "sqlite.md")
    assertTrue(parsed.hasValidFrontmatter)
    assertEquals("Kotlin SQLite Tuner", parsed.name)
    assertTrue(parsed.description.contains("SQLite queries"))
    assertTrue(parsed.skillMarkdown.contains("Always add indexes"))

    val skill =
      SkillEntity(
        id = "sk1",
        name = parsed.name,
        description = parsed.description,
        skillMarkdown = parsed.skillMarkdown,
        isEnabled = true,
        source = SkillEntity.SOURCE_IMPORTED,
        createdAt = 1L,
        updatedAt = 1L,
      )
    val otherSkill =
      SkillEntity(
        id = "sk2",
        name = "Watercolor Painting",
        description = "Use when painting watercolor landscapes or mixing pigments",
        skillMarkdown = "Use cold-press cotton paper.",
        isEnabled = true,
        source = SkillEntity.SOURCE_USER,
        createdAt = 1L,
        updatedAt = 1L,
      )

    val exported = SkillMatcher.formatSkillForExport(skill)
    val reParsed = SkillMatcher.parseSkillMarkdown(exported)
    assertEquals(skill.name, reParsed.name)
    assertEquals(skill.description, reParsed.description)

    val matched =
      SkillMatcher.findBestMatchingSkill(
        userPrompt = "Help me speed up Room database queries and add indices",
        enabledSkills = listOf(otherSkill, skill),
      )
    assertEquals("sk1", matched?.id)

    val indexBlock = SkillMatcher.formatSkillsIndexBlock(listOf(skill, otherSkill))
    val activeBlock =
      SkillMatcher.formatActiveSkillBlock(
        SkillWithFiles(
          skill = skill,
          files = listOf(SkillFileEntity("f1", "sk1", "checklist.md", "- EXPLAIN QUERY PLAN")),
        )
      )

    val combined =
      MemoryPromptHelper.buildCombinedSystemInstruction(
        customSystemPrompt = "Be concise.",
        memoryContextBlock = "## What you remember about this user (long-term memory):\n- [profile] Android dev",
        leadingInstruction = "Follow these standards:",
        skillsIndexBlock = indexBlock,
        activeSkillBlock = activeBlock,
      )
    val accIdx = combined.indexOf("Follow these standards:")
    val memIdx = combined.indexOf("What you remember about this user")
    val idxIdx = combined.indexOf("## Available skills")
    val actIdx = combined.indexOf("## Active skill: Kotlin SQLite Tuner")
    val refIdx = combined.indexOf("### Reference: checklist.md")
    assertTrue(accIdx < memIdx && memIdx < idxIdx && idxIdx < actIdx && actIdx < refIdx)
  }

  @Test
  fun `chat message item displays file attachment chips and skill pill`() {
    val userMsg =
      MessageEntity(
        id = "u-att",
        conversationId = "c1",
        role = MessageEntity.ROLE_USER,
        content = "Summarize this",
        createdAt = 1L,
      )
    val userAttachments =
      listOf(
        MessageAttachmentEntity(
          id = "att-pdf",
          messageId = "u-att",
          type = AttachmentTypes.PDF,
          displayName = "architecture.pdf",
          mimeType = "application/pdf",
          localPath = "/tmp/architecture.pdf",
          sizeBytes = 512L,
        )
      )
    val assistantMsg =
      MessageEntity(
        id = "a-skill",
        conversationId = "c1",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "Summary ready.",
        modelId = "gemini-flash-latest",
        createdAt = 2L,
        activeSkillName = "Kotlin SQLite Tuner",
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        LazyColumn {
          item {
            ChatMessageItem(
              message = userMsg,
              attachments = userAttachments,
              displayContent = userMsg.content,
              isStreaming = false,
              isLastAssistantMessage = false,
              onRegenerate = {},
            )
          }
          item {
            ChatMessageItem(
              message = assistantMsg,
              displayContent = assistantMsg.content,
              isStreaming = false,
              isLastAssistantMessage = true,
              onRegenerate = {},
            )
          }
        }
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("user_message_file_chip", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("architecture.pdf", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithTag("message_skill_pill").assertIsDisplayed()
    composeTestRule.onNodeWithText("Skill: Kotlin SQLite Tuner").assertIsDisplayed()
  }

  @Test
  fun `ved notifications registers channels and builds ongoing notification`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    VedNotifications.ensureChannels(context)
    val manager = context.getSystemService(android.app.NotificationManager::class.java)
    assertTrue(manager.getNotificationChannel(VedNotifications.CHANNEL_ONGOING) != null)
    assertTrue(manager.getNotificationChannel(VedNotifications.CHANNEL_COMPLETION) != null)
  }

  @Test
  fun `attachment processor handles audio and video enforces 500MB cloud cap and serializes gemini inlineData and fileData`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      assertTrue(AttachmentProcessor.isAudioFile("audio/mpeg", ""))
      assertTrue(AttachmentProcessor.isAudioFile(null, "m4a"))
      assertTrue(AttachmentProcessor.isVideoFile("video/mp4", ""))
      assertTrue(AttachmentProcessor.isVideoFile(null, "mov"))

      val tempDir = File(context.cacheDir, "media_test").apply { mkdirs() }
      val audioFile = File(tempDir, "voice_note.mp3").apply { writeBytes(byteArrayOf(0x49, 0x44, 0x33, 0x03)) }
      val videoFile = File(tempDir, "clip.mp4").apply { writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18)) }
      val largeCloudVideoFile = File(tempDir, "cloud_clip.mp4")
      RandomAccessFile(largeCloudVideoFile, "rw").use {
        it.setLength(AttachmentProcessor.SUPABASE_OFFLOAD_THRESHOLD_BYTES + 4096L)
      }
      val hugeVideoFile = File(tempDir, "too_big.mp4")
      RandomAccessFile(hugeVideoFile, "rw").use {
        it.setLength(AttachmentProcessor.MAX_CLOUD_SINGLE_FILE_BYTES + 1024L)
      }

      try {
        val audioResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(audioFile))
        assertTrue(audioResult is AttachmentPrepareResult.Success)
        val audioPending = (audioResult as AttachmentPrepareResult.Success).attachment
        assertEquals(AttachmentTypes.AUDIO, audioPending.type)
        assertEquals("audio/mpeg", audioPending.mimeType)
        assertFalse(audioPending.needsCloudUpload)

        val videoResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(videoFile))
        assertTrue(videoResult is AttachmentPrepareResult.Success)
        val videoPending = (videoResult as AttachmentPrepareResult.Success).attachment
        assertEquals(AttachmentTypes.VIDEO, videoPending.type)
        assertEquals("video/mp4", videoPending.mimeType)
        assertFalse(videoPending.needsCloudUpload)

        val largeCloudResult =
          AttachmentProcessor.prepareAttachment(context, Uri.fromFile(largeCloudVideoFile))
        assertTrue(largeCloudResult is AttachmentPrepareResult.Success)
        val largeCloudPending = (largeCloudResult as AttachmentPrepareResult.Success).attachment
        assertEquals(AttachmentTypes.VIDEO, largeCloudPending.type)
        assertTrue(largeCloudPending.needsCloudUpload)
        assertEquals(AttachmentUploadStatus.UPLOADING, largeCloudPending.uploadStatus)

        val hugeVideoResult =
          AttachmentProcessor.prepareAttachment(context, Uri.fromFile(hugeVideoFile))
        assertTrue(hugeVideoResult is AttachmentPrepareResult.Failure)
        val failure = hugeVideoResult as AttachmentPrepareResult.Failure
        assertEquals(AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED, failure.reason)
        assertTrue(failure.userMessage.contains("500 MB"))

        val client = StreamingAiClient(OkHttpClient())
        val msg =
          MessageEntity(
            id = "u-media",
            conversationId = "c-media",
            role = MessageEntity.ROLE_USER,
            content = "Transcribe and summarize",
            createdAt = 1L,
          )
        val req =
          client.buildGeminiRequest(
            modelId = "gemini-flash-latest",
            apiKey = "test-key",
            history = listOf(msg),
            stream = true,
            attachmentsByMessageId =
              mapOf(
                msg.id to
                  listOf(
                    MessageAttachmentEntity(
                      id = audioPending.id,
                      messageId = msg.id,
                      type = audioPending.type,
                      displayName = audioPending.displayName,
                      mimeType = audioPending.mimeType,
                      localPath = audioPending.localPath,
                      sizeBytes = audioPending.sizeBytes,
                    ),
                    MessageAttachmentEntity(
                      id = videoPending.id,
                      messageId = msg.id,
                      type = videoPending.type,
                      displayName = videoPending.displayName,
                      mimeType = videoPending.mimeType,
                      localPath = videoPending.localPath,
                      sizeBytes = videoPending.sizeBytes,
                    ),
                    MessageAttachmentEntity(
                      id = largeCloudPending.id,
                      messageId = msg.id,
                      type = largeCloudPending.type,
                      displayName = largeCloudPending.displayName,
                      mimeType = largeCloudPending.mimeType,
                      localPath = largeCloudPending.localPath,
                      sizeBytes = largeCloudPending.sizeBytes,
                      geminiFileUri = "https://generativelanguage.googleapis.com/v1beta/files/abc123",
                    ),
                  )
              ),
            binaryBase64ByPath =
              mapOf(
                audioPending.localPath to "SUQzAw==",
                videoPending.localPath to "AAAAGA==",
              ),
            geminiFileUriByPath =
              mapOf(
                largeCloudPending.localPath to
                  "https://generativelanguage.googleapis.com/v1beta/files/abc123"
              ),
          )
        val parts =
          JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
            .getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
        assertEquals(4, parts.length())
        assertEquals("audio/mpeg", parts.getJSONObject(1).getJSONObject("inlineData").getString("mimeType"))
        assertEquals("video/mp4", parts.getJSONObject(2).getJSONObject("inlineData").getString("mimeType"))
        assertEquals(
          "https://generativelanguage.googleapis.com/v1beta/files/abc123",
          parts.getJSONObject(3).getJSONObject("fileData").getString("fileUri"),
        )
        assertEquals("video/mp4", parts.getJSONObject(3).getJSONObject("fileData").getString("mimeType"))
        assertFalse(parts.getJSONObject(3).has("inlineData"))
      } finally {
        tempDir.deleteRecursively()
      }
    }

  @Test
  fun `chat input bar opens camera photos files menu and renders audio video chips`() {
    var cameraClicks = 0
    val pending =
      listOf(
        PendingAttachment("a1", AttachmentTypes.AUDIO, "meeting.mp3", "audio/mpeg", "/tmp/meeting.mp3", 120L),
        PendingAttachment("v1", AttachmentTypes.VIDEO, "demo.mp4", "video/mp4", "/tmp/demo.mp4", 480L),
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        ChatInputBar(
          text = "",
          onTextChange = {},
          isGenerating = false,
          onSend = {},
          onStop = {},
          pendingAttachments = pending,
          isGeminiActive = true,
          onAttachCameraClick = { cameraClicks++ },
          onAttachPhotosClick = {},
          onAttachFilesClick = {},
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithText("meeting.mp3").assertIsDisplayed()
    composeTestRule.onNodeWithText("AUDIO").assertIsDisplayed()
    composeTestRule.onNodeWithText("demo.mp4").assertIsDisplayed()
    composeTestRule.onNodeWithText("VIDEO").assertIsDisplayed()

    composeTestRule.onNodeWithTag("attach_files_button").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("attach_option_camera").assertIsDisplayed()
    composeTestRule.onNodeWithTag("attach_option_photos").assertIsDisplayed()
    composeTestRule.onNodeWithTag("attach_option_files").assertIsDisplayed()

    composeTestRule.onNodeWithTag("attach_option_camera").performClick()
    assertEquals(1, cameraClicks)
  }

  @Test
  fun `chat message item renders audio video bubbles and animated thinking indicator`() {
    val userMsg =
      MessageEntity(
        id = "u-av",
        conversationId = "c1",
        role = MessageEntity.ROLE_USER,
        content = "Check these clips",
        createdAt = 1L,
      )
    val attachments =
      listOf(
        MessageAttachmentEntity("a1", "u-av", AttachmentTypes.AUDIO, "memo.wav", "audio/wav", "/tmp/memo.wav", 64L),
        MessageAttachmentEntity("v1", "u-av", AttachmentTypes.VIDEO, "clip.mov", "video/quicktime", "/tmp/clip.mov", 128L),
      )
    val thinkingMsg =
      MessageEntity(
        id = "a-think",
        conversationId = "c1",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "",
        modelId = "gemini-flash-latest",
        createdAt = 2L,
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        LazyColumn {
          item {
            ChatMessageItem(
              message = userMsg,
              attachments = attachments,
              displayContent = userMsg.content,
              isStreaming = false,
              isLastAssistantMessage = false,
              onRegenerate = {},
            )
          }
          item {
            ChatMessageItem(
              message = thinkingMsg,
              displayContent = "",
              isStreaming = true,
              isLastAssistantMessage = true,
              onRegenerate = {},
            )
          }
        }
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithText("memo.wav", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("AUDIO", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("clip.mov", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("VIDEO", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithTag("thinking_indicator").assertIsDisplayed()
    composeTestRule.onNodeWithText("Thinking").assertIsDisplayed()
  }

  @Test
  fun `manifest declares camera and fileprovider without broad storage permissions and flags fast models`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val pm = context.packageManager
    val pkgInfo =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(
          context.packageName,
          PackageManager.PackageInfoFlags.of(
            (PackageManager.GET_PERMISSIONS or PackageManager.GET_PROVIDERS).toLong()
          ),
        )
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(
          context.packageName,
          PackageManager.GET_PERMISSIONS or PackageManager.GET_PROVIDERS,
        )
      }

    val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
    assertTrue(Manifest.permission.CAMERA in permissions)
    assertTrue(Manifest.permission.RECORD_AUDIO in permissions)
    assertTrue(Manifest.permission.READ_EXTERNAL_STORAGE !in permissions)
    assertTrue("android.permission.READ_MEDIA_IMAGES" !in permissions)
    assertTrue("android.permission.READ_MEDIA_VIDEO" !in permissions)

    val expectedAuthority = "${context.packageName}.fileprovider"
    assertTrue(pkgInfo.providers?.any { it.authority == expectedAuthority } == true)

    assertTrue(
      AiModelInfo("gemini-flash-latest", "Gemini Flash Latest", AiProvider.GEMINI).isFastModel()
    )
    assertTrue(
      AiModelInfo("openai/gpt-4o-mini", "GPT-4o Mini", AiProvider.OPENROUTER).isFastModel()
    )
    assertTrue(
      !AiModelInfo("anthropic/claude-opus-4", "Claude Opus 4", AiProvider.OPENROUTER).isFastModel()
    )
  }

  @Test
  fun `room migration 4 to 5 adds folders pin sorting and set null on folder delete`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "migration_v4_v5_ved.db"
    context.deleteDatabase(dbName)

    val helper =
      FrameworkSQLiteOpenHelperFactory()
        .create(
          SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(
              object : SupportSQLiteOpenHelper.Callback(4) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `conversations` (
                      `id` TEXT NOT NULL,
                      `title` TEXT NOT NULL,
                      `provider` TEXT NOT NULL,
                      `modelId` TEXT NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      `updatedAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages` (
                      `id` TEXT NOT NULL,
                      `conversationId` TEXT NOT NULL,
                      `role` TEXT NOT NULL,
                      `content` TEXT NOT NULL,
                      `modelId` TEXT,
                      `isError` INTEGER NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      `imageUri` TEXT,
                      `promptTokens` INTEGER,
                      `completionTokens` INTEGER,
                      `activeSkillName` TEXT,
                      PRIMARY KEY(`id`),
                      FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_conversationId_createdAt` ON `messages` (`conversationId`, `createdAt`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `message_attachments` (
                      `id` TEXT NOT NULL,
                      `messageId` TEXT NOT NULL,
                      `type` TEXT NOT NULL,
                      `displayName` TEXT NOT NULL,
                      `mimeType` TEXT NOT NULL,
                      `localPath` TEXT NOT NULL,
                      `sizeBytes` INTEGER NOT NULL,
                      PRIMARY KEY(`id`),
                      FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_message_attachments_messageId` ON `message_attachments` (`messageId`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `memories` (
                      `id` TEXT NOT NULL,
                      `content` TEXT NOT NULL,
                      `category` TEXT NOT NULL,
                      `source` TEXT NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      `updatedAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_memories_updatedAt` ON `memories` (`updatedAt`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `skills` (
                      `id` TEXT NOT NULL,
                      `name` TEXT NOT NULL,
                      `description` TEXT NOT NULL,
                      `skillMarkdown` TEXT NOT NULL,
                      `isEnabled` INTEGER NOT NULL,
                      `source` TEXT NOT NULL,
                      `createdAt` INTEGER NOT NULL,
                      `updatedAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_skills_updatedAt` ON `skills` (`updatedAt`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `skill_files` (
                      `id` TEXT NOT NULL,
                      `skillId` TEXT NOT NULL,
                      `fileName` TEXT NOT NULL,
                      `content` TEXT NOT NULL,
                      PRIMARY KEY(`id`),
                      FOREIGN KEY(`skillId`) REFERENCES `skills`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_skill_files_skillId` ON `skill_files` (`skillId`)"
                  )
                  db.execSQL(
                    "INSERT INTO conversations VALUES ('c-old', 'Older Chat', 'gemini', 'gemini-flash-latest', 100, 100)"
                  )
                  db.execSQL(
                    "INSERT INTO conversations VALUES ('c-new', 'Newer Chat', 'gemini', 'gemini-flash-latest', 200, 200)"
                  )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
              }
            )
            .build()
        )
    helper.writableDatabase.close()
    helper.close()

    val migratedDb =
      Room.databaseBuilder(context, VedDatabase::class.java, dbName)
        .addMigrations(
          VedDatabase.MIGRATION_1_2,
          VedDatabase.MIGRATION_2_3,
          VedDatabase.MIGRATION_3_4,
          VedDatabase.MIGRATION_4_5,
          VedDatabase.MIGRATION_5_6,
          VedDatabase.MIGRATION_6_7,
        )
        .build()
    try {
      val dao = migratedDb.chatDao()
      val initial = dao.observeConversations().first()
      assertEquals(listOf("c-new", "c-old"), initial.map { it.id })
      assertTrue(initial.all { !it.isPinned && it.folderId == null && it.branchedFromConversationId == null })

      // Pin older chat -> floats above newer unpinned chat
      dao.setConversationPinned("c-old", true)
      val afterPin = dao.observeConversations().first()
      assertEquals(listOf("c-old", "c-new"), afterPin.map { it.id })

      // Create folder, move c-new into it, then delete folder -> SET NULL preserves c-new
      dao.insertFolder(FolderEntity(id = "f-work", name = "Work", createdAt = 300L))
      dao.setConversationFolder("c-new", "f-work")
      assertEquals("f-work", dao.getConversation("c-new")?.folderId)

      dao.deleteFolderById("f-work")
      assertNull(dao.getConversation("c-new")?.folderId)
      assertEquals(2, dao.getAllConversationsSync().size)
    } finally {
      migratedDb.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `branchConversation duplicates sliced messages and attachments with branchedFromConversationId`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      try {
        val fakeRetrofit =
          Retrofit.Builder().baseUrl("https://openrouter.ai/").client(OkHttpClient()).build()
        val repo =
          ChatRepository(
            appContext = context,
            chatDao = db.chatDao(),
            memoryDao = db.memoryDao(),
            skillDao = db.skillDao(),
            streamingClient = StreamingAiClient(OkHttpClient()),
            geminiApi = fakeRetrofit.create(GeminiApiService::class.java),
            openRouterApi = fakeRetrofit.create(OpenRouterApiService::class.java),
            apiKeyStore = ApiKeyStore(context),
            preferencesRepository = UserPreferencesRepository(context),
          )

        val orig = repo.createConversation(AiProvider.GEMINI, "gemini-flash-latest", "Kotlin Design")
        val u1 =
          repo.insertUserMessage(
            conversationId = orig.id,
            content = "First question",
            attachments =
              listOf(
                PendingAttachment(
                  id = "att-u1",
                  type = AttachmentTypes.TEXT,
                  displayName = "notes.txt",
                  mimeType = "text/plain",
                  localPath = "/tmp/notes.txt",
                  sizeBytes = 64L,
                )
              ),
          )
        val a1 = repo.insertAssistantPlaceholder(orig.id, "gemini-flash-latest")
        repo.updateAssistantMessage(a1.id, orig.id, "First answer", isError = false)
        val u2 = repo.insertUserMessage(orig.id, "Second question")
        val a2 = repo.insertAssistantPlaceholder(orig.id, "gemini-flash-latest")
        repo.updateAssistantMessage(a2.id, orig.id, "Second answer", isError = false)

        val branched = repo.branchConversation(orig.id, upToMessageId = a1.id)!!
        assertEquals("Kotlin Design (branch)", branched.title)
        assertEquals(orig.id, branched.branchedFromConversationId)
        assertTrue(!branched.isPinned)

        val branchedMessages = repo.getMessagesWithAttachmentsSync(branched.id)
        assertEquals(2, branchedMessages.size)
        assertEquals("First question", branchedMessages[0].message.content)
        assertEquals("First answer", branchedMessages[1].message.content)
        assertTrue(branchedMessages[0].message.id != u1.id)
        assertEquals(1, branchedMessages[0].attachments.size)
        assertEquals("/tmp/notes.txt", branchedMessages[0].attachments.first().localPath)
        assertTrue(branchedMessages[0].attachments.first().id != "att-u1")

        // Original stays intact with all 4 messages
        assertEquals(4, repo.getMessagesSync(orig.id).size)
        assertEquals(listOf(u1.id, a1.id, u2.id, a2.id), repo.getMessagesSync(orig.id).map { it.id })
      } finally {
        db.close()
      }
    }

  @Test
  fun `suggested replies parser markdown plain text extractor and speech tts helpers work accurately`() {
    val parsed =
      StreamingAiClient(OkHttpClient()).parseSuggestedRepliesText(
        """
        1. Can you show a Kotlin example?
        - "What are the trade-offs with Room?"
        • How do I test this with Robolectric?
        4. Extra line should be capped
        """.trimIndent()
      )
    assertEquals(
      listOf(
        "Can you show a Kotlin example?",
        "What are the trade-offs with Room?",
        "How do I test this with Robolectric?",
      ),
      parsed,
    )

    val plain =
      extractPlainTextFromMarkdown(
        """
        # Overview

        Use **Kotlin Coroutines** and [Room](https://developer.android.com) with `Flow`.

        - Fast reads
        - Safe migrations

        ```kotlin
        val x = 1
        ```
        """.trimIndent()
      )
    assertTrue(plain.contains("Overview"))
    assertTrue(plain.contains("Kotlin Coroutines"))
    assertTrue(!plain.contains("**"))
    assertTrue(!plain.contains("https://developer.android.com"))
    assertTrue(plain.contains("val x = 1"))

    assertEquals("Hello", SpeechAndTtsUtils.appendRecognizedSpeech("", "  Hello  "))
    assertEquals("Hello world", SpeechAndTtsUtils.appendRecognizedSpeech("Hello", "world"))
    assertEquals("Hello world", SpeechAndTtsUtils.appendRecognizedSpeech("Hello ", "world"))

    assertEquals("bn", SpeechAndTtsUtils.detectTtsLocale("আপনি কেমন আছেন?").language)
    assertEquals("en", SpeechAndTtsUtils.detectTtsLocale("How are you today?", java.util.Locale.US).language)
    val chunks = SpeechAndTtsUtils.splitTextForTts("First sentence. Second sentence. Third sentence.", maxChunkLength = 25)
    assertTrue(chunks.size >= 2)
  }

  @Test
  fun `voice input button tts controls and branch actions render and respond to clicks`() {
    var micClicked = 0
    var ttsClicked = 0
    var branchClicked = 0
    val msgUser = MessageEntity("u1", "c1", MessageEntity.ROLE_USER, "Hi", createdAt = 1L)
    val msgBot = MessageEntity("a1", "c1", MessageEntity.ROLE_ASSISTANT, "Hello!", createdAt = 2L)

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        LazyColumn {
          item {
            ChatMessageItem(
              message = msgUser,
              displayContent = msgUser.content,
              isStreaming = false,
              isLastAssistantMessage = false,
              onRegenerate = {},
              onEditMessage = {},
              onBranchFromMessage = { branchClicked++ },
            )
          }
          item {
            ChatMessageItem(
              message = msgBot,
              displayContent = msgBot.content,
              isStreaming = false,
              isLastAssistantMessage = true,
              onRegenerate = {},
              isSpeaking = false,
              onToggleSpeak = { ttsClicked++ },
              onBranchFromMessage = { branchClicked++ },
            )
          }
          item {
            ChatInputBar(
              text = "Draft",
              onTextChange = {},
              isGenerating = false,
              onSend = {},
              onStop = {},
              isListening = true,
              onVoiceInputClick = { micClicked++ },
            )
          }
        }
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("mic_input_button").assertIsDisplayed().performClick()
    composeTestRule.onNodeWithTag("voice_listening_indicator").assertIsDisplayed()
    composeTestRule.onNodeWithTag("tts_message_button").assertIsDisplayed().performClick()
    assertEquals(1, micClicked)
    assertEquals(1, ttsClicked)
  }

  @Test
  fun `drawer displays pinned section branched icon and collapsible folders`() {
    val folders = listOf(FolderEntity("f1", "Work", createdAt = 10L))
    val convs =
      listOf(
        ConversationEntity(
          "c-pin",
          "Pinned Chat",
          "gemini",
          "gemini-flash-latest",
          1L,
          100L,
          isPinned = true,
          branchedFromConversationId = "c0",
        ),
        ConversationEntity(
          "c-work",
          "Foldered Chat",
          "gemini",
          "gemini-flash-latest",
          2L,
          90L,
          folderId = "f1",
        ),
        ConversationEntity("c-recent", "Recent Chat", "gemini", "gemini-flash-latest", 3L, 80L),
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        ChatDrawerContent(
          conversations = convs,
          activeConversationId = "c-pin",
          onSelectConversation = {},
          onDeleteConversation = {},
          onNewChat = {},
          onOpenSettings = {},
          folders = folders,
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("drawer_pinned_section").assertIsDisplayed()
    composeTestRule.onNodeWithTag("pinned_conversation_icon", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithTag("branched_conversation_icon", useUnmergedTree = true).assertIsDisplayed()
    composeTestRule.onNodeWithTag("drawer_new_folder_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("drawer_conversations_list")
      .performScrollToNode(hasTestTag("drawer_folder_header_f1"))
    composeTestRule.onNodeWithTag("drawer_folder_header_f1").assertIsDisplayed()
    composeTestRule.onNodeWithTag("drawer_conversations_list")
      .performScrollToNode(hasTestTag("drawer_conversation_c-work"))
    composeTestRule.onNodeWithTag("drawer_conversation_c-work").assertIsDisplayed()

    composeTestRule.onNodeWithTag("drawer_conversations_list")
      .performScrollToNode(hasTestTag("drawer_folder_header_f1"))
    composeTestRule.onNodeWithTag("drawer_folder_header_f1").performClick()
    composeTestRule.waitForIdle()
    assertTrue(composeTestRule.onAllNodesWithText("Foldered Chat").fetchSemanticsNodes().isEmpty())
  }

  @Test
  fun `suggested replies setting persists in preferences and toggle switch updates state`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val prefsRepo = UserPreferencesRepository(context)
      assertTrue(prefsRepo.preferencesFlow.first().showSuggestedReplies)

      prefsRepo.setShowSuggestedReplies(false)
      assertTrue(!prefsRepo.preferencesFlow.first().showSuggestedReplies)

      prefsRepo.setShowSuggestedReplies(true)
      assertTrue(prefsRepo.preferencesFlow.first().showSuggestedReplies)

      var toggledTo: Boolean? = null
      composeTestRule.setContent {
        VedTheme(themeMode = ThemeMode.LIGHT) {
          SuggestedRepliesSettingRow(
            enabled = true,
            onToggle = { toggledTo = it },
          )
        }
      }
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("show_suggested_replies_switch").assertIsDisplayed().performClick()
      assertEquals(false, toggledTo)
    }

  @Test
  fun `skill creator is seeded protected from delete parses slash commands and extracts created skill`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db =
        Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java)
          .addCallback(VedDatabase.SEED_SYSTEM_SKILLS_CALLBACK)
          .build()
      try {
        val fakeRetrofit =
          Retrofit.Builder().baseUrl("https://openrouter.ai/").client(OkHttpClient()).build()
        val repo =
          ChatRepository(
            appContext = context,
            chatDao = db.chatDao(),
            memoryDao = db.memoryDao(),
            skillDao = db.skillDao(),
            streamingClient = StreamingAiClient(OkHttpClient()),
            geminiApi = fakeRetrofit.create(GeminiApiService::class.java),
            openRouterApi = fakeRetrofit.create(OpenRouterApiService::class.java),
            apiKeyStore = ApiKeyStore(context),
            preferencesRepository = UserPreferencesRepository(context),
          )

        val initialSkills = repo.observeSkills().first()
        val creator = initialSkills.firstOrNull { it.id == SkillEntity.SYSTEM_SKILL_CREATOR_ID }
        assertTrue(creator != null)
        assertEquals(SkillEntity.SOURCE_SYSTEM, creator!!.source)
        assertTrue(creator.isEnabled)
        assertEquals("Skill Creator", creator.name)

        // System skill cannot be deleted via DAO or repository
        repo.deleteSkill(SkillEntity.SYSTEM_SKILL_CREATOR_ID)
        db.skillDao().deleteSkillById(SkillEntity.SYSTEM_SKILL_CREATOR_ID)
        assertTrue(repo.getSkillWithFiles(SkillEntity.SYSTEM_SKILL_CREATOR_ID) != null)

        // Slash suggestions always put /skill-creator first even with 0 custom skills
        val onlyCreatorSuggestions =
          SkillCreatorHelper.findSlashCommandSuggestions("/", listOf(creator))
        assertEquals(1, onlyCreatorSuggestions.size)
        assertEquals("/skill-creator", onlyCreatorSuggestions.first().command)
        assertTrue(onlyCreatorSuggestions.first().isBuiltIn)

        val customSkill =
          SkillEntity(
            id = "sk-custom",
            name = "Kotlin Reviewer",
            description = "Use when reviewing Kotlin code.",
            skillMarkdown = "Check null safety.",
            isEnabled = true,
            source = SkillEntity.SOURCE_USER,
            createdAt = 10L,
            updatedAt = 20L,
          )
        val filtered =
          SkillCreatorHelper.findSlashCommandSuggestions("/skill", listOf(customSkill, creator))
        assertEquals(listOf("/skill-creator"), filtered.map { it.command })

        // Space dismisses slash autocomplete
        assertTrue(
          SkillCreatorHelper.findSlashCommandSuggestions("/skill-creator hello", listOf(creator))
            .isEmpty()
        )

        // Leading slash parser strips command and keeps remaining prompt
        val parsedDirect =
          SkillCreatorHelper.parseLeadingSlashCommand(
            "/skill-creator help me make a standup formatter",
            listOf(creator, customSkill),
          )
        assertEquals(SkillEntity.SYSTEM_SKILL_CREATOR_ID, parsedDirect.matchedSkill?.id)
        assertEquals("help me make a standup formatter", parsedDirect.strippedPrompt)

        // Streaming tag stripper hides partial & complete blocks
        val midStream = "Here is your skill!\n[SKILL_CREATE]\nname: Standup"
        assertEquals("Here is your skill!", SkillCreatorHelper.stripStreamingSkillCreatorTags(midStream))

        // Full [SKILL_CREATE] + [SKILL_FILE] parsing & DB creation
        val aiOutput =
          """
          I've created your new skill!

          [SKILL_CREATE]
          name: Standup Formatter
          description: Use when turning messy daily notes into a crisp team standup update.
          ---
          Format updates under Done, Today, and Blockers headings.
          [/SKILL_CREATE]

          [SKILL_FILE: template.md]
          ### Done
          - Item 1
          [/SKILL_FILE]
          """.trimIndent()

        val parseResult = SkillCreatorHelper.extractAndStripSkillCreate(aiOutput)
        assertTrue(parseResult is SkillCreateParseResult.Created)
        val createdRes = parseResult as SkillCreateParseResult.Created
        assertEquals("I've created your new skill!", createdRes.cleanText)
        assertEquals("Standup Formatter", createdRes.name)
        assertEquals(1, createdRes.files.size)
        assertEquals("template.md", createdRes.files.first().first)

        val persisted =
          repo.createSkillFromConversation(
            name = createdRes.name,
            description = createdRes.description,
            skillMarkdown = createdRes.skillMarkdown,
            files = createdRes.files,
          )
        val loaded = repo.getSkillWithFiles(persisted.id)!!
        assertEquals(SkillEntity.SOURCE_USER, loaded.skill.source)
        assertTrue(loaded.skill.isEnabled)
        assertEquals("template.md", loaded.files.first().fileName)

        // Malformed tag still strips raw markup cleanly
        val malformed =
          SkillCreatorHelper.extractAndStripSkillCreate(
            "Sorry, here it is:\n[SKILL_CREATE]\nname: Broken\n[/SKILL_CREATE]"
          )
        assertTrue(malformed is SkillCreateParseResult.Malformed)
        assertEquals("Sorry, here it is:", (malformed as SkillCreateParseResult.Malformed).cleanText)
      } finally {
        db.close()
      }
    }

  @Test
  fun `chat input slash popup and created skill confirmation banner render and trigger callbacks`() {
    val creator = SkillCreatorHelper.buildSystemSkillCreatorEntity()
    val suggestions = SkillCreatorHelper.findSlashCommandSuggestions("/", listOf(creator))
    var selectedCmd: String? = null
    var openedSkillBannerCount = 0

    val assistantMsg =
      MessageEntity(
        id = "a-created",
        conversationId = "c1",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "Your skill is ready to use!",
        modelId = "gemini-flash-latest",
        createdAt = 2L,
        activeSkillName = "Skill Creator",
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        androidx.compose.foundation.layout.Column {
          ChatMessageItem(
            message = assistantMsg,
            displayContent = assistantMsg.content,
            isStreaming = false,
            isLastAssistantMessage = true,
            onRegenerate = {},
            createdSkillName = "Standup Formatter",
            onOpenCreatedSkill = { openedSkillBannerCount++ },
          )
          ChatInputBar(
            text = "/",
            onTextChange = {},
            isGenerating = false,
            onSend = {},
            onStop = {},
            hasEnabledSkills = true,
            pinnedSkill = creator,
            slashSuggestions = suggestions,
            onSlashCommandSelected = { selectedCmd = it.command },
          )
        }
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("created_skill_banner").assertIsDisplayed().performClick()
    assertEquals(1, openedSkillBannerCount)
    composeTestRule.onNodeWithTag("pinned_skill_chip").assertIsDisplayed()
    composeTestRule.onNodeWithText("Active: Skill Creator").assertIsDisplayed()
    composeTestRule.onNodeWithTag("slash_command_popup").assertIsDisplayed()
    composeTestRule.onNodeWithTag("slash_command_item_skill-creator").assertIsDisplayed().performClick()
    assertEquals("/skill-creator", selectedCmd)
  }

  @Test
  fun `skills screen shows non-deletable built-in section and slash creator discovery hint`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db =
        Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java)
          .addCallback(VedDatabase.SEED_SYSTEM_SKILLS_CALLBACK)
          .build()
      try {
        val fakeRetrofit =
          Retrofit.Builder().baseUrl("https://openrouter.ai/").client(OkHttpClient()).build()
        val repo =
          ChatRepository(
            appContext = context,
            chatDao = db.chatDao(),
            memoryDao = db.memoryDao(),
            skillDao = db.skillDao(),
            streamingClient = StreamingAiClient(OkHttpClient()),
            geminiApi = fakeRetrofit.create(GeminiApiService::class.java),
            openRouterApi = fakeRetrofit.create(OpenRouterApiService::class.java),
            apiKeyStore = ApiKeyStore(context),
            preferencesRepository = UserPreferencesRepository(context),
          )
        val vm = SkillsViewModel(repo)

        composeTestRule.setContent {
          VedTheme(themeMode = ThemeMode.LIGHT) {
            SkillsScreen(
              viewModel = vm,
              onNavigateBack = {},
              onCreateSkill = {},
              onEditSkill = {},
              onOpenImportedDraft = {},
            )
          }
        }

        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
          composeTestRule.onAllNodesWithText("Skill Creator").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithTag("skills_section_built_in").assertIsDisplayed()
        composeTestRule.onNodeWithTag("skill_card_${SkillEntity.SYSTEM_SKILL_CREATOR_ID}").assertIsDisplayed()
        composeTestRule.onNodeWithTag("skill_toggle_${SkillEntity.SYSTEM_SKILL_CREATOR_ID}").assertIsDisplayed()
        assertTrue(
          composeTestRule
            .onAllNodes(hasTestTag("delete_skill_${SkillEntity.SYSTEM_SKILL_CREATOR_ID}"))
            .fetchSemanticsNodes()
            .isEmpty()
        )
        assertTrue(
          composeTestRule
            .onAllNodes(hasTestTag("export_skill_${SkillEntity.SYSTEM_SKILL_CREATOR_ID}"))
            .fetchSemanticsNodes()
            .isEmpty()
        )
        composeTestRule.onNodeWithTag("skills_custom_empty_hint").assertIsDisplayed()
      } finally {
        db.close()
      }
    }

  @Test
  fun `gemini thinkingConfig request inclusion and sse thought part separation work accurately`() {
    val client = StreamingAiClient(OkHttpClient())
    assertTrue(StreamingAiClient.modelSupportsThinking("gemini-2.5-flash"))
    assertTrue(StreamingAiClient.modelSupportsThinking("gemini-3-flash-preview"))
    assertTrue(StreamingAiClient.modelSupportsThinking("gemini-flash-latest"))
    assertFalse(StreamingAiClient.modelSupportsThinking("gemini-2.0-flash"))

    val msg =
      MessageEntity(
        id = "u1",
        conversationId = "c1",
        role = MessageEntity.ROLE_USER,
        content = "Solve this puzzle",
        createdAt = 1L,
      )

    val streamReq =
      client.buildGeminiRequest(
        modelId = "gemini-3-flash-preview",
        apiKey = "test-key",
        history = listOf(msg),
        stream = true,
      )
    val streamBuf = Buffer()
    streamReq.body!!.writeTo(streamBuf)
    val streamJson = JSONObject(streamBuf.readUtf8())
    assertTrue(
      streamJson
        .optJSONObject("generationConfig")
        ?.optJSONObject("thinkingConfig")
        ?.optBoolean("includeThoughts") == true
    )

    val nonStreamReq =
      client.buildGeminiRequest(
        modelId = "gemini-3-flash-preview",
        apiKey = "test-key",
        history = listOf(msg),
        stream = false,
      )
    val nonStreamBuf = Buffer()
    nonStreamReq.body!!.writeTo(nonStreamBuf)
    val nonStreamJson = JSONObject(nonStreamBuf.readUtf8())
    assertFalse(nonStreamJson.has("generationConfig"))

    val ssePayload =
      """
      {
        "candidates": [
          {
            "content": {
              "parts": [
                {"text": "First, I need to check the edge cases.", "thought": true},
                {"text": "Here is the verified answer.", "thought": false},
                {"text": " And a final detail."}
              ]
            }
          }
        ],
        "usageMetadata": {"promptTokenCount": 12, "candidatesTokenCount": 8}
      }
      """.trimIndent()

    val parsed = client.parseGeminiSsePayload(ssePayload)
    assertEquals(3, parsed.parts.size)
    assertTrue(parsed.parts[0].isThought)
    assertEquals("First, I need to check the edge cases.", parsed.parts[0].text)
    assertFalse(parsed.parts[1].isThought)
    assertFalse(parsed.parts[2].isThought)
    assertEquals("Here is the verified answer. And a final detail.", parsed.text)
    assertEquals(12, parsed.promptTokens)
    assertEquals(8, parsed.completionTokens)
  }

  @Test
  fun `streamChat retries without thinkingConfig when unsupported and emits thinking before delta`() =
    runTest {
      val requestPayloads = mutableListOf<String>()
      var callCount = 0
      val interceptor = Interceptor { chain ->
        val req = chain.request()
        val buf = Buffer()
        req.body?.writeTo(buf)
        requestPayloads.add(buf.readUtf8())
        callCount++

        if (callCount == 1) {
          val errJson =
            """{"error":{"code":400,"message":"Unknown name \"thinkingConfig\": Cannot find field."}}"""
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .body(errJson.toResponseBody("application/json".toMediaType()))
            .build()
        } else {
          val sse =
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"First, let me inspect the schema carefully.\",\"thought\":true}]}}]}\n\n" +
              "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Now let me write the final query.\",\"thought\":true}]}}]}\n\n" +
              "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"SELECT * FROM users;\"}]}}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":4}}\n\n"
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(sse.toResponseBody("text/event-stream".toMediaType()))
            .build()
        }
      }

      val client = StreamingAiClient(OkHttpClient.Builder().addInterceptor(interceptor).build())
      val msg =
        MessageEntity(
          id = "u1",
          conversationId = "c1",
          role = MessageEntity.ROLE_USER,
          content = "Write SQL",
          createdAt = 1L,
        )

      val chunks =
        client
          .streamChat(
            provider = AiProvider.GEMINI,
            modelId = "gemini-2.5-flash",
            apiKey = "test-key",
            history = listOf(msg),
          )
          .toList()

      assertEquals(2, callCount)
      assertTrue(JSONObject(requestPayloads[0]).has("generationConfig"))
      assertFalse(JSONObject(requestPayloads[1]).has("generationConfig"))

      assertEquals(4, chunks.size)
      assertEquals(StreamChunk.Thinking("First, let me inspect the schema carefully."), chunks[0])
      assertEquals(StreamChunk.Thinking("Now let me write the final query."), chunks[1])
      assertEquals(StreamChunk.Delta("SELECT * FROM users;"), chunks[2])
      assertEquals(StreamChunk.Completed(promptTokens = 5, completionTokens = 4), chunks[3])
    }

  @Test
  fun `thinking status formatter extracts concise changing status labels without markdown clutter`() {
    val firstStatus =
      ThinkingStatusFormatter.formatStatus("**First, let me check** the user's Kotlin coroutine flow setup.")
    assertEquals("Checking the user's Kotlin coroutine flow setup…", firstStatus)
    assertTrue((firstStatus?.length ?: 999) <= 58)

    val secondStatus =
      ThinkingStatusFormatter.formatStatus(
        "First, let me check the user's Kotlin coroutine flow setup.\nNext, I need to compare room index performance across tables."
      )
    assertNotEquals(firstStatus, secondStatus)
    assertEquals("Comparing room index performance across tables…", secondStatus)
    assertTrue((secondStatus?.length ?: 999) <= 58)

    assertNull(ThinkingStatusFormatter.formatStatus("   "))
    assertNull(ThinkingStatusFormatter.formatStatus(".."))
  }

  @Test
  fun `coordinator tracks thinking status separately from persisted answer and clears on delta`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      try {
        val sseInterceptor = Interceptor { chain ->
          val sse =
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"First, I need to analyze your SQLite schema.\",\"thought\":true}]}}]}\n\n" +
              "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Use a composite index on (conversationId, createdAt).\"}]}}],\"usageMetadata\":{\"promptTokenCount\":9,\"candidatesTokenCount\":11}}\n\n"
          Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(sse.toResponseBody("text/event-stream".toMediaType()))
            .build()
        }
        val okHttp = OkHttpClient.Builder().addInterceptor(sseInterceptor).build()
        val fakeRetrofit = Retrofit.Builder().baseUrl("https://openrouter.ai/").client(okHttp).build()
        val apiKeyStore =
          object : ApiKeyStore(context) {
            override suspend fun getEffectiveKey(provider: AiProvider): String = "test-gemini-key"
          }

        val repo =
          ChatRepository(
            appContext = context,
            chatDao = db.chatDao(),
            memoryDao = db.memoryDao(),
            skillDao = db.skillDao(),
            streamingClient = StreamingAiClient(okHttp),
            geminiApi = fakeRetrofit.create(GeminiApiService::class.java),
            openRouterApi = fakeRetrofit.create(OpenRouterApiService::class.java),
            apiKeyStore = apiKeyStore,
            preferencesRepository = UserPreferencesRepository(context),
          )
        val coordinator = AiGenerationCoordinator(context, repo)

        val conv = repo.createConversation(AiProvider.GEMINI, "gemini-3-flash-preview", "SQLite Chat")
        val userMsg = repo.insertUserMessage(conv.id, "How should I index messages?")

        coordinator.startGeneration(
          GenerationRequest(
            conversationId = conv.id,
            conversationTitle = conv.title,
            provider = AiProvider.GEMINI,
            modelId = "gemini-3-flash-preview",
            history = listOf(userMsg),
            attachmentsByMessageId = emptyMap(),
            systemPrompt = "",
            memoryContext = "",
            skillsIndexBlock = "",
            activeSkillBlock = "",
            activeSkillName = null,
            shouldAutoTitle = false,
            firstUserPrompt = userMsg.content,
            includeSuggestedReplies = false,
          )
        )

        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.generationMeta.value.isGenerating && System.currentTimeMillis() < deadline) {
          kotlinx.coroutines.delay(25L)
        }

        assertFalse(coordinator.generationMeta.value.isGenerating)
        assertNull(coordinator.thinkingStatus.value)
        val savedMessages = repo.getMessagesSync(conv.id)
        val savedAssistant = savedMessages.last { it.role == MessageEntity.ROLE_ASSISTANT }
        assertEquals("Use a composite index on (conversationId, createdAt).", savedAssistant.content)
        assertFalse(savedAssistant.content.contains("analyze your SQLite schema"))
      } finally {
        db.close()
      }
    }

  @Test
  fun `streaming message item renders live thinking status then switches cleanly to answer text`() {
    val streamFlow = MutableStateFlow("")
    val thinkingState = MutableStateFlow<String?>("Analyzing SQLite index strategy…")
    val placeholderMsg =
      MessageEntity(
        id = "a-think",
        conversationId = "c1",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "",
        modelId = "gemini-3-flash-preview",
        createdAt = 1L,
      )

    composeTestRule.setContent {
      val currentThinking by thinkingState.collectAsState()
      VedTheme(themeMode = ThemeMode.LIGHT) {
        StreamingChatMessageItem(
          message = placeholderMsg,
          streamingTextFlow = streamFlow,
          thinkingStatusText = currentThinking,
          isLastAssistantMessage = true,
          onRegenerate = {},
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("thinking_indicator").assertIsDisplayed()
    composeTestRule.onNodeWithTag("thinking_live_status_text").assertIsDisplayed()
    composeTestRule.onNodeWithText("Analyzing SQLite index strategy…").assertIsDisplayed()

    thinkingState.value = null
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("thinking_indicator").assertIsDisplayed()
    composeTestRule.onNodeWithText("Thinking").assertIsDisplayed()

    streamFlow.value = "Add a composite index on `(conversationId, createdAt)`."
    composeTestRule.waitForIdle()
    assertTrue(
      composeTestRule.onAllNodes(hasTestTag("thinking_indicator")).fetchSemanticsNodes().isEmpty()
    )
    composeTestRule
      .onNodeWithText("Add a composite index on (conversationId, createdAt).", substring = true)
      .assertIsDisplayed()
  }

  @Test
  fun `speech locale resolver prioritizes user preference over system locale`() {
    val context = ApplicationProvider.getApplicationContext<Context>()

    // Explicit preferences
    assertEquals("bn-BD", SpeechAndTtsUtils.resolveSpeechLocaleTag(context, "bn-BD"))
    assertEquals("en-US", SpeechAndTtsUtils.resolveSpeechLocaleTag(context, "en-US"))

    // System preference falls back to standard locale tag
    val systemResolved = SpeechAndTtsUtils.resolveSpeechLocaleTag(context, "system")
    assertTrue(systemResolved.isNotBlank())
    assertTrue(systemResolved == "en-US" || systemResolved == "bn-BD" || systemResolved.contains("-"))
  }

  @Test
  fun `user preferences repository stores and observes voice input language`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefsRepo = UserPreferencesRepository(context)

    // Default is "system"
    assertEquals("system", prefsRepo.preferencesFlow.first().voiceInputLanguage)

    // Update to Bengali
    prefsRepo.setVoiceInputLanguage("bn-BD")
    assertEquals("bn-BD", prefsRepo.preferencesFlow.first().voiceInputLanguage)

    // Update to English
    prefsRepo.setVoiceInputLanguage("en-US")
    assertEquals("en-US", prefsRepo.preferencesFlow.first().voiceInputLanguage)

    // Reset to system
    prefsRepo.setVoiceInputLanguage("system")
    assertEquals("system", prefsRepo.preferencesFlow.first().voiceInputLanguage)
  }

  @Test
  fun `chat input bar renders redesigned claude-style 2-row layout with plus button, mic, and send`() {
    val inputText = MutableStateFlow("")
    var sendClicked = false
    var micClicked = false
    var attachClicked = false

    composeTestRule.setContent {
      val text by inputText.collectAsState()
      VedTheme(themeMode = ThemeMode.DARK) {
        ChatInputBar(
          text = text,
          onTextChange = { inputText.value = it },
          isGenerating = false,
          onSend = { sendClicked = true },
          onStop = {},
          isListening = false,
          onVoiceInputClick = { micClicked = true },
          pendingAttachments = emptyList(),
          onAttachFilesClick = { attachClicked = true },
          onRemoveAttachment = {},
        )
      }
    }

    composeTestRule.waitForIdle()
    // Verify top-row input field exists
    composeTestRule.onNodeWithTag("chat_input_field").assertIsDisplayed()

    // Verify bottom-row unified '+' attach button, mic button, and send/stop button exist
    composeTestRule.onNodeWithTag("attach_files_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("mic_input_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("send_or_stop_button").assertIsDisplayed()

    // Standalone skill sparkle button is no longer in the main bar row
    assertTrue(
      composeTestRule.onAllNodes(hasTestTag("skill_selector_button")).fetchSemanticsNodes().isEmpty()
    )

    // Click mic button
    composeTestRule.onNodeWithTag("mic_input_button").performClick()
    assertTrue(micClicked)

    // Type text and verify send button can be triggered
    inputText.value = "Tell me about quantum computing"
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("send_or_stop_button").performClick()
    assertTrue(sendClicked)
  }

  @Test
  fun `migration 5 to 6 adds cloud attachment columns and performance indices`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "ved_mig_5_6_test.db"
    context.deleteDatabase(dbName)

    val helper =
      FrameworkSQLiteOpenHelperFactory()
        .create(
          SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(
              object : SupportSQLiteOpenHelper.Callback(5) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `folders` (
                      `id` TEXT NOT NULL, `name` TEXT NOT NULL, `colorTag` TEXT, `createdAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `conversations` (
                      `id` TEXT NOT NULL, `title` TEXT NOT NULL, `provider` TEXT NOT NULL,
                      `modelId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                      `isPinned` INTEGER NOT NULL DEFAULT 0, `folderId` TEXT REFERENCES `folders`(`id`) ON DELETE SET NULL,
                      `branchedFromConversationId` TEXT, PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_conversations_folderId` ON `conversations` (`folderId`)"
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_conversations_isPinned_updatedAt` ON `conversations` (`isPinned`, `updatedAt`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages` (
                      `id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `role` TEXT NOT NULL,
                      `content` TEXT NOT NULL, `modelId` TEXT, `isError` INTEGER NOT NULL,
                      `createdAt` INTEGER NOT NULL, `imageUri` TEXT, `promptTokens` INTEGER,
                      `completionTokens` INTEGER, `activeSkillName` TEXT, PRIMARY KEY(`id`),
                      FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_conversationId_createdAt` ON `messages` (`conversationId`, `createdAt`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `message_attachments` (
                      `id` TEXT NOT NULL, `messageId` TEXT NOT NULL, `type` TEXT NOT NULL,
                      `displayName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `localPath` TEXT NOT NULL,
                      `sizeBytes` INTEGER NOT NULL, PRIMARY KEY(`id`),
                      FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_message_attachments_messageId` ON `message_attachments` (`messageId`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `memories` (
                      `id` TEXT NOT NULL, `content` TEXT NOT NULL, `category` TEXT NOT NULL,
                      `source` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_memories_updatedAt` ON `memories` (`updatedAt`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `skills` (
                      `id` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL,
                      `skillMarkdown` TEXT NOT NULL, `isEnabled` INTEGER NOT NULL, `source` TEXT NOT NULL,
                      `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_skills_updatedAt` ON `skills` (`updatedAt`)"
                  )
                  db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `skill_files` (
                      `id` TEXT NOT NULL, `skillId` TEXT NOT NULL, `fileName` TEXT NOT NULL,
                      `content` TEXT NOT NULL, PRIMARY KEY(`id`),
                      FOREIGN KEY(`skillId`) REFERENCES `skills`(`id`) ON DELETE CASCADE
                    )
                    """.trimIndent()
                  )
                  db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_skill_files_skillId` ON `skill_files` (`skillId`)"
                  )
                  db.execSQL(
                    "INSERT INTO conversations VALUES ('c5', 'V5 Chat', 'gemini', 'gemini-2.5-flash', 100, 100, 0, NULL, NULL)"
                  )
                  db.execSQL(
                    "INSERT INTO messages VALUES ('m5', 'c5', 'user', 'Attach clip', NULL, 0, 101, NULL, NULL, NULL, NULL)"
                  )
                  db.execSQL(
                    "INSERT INTO message_attachments VALUES ('a5', 'm5', 'video', 'clip.mp4', 'video/mp4', '/tmp/clip.mp4', 1024)"
                  )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
              }
            )
            .build()
        )
    helper.writableDatabase.close()
    helper.close()

    val migratedDb =
      Room.databaseBuilder(context, VedDatabase::class.java, dbName)
        .addMigrations(
          VedDatabase.MIGRATION_1_2,
          VedDatabase.MIGRATION_2_3,
          VedDatabase.MIGRATION_3_4,
          VedDatabase.MIGRATION_4_5,
          VedDatabase.MIGRATION_5_6,
          VedDatabase.MIGRATION_6_7,
        )
        .build()
    try {
      val chatDao = migratedDb.chatDao()
      val msgWithAtt = chatDao.getMessagesWithAttachmentsSync("c5").first()
      assertEquals("a5", msgWithAtt.attachments.first().id)
      assertNull(msgWithAtt.attachments.first().storageUrl)
      assertNull(msgWithAtt.attachments.first().geminiFileUri)

      chatDao.updateAttachmentUploadState(
        attachmentId = "a5",
        uploadStatus = AttachmentUploadStatus.UPLOADED,
        storageUrl = "uid/att/a5_clip.mp4",
      )
      chatDao.updateAttachmentGeminiFileUri(
        attachmentId = "a5",
        geminiFileUri = "https://generativelanguage.googleapis.com/v1beta/files/v6file",
        uploadedAt = 999L,
      )

      val updated = chatDao.getMessagesWithAttachmentsSync("c5").first().attachments.first()
      assertEquals(AttachmentUploadStatus.UPLOADED, updated.uploadStatus)
      assertEquals("uid/att/a5_clip.mp4", updated.storageUrl)
      assertEquals(
        "https://generativelanguage.googleapis.com/v1beta/files/v6file",
        updated.geminiFileUri,
      )
      assertEquals(999L, updated.geminiFileUploadedAt)
    } finally {
      migratedDb.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `attachment processor extracts zip rejects rar and blocks zip slip traversal`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val tempDir = File(context.cacheDir, "zip_test").apply { mkdirs() }
    val validZip = File(tempDir, "project.zip")
    ZipOutputStream(FileOutputStream(validZip)).use { zos ->
      zos.putNextEntry(ZipEntry("src/Main.kt"))
      zos.write("fun main() { println(\"hi\") }".toByteArray())
      zos.closeEntry()

      zos.putNextEntry(ZipEntry("src/Helper.kt"))
      zos.write("class Helper { val x = 42 }".toByteArray())
      zos.closeEntry()

      zos.putNextEntry(ZipEntry("src/Model.kt"))
      zos.write("data class Model(val id: String)".toByteArray())
      zos.closeEntry()

      zos.putNextEntry(ZipEntry("README.md"))
      zos.write("# Project".toByteArray())
      zos.closeEntry()
    }

    val rarFile = File(tempDir, "archive.rar").apply { writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21)) }
    val slipZip = File(tempDir, "evil.zip")
    ZipOutputStream(FileOutputStream(slipZip)).use { zos ->
      zos.putNextEntry(ZipEntry("../../etc/passwd"))
      zos.write("evil".toByteArray())
      zos.closeEntry()
    }

    try {
      val zipResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(validZip))
      assertTrue(zipResult is AttachmentPrepareResult.ZipExtracted)
      val extracted = zipResult as AttachmentPrepareResult.ZipExtracted
      assertEquals(4, extracted.attachments.size)
      assertTrue(extracted.isPrimarilyCode)
      assertTrue(extracted.summaryMessage.contains("Extracted 4 files from project.zip"))
      assertTrue(extracted.attachments.any { it.displayName == "src/Main.kt" })

      val rarResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(rarFile))
      assertTrue(rarResult is AttachmentPrepareResult.Failure)
      val rarFailure = rarResult as AttachmentPrepareResult.Failure
      assertEquals(AttachmentFailureReason.UNSUPPORTED_ARCHIVE, rarFailure.reason)
      assertTrue(rarFailure.userMessage.contains("Only .zip archives are supported"))

      val slipResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(slipZip))
      assertTrue(slipResult is AttachmentPrepareResult.Failure)
      assertEquals(
        AttachmentFailureReason.DECODE_FAILED,
        (slipResult as AttachmentPrepareResult.Failure).reason,
      )
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun `code mode helper detects code emits omitted file manifest and highlights syntax`() {
    assertTrue(CodeModeHelper.looksLikeCode("suspend fun fetchUser(id: String): User? { return repo.get(id) }"))
    assertFalse(CodeModeHelper.looksLikeCode("What is the weather in Dhaka today?"))
    assertEquals("Untitled.kt", CodeModeHelper.defaultFileNameForLanguage("kotlin"))
    assertEquals("script.py", CodeModeHelper.defaultFileNameForLanguage("python"))
    assertEquals("data.json", CodeModeHelper.defaultFileNameForLanguage("json"))

    val files =
      listOf(
        "Main.kt" to "fun main() { println(1) }",
        "Second.kt" to "val big = \"${"a".repeat(200)}\"",
        "Third.kt" to "val alsoBig = \"${"b".repeat(200)}\"",
      )
    val capped =
      CodeModeHelper.assembleCombinedTextAttachmentsWithCap(
        baseContent = "Review this code",
        textAttachments = files,
        maxTotalChars = 160,
      )
    assertTrue(capped.includedNames.contains("Main.kt"))
    assertTrue(capped.excludedNames.contains("Second.kt"))
    assertTrue(capped.excludedNames.contains("Third.kt"))
    assertTrue(capped.combinedText.contains("[Attachment manifest"))
    assertTrue(capped.combinedText.contains("Omitted (2): Second.kt, Third.kt"))

    var highlightedCount = 0
    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.DARK) {
        val syntax = LocalVedColors.current.syntax
        val annotated =
          CodeSyntaxHighlighter.highlight(
            code = "fun greet() = \"hello\" // comment",
            language = "kotlin",
            colors = syntax,
          )
        highlightedCount = annotated.spanStyles.size
      }
    }
    composeTestRule.waitForIdle()
    assertTrue(highlightedCount >= 3)
  }

  @Test
  fun `streaming ai client converts socket timeout into stalled connection message`() = runTest {
    val timeoutClient =
      OkHttpClient.Builder()
        .addInterceptor(
          Interceptor { _ -> throw SocketTimeoutException("read timed out") }
        )
        .build()

    val streamingClient = StreamingAiClient(timeoutClient)
    val chunks =
      streamingClient
        .streamChat(
          provider = AiProvider.GEMINI,
          modelId = "gemini-2.5-flash",
          apiKey = "test-key",
          history =
            listOf(
              MessageEntity(
                id = "m-timeout",
                conversationId = "c-timeout",
                role = MessageEntity.ROLE_USER,
                content = "Hello",
                createdAt = 1L,
              )
            ),
        )
        .toList()

    assertTrue(chunks.any { it is StreamChunk.Error && it.message == StreamingAiClient.STALLED_CONNECTION_MESSAGE })
  }

  @Test
  fun `compose ui displays code mode toggle export copy buttons upload progress and slow notice`() {
    var codeModeToggled = false
    var exportedLang = ""
    var exportedCode = ""

    val uploadingAttachment =
      PendingAttachment(
        id = "att-up",
        type = AttachmentTypes.VIDEO,
        displayName = "demo.mp4",
        mimeType = "video/mp4",
        localPath = "/tmp/demo.mp4",
        sizeBytes = 20L * 1024L * 1024L,
        uploadStatus = AttachmentUploadStatus.UPLOADING,
        uploadProgress = 0.45f,
        needsCloudUpload = true,
      )
    val failedAttachment =
      PendingAttachment(
        id = "att-fail",
        type = AttachmentTypes.ZIP,
        displayName = "broken.zip",
        mimeType = "application/zip",
        localPath = "/tmp/broken.zip",
        sizeBytes = 1024L,
        uploadStatus = AttachmentUploadStatus.FAILED,
        needsCloudUpload = true,
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.DARK) {
        LazyColumn(modifier = Modifier.testTag("test_scroll_list")) {
          item {
            ChatMessageItem(
              message =
                MessageEntity(
                  id = "m-wait",
                  conversationId = "c-ui",
                  role = MessageEntity.ROLE_ASSISTANT,
                  content = "",
                  modelId = "gemini-2.5-flash",
                  createdAt = 1L,
                ),
              displayContent = "",
              isStreaming = true,
              isTakingLonger = true,
              isLastAssistantMessage = true,
              onRegenerate = {},
            )
          }
          item {
            MarkdownText(
              markdown = "```kotlin\nfun hello() = 42\n```",
              onExportCode = { lang, code ->
                exportedLang = lang
                exportedCode = code
              },
            )
          }
          item {
            ChatInputBar(
              text = "",
              onTextChange = {},
              isGenerating = false,
              onSend = {},
              onStop = {},
              pendingAttachments = listOf(uploadingAttachment, failedAttachment),
              isCodeMode = true,
              onToggleCodeMode = { codeModeToggled = true },
            )
          }
        }
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("thinking_slow_notice").assertIsDisplayed()
    composeTestRule.onNodeWithTag("copy_code_block_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("export_code_block_button").performClick()
    assertEquals("kotlin", exportedLang)
    assertTrue(exportedCode.contains("fun hello() = 42"))

    composeTestRule.onNodeWithTag("test_scroll_list").performScrollToNode(hasTestTag("code_mode_toggle"))
    composeTestRule.onNodeWithTag("code_mode_active_banner").assertIsDisplayed()
    composeTestRule.onNodeWithTag("upload_progress_att-up").assertIsDisplayed()
    composeTestRule.onNodeWithTag("retry_attachment_att-fail").assertIsDisplayed()
    composeTestRule.onNodeWithTag("code_mode_toggle").performClick()
    assertTrue(codeModeToggled)
  }

  @Test
  fun `attachment processor extracts large 140-file typescript zip ignores node_modules and git and prioritizes source over lockfiles`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "large_zip_test").apply { mkdirs() }
      val largeRepoZip = File(tempDir, "motify-ts-Save--main.zip")
      ZipOutputStream(FileOutputStream(largeRepoZip)).use { zos ->
        zos.putNextEntry(ZipEntry("motify-ts-Save--main/package.json"))
        zos.write("{\"name\":\"motify-ts\"}".toByteArray())
        zos.closeEntry()

        zos.putNextEntry(ZipEntry("motify-ts-Save--main/package-lock.json"))
        zos.write("{\"lockfileVersion\":3}".toByteArray())
        zos.closeEntry()

        for (i in 1..140) {
          zos.putNextEntry(ZipEntry("motify-ts-Save--main/src/module_$i.ts"))
          zos.write("export const value$i: number = $i;\n".toByteArray())
          zos.closeEntry()
        }

        zos.putNextEntry(ZipEntry("motify-ts-Save--main/node_modules/pkg/index.js"))
        zos.write("module.exports = {};".toByteArray())
        zos.closeEntry()

        zos.putNextEntry(ZipEntry("motify-ts-Save--main/.git/HEAD"))
        zos.write("ref: refs/heads/main".toByteArray())
        zos.closeEntry()

        zos.putNextEntry(ZipEntry("motify-ts-Save--main/dist/bundle.js"))
        zos.write("console.log('dist');".toByteArray())
        zos.closeEntry()
      }

      try {
        val result = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(largeRepoZip))
        assertTrue(result is AttachmentPrepareResult.ZipExtracted)
        val extracted = result as AttachmentPrepareResult.ZipExtracted
        // 140 .ts files + package.json + package-lock.json = 142 (node_modules/.git/dist filtered out)
        assertEquals(142, extracted.attachments.size)
        assertTrue(extracted.isPrimarilyCode)
        assertTrue(extracted.attachments.none { it.displayName.contains("node_modules") })
        assertTrue(extracted.attachments.none { it.displayName.contains(".git/") })
        assertTrue(extracted.attachments.none { it.displayName.contains("/dist/") })
        assertTrue(extracted.attachments.any { it.displayName == "motify-ts-Save--main/src/module_140.ts" })
      } finally {
        tempDir.deleteRecursively()
      }

      val prioritized =
        CodeModeHelper.assembleCombinedTextAttachmentsWithCap(
          baseContent = "Analyze this TypeScript repo",
          textAttachments =
            listOf(
              "package-lock.json" to "x".repeat(400),
              "dist/vendor.min.js" to "y".repeat(400),
              "package.json" to "{\"name\":\"motify-ts\"}",
              "src/index.ts" to "export const ok = true;",
            ),
          maxTotalChars = 350,
        )
      assertTrue(prioritized.includedNames.contains("package.json"))
      assertTrue(prioritized.includedNames.contains("src/index.ts"))
      assertTrue(prioritized.excludedNames.contains("package-lock.json"))
      assertTrue(prioritized.excludedNames.contains("dist/vendor.min.js"))
    }

  @Test
  fun `chat input bar displays preparing attachments indicator when active`() {
    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        ChatInputBar(
          text = "",
          onTextChange = {},
          isGenerating = false,
          onSend = {},
          onStop = {},
          isPreparingAttachments = true,
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("preparing_attachments_indicator").assertIsDisplayed()
    composeTestRule.onNodeWithText("Preparing attachments…").assertIsDisplayed()
  }

  @Test
  fun `attachment processor handles nested zips rejects over 500 entries and rejects over 50MB`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "zip_rules_test").apply { mkdirs() }

      try {
        // 1. Nested ZIP skipped gracefully while preserving normal files
        val nestedZip = File(tempDir, "outer.zip")
        ZipOutputStream(FileOutputStream(nestedZip)).use { zos ->
          zos.putNextEntry(ZipEntry("readme.md"))
          zos.write("# Hello".toByteArray())
          zos.closeEntry()

          zos.putNextEntry(ZipEntry("inner.zip"))
          zos.write(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
          zos.closeEntry()
        }
        val nestedResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(nestedZip))
        assertTrue(nestedResult is AttachmentPrepareResult.ZipExtracted)
        val nestedExtracted = nestedResult as AttachmentPrepareResult.ZipExtracted
        assertEquals(1, nestedExtracted.attachments.size)
        assertEquals(1, nestedExtracted.nestedZipCount)
        assertTrue(nestedExtracted.summaryMessage.contains("Extracted 1 files from outer.zip"))

        // 2. Over 500 files fails cleanly
        val tooManyZip = File(tempDir, "too_many.zip")
        ZipOutputStream(FileOutputStream(tooManyZip)).use { zos ->
          for (i in 1..505) {
            zos.putNextEntry(ZipEntry("src/f_$i.kt"))
            zos.write("val x = $i".toByteArray())
            zos.closeEntry()
          }
        }
        val manyResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(tooManyZip))
        assertTrue(manyResult is AttachmentPrepareResult.Failure)
        assertTrue((manyResult as AttachmentPrepareResult.Failure).userMessage.contains("500"))

        // 3. Over 50 MB decompressed size fails cleanly
        val hugeZip = File(tempDir, "huge_payload.zip")
        ZipOutputStream(FileOutputStream(hugeZip)).use { zos ->
          zos.putNextEntry(ZipEntry("big1.txt"))
          val block = ByteArray(1024 * 1024) { 'a'.code.toByte() }
          repeat(26) { zos.write(block) }
          zos.closeEntry()
          zos.putNextEntry(ZipEntry("big2.txt"))
          repeat(26) { zos.write(block) }
          zos.closeEntry()
        }
        val hugeResult = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(hugeZip))
        assertTrue(hugeResult is AttachmentPrepareResult.Failure)
        assertTrue((hugeResult as AttachmentPrepareResult.Failure).userMessage.contains("50 MB"))
      } finally {
        tempDir.deleteRecursively()
      }
    }

  @Test
  fun `tool prompt helper parses web search and run code tags and strips streaming prefixes`() {
    assertEquals(
      "latest kotlin release",
      ToolPromptHelper.parseSoleWebSearchTag("[WEB_SEARCH: latest kotlin release]"),
    )
    assertNull(
      ToolPromptHelper.parseSoleWebSearchTag("Sure!\n[WEB_SEARCH: latest kotlin release]")
    )

    val parsedPy =
      ToolPromptHelper.parseSoleRunCodeTag(
        """
        [RUN_CODE lang="python"]
        print(2 + 2)
        [/RUN_CODE]
        """.trimIndent()
      )
    assertEquals("python", parsedPy?.language)
    assertEquals("print(2 + 2)", parsedPy?.code)

    val parsedNode =
      ToolPromptHelper.parseSoleRunCodeTag(
        """
        [RUN_CODE lang="javascript"]
        console.log(42)
        [/RUN_CODE]
        """.trimIndent()
      )
    assertEquals("node", parsedNode?.language)
    assertEquals("console.log(42)", parsedNode?.code)

    assertEquals("", ToolPromptHelper.stripStreamingToolTags("[WEB_SEARCH: weather"))
    assertEquals("", ToolPromptHelper.stripStreamingToolTags("[RUN_CODE lang=\"python\"]\nprint(1)"))
    assertEquals("Normal answer", ToolPromptHelper.stripStreamingToolTags("Normal answer"))
  }

  @Test
  fun `web search repository auto mode falls back from failing tavily to serpapi`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = UserPreferencesRepository(context)
    val keyStore =
      object : ApiKeyStore(context) {
        override suspend fun getToolKey(tool: ToolApiKey): String =
          when (tool) {
            ToolApiKey.TAVILY -> "tvly-test-key"
            ToolApiKey.SERP_API -> "serp-test-key"
            ToolApiKey.E2B -> ""
          }

        override suspend fun hasToolKey(tool: ToolApiKey): Boolean =
          tool == ToolApiKey.TAVILY || tool == ToolApiKey.SERP_API
      }
    prefs.setPreferredSearchProvider("auto")

    val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    val interceptor = Interceptor { chain ->
      val req = chain.request()
      if (req.url.host.contains("tavily")) {
        Response.Builder()
          .request(req)
          .protocol(Protocol.HTTP_1_1)
          .code(500)
          .message("Server Error")
          .body("{}".toResponseBody("application/json".toMediaType()))
          .build()
      } else {
        val body =
          """
          {
            "organic_results": [
              {
                "title": "Kotlin Docs",
                "link": "https://kotlinlang.org/docs/home.html",
                "snippet": "Official Kotlin language documentation."
              }
            ]
          }
          """.trimIndent()
        Response.Builder()
          .request(req)
          .protocol(Protocol.HTTP_1_1)
          .code(200)
          .message("OK")
          .body(body.toResponseBody("application/json".toMediaType()))
          .build()
      }
    }
    val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
    val tavilyApi =
      Retrofit.Builder()
        .baseUrl("https://api.tavily.com/")
        .client(client)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(TavilyApiService::class.java)
    val serpApi =
      Retrofit.Builder()
        .baseUrl("https://serpapi.com/")
        .client(client)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(SerpApiService::class.java)

    val repo = WebSearchRepository(tavilyApi, serpApi, keyStore, prefs)
    val result = repo.search("kotlin documentation")
    assertTrue(result.isSuccess)
    val items = result.getOrThrow()
    assertEquals(1, items.size)
    assertEquals("Kotlin Docs", items.first().title)
    assertEquals("https://kotlinlang.org/docs/home.html", items.first().url)
  }

  @Test
  fun `e2b connect framing and code sandbox repository execute and handle expiry`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val keyStore =
      object : ApiKeyStore(context) {
        override suspend fun getToolKey(tool: ToolApiKey): String =
          if (tool == ToolApiKey.E2B) "e2b-test-key" else ""

        override suspend fun hasToolKey(tool: ToolApiKey): Boolean = tool == ToolApiKey.E2B
      }

    val stdoutB64 = android.util.Base64.encodeToString("hello sandbox\n".toByteArray(), android.util.Base64.NO_WRAP)
    val frame1 =
      E2bConnectFraming.encodeFrame(
        """{"event":{"data":{"stdout":"$stdoutB64"}}}"""
      )
    val frame2 =
      E2bConnectFraming.encodeFrame(
        """{"event":{"end":{"exitCode":0}}}"""
      )
    val endFrame =
      E2bConnectFraming.encodeFrame("""{}""", flags = E2bConnectFraming.FLAG_END_STREAM)
    val combinedResponse = frame1 + frame2 + endFrame

    val parsed = E2bConnectFraming.parseProcessStartResponse(combinedResponse)
    assertEquals("hello sandbox", parsed.stdout)
    assertEquals(0, parsed.exitCode)

    val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    var expireNextConnect = false
    val interceptor = Interceptor { chain ->
      val req = chain.request()
      val path = req.url.encodedPath
      when {
        req.url.host == "api.e2b.app" && path == "/sandboxes" -> {
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(
              """{"sandboxID":"sbx_123","domain":"e2b.app","envdAccessToken":"tok_abc"}"""
                .toResponseBody("application/json".toMediaType())
            )
            .build()
        }
        req.url.host == "api.e2b.app" && path.endsWith("/timeout") -> {
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(if (expireNextConnect) 404 else 204)
            .message("Status")
            .body(ByteArray(0).toResponseBody(null))
            .build()
        }
        req.url.host == "api.e2b.app" && path.endsWith("/connect") -> {
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(if (expireNextConnect) 404 else 200)
            .message("Status")
            .body(
              (if (expireNextConnect) "{}" else """{"sandboxID":"sbx_123","domain":"e2b.app"}""")
                .toResponseBody("application/json".toMediaType())
            )
            .build()
        }
        path.endsWith("/process.Process/Start") -> {
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(combinedResponse.toResponseBody(E2bConnectFraming.CONTENT_TYPE_CONNECT_JSON.toMediaType()))
            .build()
        }
        else -> {
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(404)
            .message("Not Found")
            .body(ByteArray(0).toResponseBody(null))
            .build()
        }
      }
    }

    val okClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
    val e2bApi =
      Retrofit.Builder()
        .baseUrl("https://api.e2b.app/")
        .client(okClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(E2bApiService::class.java)

    val repo = CodeSandboxRepository(e2bApi, okClient, keyStore)
    val execRes = repo.executeCode(sessionId = null, language = "python", code = "print('hello sandbox')")
    assertTrue(execRes.isSuccess)
    assertEquals("sbx_123", execRes.getOrThrow().sandboxId)
    assertEquals("hello sandbox", execRes.getOrThrow().stdout)

    expireNextConnect = true
    val expiredRes = repo.executeCode(sessionId = "sbx_123", language = "python", code = "print(1)")
    assertTrue(expiredRes.isFailure)
    assertTrue(expiredRes.exceptionOrNull() is SandboxExpiredException)
  }

  @Test
  fun `chat message item renders web search sources pill and sandbox execution card`() {
    val sourcesJson =
      ToolPromptHelper.encodeWebSearchSources(
        listOf(
          WebSearchResult(
            title = "Android Developers",
            url = "https://developer.android.com",
            snippet = "Build modern Android apps.",
          )
        )
      )
    val sandboxJson =
      ToolPromptHelper.encodeCodeExecutionRecord(
        CodeExecutionRecord(
          language = "python",
          code = "print(6 * 7)",
          stdout = "42",
          stderr = "",
          exitCode = 0,
          sandboxId = "sbx_99",
        )
      )

    val msg =
      MessageEntity(
        id = "m-tools",
        conversationId = "c-tools",
        role = MessageEntity.ROLE_ASSISTANT,
        content = "The result is 42.",
        createdAt = 1_000L,
        usedWebSearch = true,
        usedCodeExecution = true,
        webSearchSourcesJson = sourcesJson,
        codeExecutionJson = sandboxJson,
      )

    composeTestRule.setContent {
      VedTheme(themeMode = ThemeMode.LIGHT) {
        ChatMessageItem(
          message = msg,
          displayContent = msg.content,
          isStreaming = false,
          isLastAssistantMessage = true,
          onRegenerate = {},
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("sandbox_execution_card").assertIsDisplayed()
    composeTestRule.onNodeWithTag("sandbox_execution_badge").assertIsDisplayed()
    composeTestRule.onNodeWithTag("sandbox_terminal_output").assertIsDisplayed()
    composeTestRule.onNodeWithText("42").assertIsDisplayed()

    composeTestRule.onNodeWithTag("web_search_pill").assertIsDisplayed()
    composeTestRule.onNodeWithTag("web_search_pill").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("web_search_source_0").assertIsDisplayed()
    composeTestRule.onNodeWithText("https://developer.android.com").assertIsDisplayed()
  }

  @Test
  fun `room migration 6 to 7 adds activeSandboxId and tool columns preserving existing rows`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val dbName = "migration_6_to_7_test.db"
      context.deleteDatabase(dbName)

      val helper =
        FrameworkSQLiteOpenHelperFactory()
          .create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
              .name(dbName)
              .callback(
                object : SupportSQLiteOpenHelper.Callback(6) {
                  override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                      "CREATE TABLE IF NOT EXISTS `folders` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `colorTag` TEXT, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                    )
                    db.execSQL(
                      "CREATE TABLE IF NOT EXISTS `conversations` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `provider` TEXT NOT NULL, `modelId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isPinned` INTEGER NOT NULL DEFAULT 0, `folderId` TEXT, `branchedFromConversationId` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`folderId`) REFERENCES `folders`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_conversations_folderId` ON `conversations` (`folderId`)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_conversations_isPinned_updatedAt` ON `conversations` (`isPinned`, `updatedAt`)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_conversations_title` ON `conversations` (`title`)"
                    )
                    db.execSQL(
                      "CREATE TABLE IF NOT EXISTS `messages` (`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `modelId` TEXT, `createdAt` INTEGER NOT NULL, `isError` INTEGER NOT NULL, `imageUri` TEXT, `promptTokens` INTEGER, `completionTokens` INTEGER, `activeSkillName` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_messages_conversationId_createdAt` ON `messages` (`conversationId`, `createdAt`)"
                    )
                    db.execSQL(
                      "CREATE TABLE IF NOT EXISTS `message_attachments` (`id` TEXT NOT NULL, `messageId` TEXT NOT NULL, `type` TEXT NOT NULL, `displayName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `localPath` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `storageUrl` TEXT, `uploadStatus` TEXT, `geminiFileUri` TEXT, `geminiFileUploadedAt` INTEGER, PRIMARY KEY(`id`), FOREIGN KEY(`messageId`) REFERENCES `messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_message_attachments_messageId` ON `message_attachments` (`messageId`)"
                    )
                    db.execSQL(
                      "CREATE TABLE IF NOT EXISTS `memories` (`id` TEXT NOT NULL, `content` TEXT NOT NULL, `category` TEXT NOT NULL, `source` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_memories_updatedAt` ON `memories` (`updatedAt`)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_memories_content` ON `memories` (`content`)"
                    )
                    db.execSQL(
                      "CREATE TABLE IF NOT EXISTS `skills` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `skillMarkdown` TEXT NOT NULL, `isEnabled` INTEGER NOT NULL, `source` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_skills_updatedAt` ON `skills` (`updatedAt`)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_skills_isEnabled_updatedAt` ON `skills` (`isEnabled`, `updatedAt`)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_skills_name` ON `skills` (`name`)"
                    )
                    db.execSQL(
                      "CREATE TABLE IF NOT EXISTS `skill_files` (`id` TEXT NOT NULL, `skillId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `content` TEXT NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`skillId`) REFERENCES `skills`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                    )
                    db.execSQL(
                      "CREATE INDEX IF NOT EXISTS `index_skill_files_skillId` ON `skill_files` (`skillId`)"
                    )
                    db.execSQL(
                      "INSERT INTO `conversations` (`id`,`title`,`provider`,`modelId`,`createdAt`,`updatedAt`,`isPinned`) VALUES ('c6','Old chat','gemini','gemini-2.5-flash',100,200,0)"
                    )
                    db.execSQL(
                      "INSERT INTO `messages` (`id`,`conversationId`,`role`,`content`,`modelId`,`createdAt`,`isError`) VALUES ('m6','c6','assistant','Prior answer','gemini-2.5-flash',150,0)"
                    )
                  }

                  override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }
              )
              .build()
          )
      helper.writableDatabase.close()
      helper.close()

      val migratedDb =
        Room.databaseBuilder(context, VedDatabase::class.java, dbName)
          .addMigrations(
            VedDatabase.MIGRATION_1_2,
            VedDatabase.MIGRATION_2_3,
            VedDatabase.MIGRATION_3_4,
            VedDatabase.MIGRATION_4_5,
            VedDatabase.MIGRATION_5_6,
            VedDatabase.MIGRATION_6_7,
          )
          .build()
      try {
        val chatDao = migratedDb.chatDao()
        val conv = chatDao.getConversation("c6")
        assertEquals("Old chat", conv?.title)
        assertNull(conv?.activeSandboxId)

        chatDao.updateConversationSandboxId("c6", "sbx_persisted", 300L)
        assertEquals("sbx_persisted", chatDao.getConversation("c6")?.activeSandboxId)

        val msg = chatDao.getMessagesSync("c6").first()
        assertFalse(msg.usedWebSearch)
        assertFalse(msg.usedCodeExecution)
        assertNull(msg.webSearchSourcesJson)
        assertNull(msg.codeExecutionJson)
      } finally {
        migratedDb.close()
        context.deleteDatabase(dbName)
      }
    }
}
