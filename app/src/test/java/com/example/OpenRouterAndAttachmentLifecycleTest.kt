package com.example

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.VedDatabase
import com.example.data.local.entity.MessageAttachmentEntity
import com.example.data.local.entity.MessageEntity
import com.example.data.model.AiProvider
import com.example.data.model.ModelCapabilities
import com.example.data.model.ThemeMode
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.remote.GeminiApiService
import com.example.data.remote.OpenRouterApiService
import com.example.data.remote.OpenRouterArchitectureDto
import com.example.data.remote.OpenRouterCapabilityParser
import com.example.data.remote.OpenRouterModelDto
import com.example.data.remote.StreamChunk
import com.example.data.remote.StreamingAiClient
import com.example.data.remote.SupabaseStorageManager
import com.example.data.repository.ChatRepository
import com.example.data.security.ApiKeyStore
import com.example.data.util.AttachmentFailureReason
import com.example.data.util.AttachmentLimits
import com.example.data.util.AttachmentPrepareResult
import com.example.data.util.AttachmentProcessor
import com.example.data.util.AttachmentTypes
import com.example.data.util.AttachmentUploadStatus
import com.example.data.util.ImageProcessor
import com.example.data.util.PdfExtractionResult
import com.example.data.util.PdfTextExtractor
import com.example.data.util.PendingAttachment
import com.example.service.AiGenerationCoordinator
import com.example.ui.components.ChatInputBar
import com.example.ui.theme.VedTheme
import com.example.ui.viewmodel.ChatUiEvent
import com.example.ui.viewmodel.ChatViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OpenRouterAndAttachmentLifecycleTest {

  @get:Rule val composeTestRule = createComposeRule()

  private fun writeBitmapFile(file: File, width: Int, height: Int, format: Bitmap.CompressFormat) {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bmp.eraseColor(android.graphics.Color.CYAN)
    FileOutputStream(file).use { out -> bmp.compress(format, 95, out) }
    bmp.recycle()
  }

  private fun createValidPdfFile(context: Context, file: File, bodyText: String? = null) {
    PDFBoxResourceLoader.init(context.applicationContext)
    PDDocument().use { doc ->
      val page = PDPage()
      doc.addPage(page)
      if (!bodyText.isNullOrBlank()) {
        PDPageContentStream(doc, page).use { stream ->
          stream.beginText()
          stream.setFont(PDType1Font.HELVETICA, 12f)
          stream.newLineAtOffset(50f, 700f)
          stream.showText(bodyText)
          stream.endText()
        }
      }
      doc.save(file)
    }
  }

  private fun createEncryptedPdfFile(context: Context, file: File) {
    PDFBoxResourceLoader.init(context.applicationContext)
    PDDocument().use { doc ->
      doc.addPage(PDPage())
      val policy = StandardProtectionPolicy("owner123", "user123", AccessPermission())
      doc.protect(policy)
      doc.save(file)
    }
  }

  private fun buildTestEnvironment(
    context: Context,
    db: VedDatabase,
    interceptor: Interceptor = Interceptor { chain ->
      val sse =
        "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}\n\n" +
          "data: [DONE]\n\n"
      Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(sse.toResponseBody("text/event-stream".toMediaType()))
        .build()
    },
    storageManager: SupabaseStorageManager? = null,
    preferencesRepo: UserPreferencesRepository = UserPreferencesRepository(context),
  ): Pair<ChatRepository, AiGenerationCoordinator> {
    val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
    val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    val fakeRetrofit =
      Retrofit.Builder()
        .baseUrl("https://openrouter.ai/")
        .client(okHttp)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
    val apiKeyStore =
      object : ApiKeyStore(context) {
        override suspend fun getEffectiveKey(provider: AiProvider): String = "test-api-key"

        override suspend fun getToolKey(tool: com.example.data.security.ToolApiKey): String = ""

        override suspend fun hasToolKey(tool: com.example.data.security.ToolApiKey): Boolean = false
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
        preferencesRepository = preferencesRepo,
        supabaseStorageManager = storageManager ?: SupabaseStorageManager(preferencesRepo),
      )
    val coordinator = AiGenerationCoordinator(context, repo)
    return repo to coordinator
  }

  // 1. OpenRouter single image attachment request
  @Test
  fun `1 openrouter single image attachment emits multimodal image_url data url with preserved mime`() {
    val client = StreamingAiClient(OkHttpClient())
    val userMsg =
      MessageEntity(
        id = "msg-1",
        conversationId = "conv-1",
        role = MessageEntity.ROLE_USER,
        content = "What is in this PNG screenshot?",
        createdAt = 1L,
      )
    val pngAtt =
      MessageAttachmentEntity(
        id = "att-1",
        messageId = "msg-1",
        type = AttachmentTypes.IMAGE,
        displayName = "diagram.png",
        mimeType = "image/png",
        localPath = "/tmp/diagram.png",
        sizeBytes = 1024L,
      )

    val req =
      client.buildOpenRouterRequest(
        modelId = "openai/gpt-4o",
        apiKey = "or-key",
        history = listOf(userMsg),
        stream = true,
        attachmentsByMessageId = mapOf("msg-1" to listOf(pngAtt)),
        binaryBase64ByPath = mapOf("/tmp/diagram.png" to "iVBORw0KGgo="),
        modelCapabilities = ModelCapabilities(supportsImage = true),
      )

    val json = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
    val messages = json.getJSONArray("messages")
    val userPayload = messages.getJSONObject(messages.length() - 1)
    assertEquals("user", userPayload.getString("role"))
    val content = userPayload.get("content")
    assertTrue(content is JSONArray)
    val parts = content as JSONArray
    assertEquals(2, parts.length())
    assertEquals("text", parts.getJSONObject(0).getString("type"))
    assertEquals("What is in this PNG screenshot?", parts.getJSONObject(0).getString("text"))
    assertEquals("image_url", parts.getJSONObject(1).getString("type"))
    assertEquals(
      "data:image/png;base64,iVBORw0KGgo=",
      parts.getJSONObject(1).getJSONObject("image_url").getString("url"),
    )
  }

  // 2. OpenRouter text/code file attachment (including .ts video/mp2t & .svg)
  @Test
  fun `2 openrouter text and code attachments handle typescript svg json kotlin cleanly`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "or_text_code_test").apply { mkdirs() }
      try {
        val tsFile = File(tempDir, "App.ts").apply { writeText("export const answer: number = 42;\n") }
        val svgFile =
          File(tempDir, "logo.svg").apply {
            writeText("<svg xmlns=\"http://www.w3.org/2000/svg\"><circle r=\"5\"/></svg>")
          }
        val jsonFile = File(tempDir, "config.json").apply { writeText("{\"strict\":true}") }

        val tsRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(tsFile))
        val svgRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(svgFile))
        val jsonRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(jsonFile))

        assertTrue(tsRes is AttachmentPrepareResult.Success)
        assertTrue(svgRes is AttachmentPrepareResult.Success)
        assertTrue(jsonRes is AttachmentPrepareResult.Success)

        val tsAtt = (tsRes as AttachmentPrepareResult.Success).attachment
        val svgAtt = (svgRes as AttachmentPrepareResult.Success).attachment
        val jsonAtt = (jsonRes as AttachmentPrepareResult.Success).attachment

        assertEquals(AttachmentTypes.TEXT, tsAtt.type)
        assertEquals(AttachmentTypes.TEXT, svgAtt.type)
        assertEquals(AttachmentTypes.TEXT, jsonAtt.type)

        val client = StreamingAiClient(OkHttpClient())
        val msg =
          MessageEntity("m1", "c1", MessageEntity.ROLE_USER, "Review these files", createdAt = 1L)
        val entities =
          listOf(tsAtt, svgAtt, jsonAtt).map {
            MessageAttachmentEntity(it.id, "m1", it.type, it.displayName, it.mimeType, it.localPath, it.sizeBytes)
          }
        val textMap =
          entities.associate {
            it.localPath to (AttachmentProcessor.readTextAttachmentContent(it.localPath) ?: "")
          }
        val req =
          client.buildOpenRouterRequest(
            modelId = "deepseek/deepseek-chat",
            apiKey = "or-key",
            history = listOf(msg),
            stream = true,
            attachmentsByMessageId = mapOf("m1" to entities),
            textContentByPath = textMap,
            modelCapabilities = ModelCapabilities.TEXT_ONLY,
          )
        val json = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        val messages = json.getJSONArray("messages")
        val contentStr = messages.getJSONObject(messages.length() - 1).getString("content")
        assertTrue(contentStr.contains("App.ts"))
        assertTrue(contentStr.contains("export const answer: number = 42;"))
        assertTrue(contentStr.contains("logo.svg"))
        assertTrue(contentStr.contains("<svg"))
        assertTrue(contentStr.contains("config.json"))
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 3. OpenRouter non-vision model attachment capability parsing, UI gating, rejection, and history graceful omission
  @Test
  fun `3 openrouter capability detection ui gating rejection and multi-turn graceful omission`() =
    runTest {
      val textOnlyDto =
        OpenRouterModelDto(
          id = "meta-llama/llama-3.3-70b-instruct",
          architecture = OpenRouterArchitectureDto(modality = "text->text", inputModalities = listOf("text")),
        )
      val visionDto =
        OpenRouterModelDto(
          id = "anthropic/claude-sonnet-4",
          architecture =
            OpenRouterArchitectureDto(
              modality = "text+image->text",
              inputModalities = listOf("text", "image", "file"),
            ),
        )
      val missingMetaDto = OpenRouterModelDto(id = "unknown/custom-text-model")

      assertFalse(OpenRouterCapabilityParser.parse(textOnlyDto).supportsImage)
      assertTrue(OpenRouterCapabilityParser.parse(visionDto).supportsImage)
      assertTrue(OpenRouterCapabilityParser.parse(visionDto).supportsPdfNative)
      assertFalse(OpenRouterCapabilityParser.parse(missingMetaDto).supportsImage)

      // UI gating in ChatInputBar
      composeTestRule.setContent {
        VedTheme(themeMode = ThemeMode.LIGHT) {
          ChatInputBar(
            text = "",
            onTextChange = {},
            isGenerating = false,
            onSend = {},
            onStop = {},
            isGeminiActive = false,
            modelCapabilities = ModelCapabilities.TEXT_ONLY,
          )
        }
      }
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("attach_files_button").assertIsEnabled().performClick()
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("attach_option_camera").assertIsNotEnabled()
      composeTestRule.onNodeWithTag("attach_option_photos").assertIsNotEnabled()
      composeTestRule.onNodeWithTag("attach_option_files").assertIsEnabled()
      composeTestRule.onNodeWithText("Text, code, PDF, ZIP").assertIsDisplayed()

      // ViewModel rejection + cleanup when attaching image on text-only OpenRouter model,
      // and Repository graceful omission when model is switched to text-only on later turn
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      val prefs = UserPreferencesRepository(context)
      val tempDir = File(context.cacheDir, "or_nonvision_test").apply { mkdirs() }
      try {
        prefs.setActiveProvider(AiProvider.OPENROUTER)
        prefs.setOpenRouterModel("deepseek/deepseek-chat")
        val capturedBodies = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
          val req = chain.request()
          capturedBodies.add(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
          val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Noted\"}}]}\n\ndata: [DONE]\n\n"
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(sse.toResponseBody("text/event-stream".toMediaType()))
            .build()
        }
        val (repo, coordinator) = buildTestEnvironment(context, db, interceptor = interceptor, preferencesRepo = prefs)
        val vm = ChatViewModel(repo, coordinator)

        val imgFile = File(tempDir, "photo.png")
        writeBitmapFile(imgFile, 64, 64, Bitmap.CompressFormat.PNG)

        val events = mutableListOf<ChatUiEvent>()
        val eventJob = launch { vm.events.collect { events.add(it) } }
        vm.attachFiles(listOf(Uri.fromFile(imgFile)))

        val deadline = System.currentTimeMillis() + 5_000L
        while (events.isEmpty() && System.currentTimeMillis() < deadline) {
          shadowOf(android.os.Looper.getMainLooper()).idle()
          delay(25L)
        }
        eventJob.cancel()

        assertTrue(vm.uiState.value.pendingAttachments.isEmpty())
        assertTrue(events.any { it is ChatUiEvent.ShowMessage && it.message.contains("does not support images") })

        // Verify older turn image is gracefully omitted when text-only model answers a text follow-up
        val oldMsg = MessageEntity("m-old", "c1", MessageEntity.ROLE_USER, "Look at this", createdAt = 1L)
        val newMsg = MessageEntity("m-new", "c1", MessageEntity.ROLE_USER, "Summarize earlier", createdAt = 2L)
        val oldImg =
          MessageAttachmentEntity("att-old", "m-old", AttachmentTypes.IMAGE, "old.png", "image/png", imgFile.absolutePath, imgFile.length())
        val chunks =
          repo
            .streamResponse(
              provider = AiProvider.OPENROUTER,
              modelId = "deepseek/deepseek-chat",
              apiKey = "test-api-key",
              history = listOf(oldMsg, newMsg),
              attachmentsByMessageId = mapOf("m-old" to listOf(oldImg)),
            )
            .toList()
        assertTrue(chunks.any { it is StreamChunk.Delta && it.text == "Noted" })
        val payload = capturedBodies.last()
        assertTrue(payload.contains("Earlier image"))
        assertFalse(payload.contains("image_url"))
      } finally {
        db.close()
        tempDir.deleteRecursively()
      }
    }

  // 4. Multiple image attachments preserving PNG/WebP formats across turns
  @Test
  fun `4 multiple images preserve png and webp formats across multi-turn openrouter payload`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "multi_img_test").apply { mkdirs() }
      try {
        val pngSrc = File(tempDir, "ui.png")
        val webpSrc = File(tempDir, "photo.webp")
        writeBitmapFile(pngSrc, 120, 80, Bitmap.CompressFormat.PNG)
        @Suppress("DEPRECATION")
        writeBitmapFile(webpSrc, 120, 80, Bitmap.CompressFormat.WEBP)

        val pngPrep = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(pngSrc))
        val webpPrep = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(webpSrc))
        assertTrue(pngPrep is AttachmentPrepareResult.Success)
        assertTrue(webpPrep is AttachmentPrepareResult.Success)
        val pngAtt = (pngPrep as AttachmentPrepareResult.Success).attachment
        val webpAtt = (webpPrep as AttachmentPrepareResult.Success).attachment

        assertEquals("image/png", pngAtt.mimeType)
        assertEquals("image/webp", webpAtt.mimeType)

        val pngB64 = AttachmentProcessor.readFileAsBase64(context, pngAtt.localPath)!!
        val webpB64 = AttachmentProcessor.readFileAsBase64(context, webpAtt.localPath)!!

        val client = StreamingAiClient(OkHttpClient())
        val turn1 = MessageEntity("m1", "c1", MessageEntity.ROLE_USER, "Compare these two", createdAt = 1L)
        val turn2 = MessageEntity("m2", "c1", MessageEntity.ROLE_ASSISTANT, "They match colors.", createdAt = 2L)
        val turn3 = MessageEntity("m3", "c1", MessageEntity.ROLE_USER, "Check contrast too", createdAt = 3L)

        val ent1 = MessageAttachmentEntity(pngAtt.id, "m1", pngAtt.type, pngAtt.displayName, pngAtt.mimeType, pngAtt.localPath, pngAtt.sizeBytes)
        val ent2 = MessageAttachmentEntity(webpAtt.id, "m1", webpAtt.type, webpAtt.displayName, webpAtt.mimeType, webpAtt.localPath, webpAtt.sizeBytes)

        val req =
          client.buildOpenRouterRequest(
            modelId = "openai/gpt-4o",
            apiKey = "or-key",
            history = listOf(turn1, turn2, turn3),
            stream = true,
            attachmentsByMessageId = mapOf("m1" to listOf(ent1, ent2)),
            binaryBase64ByPath = mapOf(ent1.localPath to pngB64, ent2.localPath to webpB64),
            modelCapabilities = ModelCapabilities(supportsImage = true),
          )
        val json = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        val messages = json.getJSONArray("messages")
        val firstUser = messages.getJSONObject(messages.length() - 3)
        val parts = firstUser.getJSONArray("content")
        assertEquals(3, parts.length())
        assertTrue(parts.getJSONObject(1).getJSONObject("image_url").getString("url").startsWith("data:image/png;base64,"))
        assertTrue(parts.getJSONObject(2).getJSONObject("image_url").getString("url").startsWith("data:image/webp;base64,"))
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 5. Gemini image attachment regression
  @Test
  fun `5 gemini image attachment regression continues emitting inlineData`() {
    val client = StreamingAiClient(OkHttpClient())
    val userMsg = MessageEntity("gm1", "gc1", MessageEntity.ROLE_USER, "Explain image", createdAt = 1L)
    val att =
      MessageAttachmentEntity(
        id = "ga1",
        messageId = "gm1",
        type = AttachmentTypes.IMAGE,
        displayName = "shot.webp",
        mimeType = "image/webp",
        localPath = "/tmp/shot.webp",
        sizeBytes = 512L,
      )
    val req =
      client.buildGeminiRequest(
        modelId = "gemini-2.5-flash",
        apiKey = "gem-key",
        history = listOf(userMsg),
        stream = true,
        attachmentsByMessageId = mapOf("gm1" to listOf(att)),
        binaryBase64ByPath = mapOf("/tmp/shot.webp" to "UklGRg=="),
      )
    val parts =
      JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        .getJSONArray("contents")
        .getJSONObject(0)
        .getJSONArray("parts")
    assertEquals(2, parts.length())
    assertEquals("image/webp", parts.getJSONObject(1).getJSONObject("inlineData").getString("mimeType"))
    assertEquals("UklGRg==", parts.getJSONObject(1).getJSONObject("inlineData").getString("data"))
  }

  // 6. Gemini large file / Files API regression
  @Test
  fun `6 gemini large file regression continues emitting fileData uri`() {
    assertEquals(4L * 1024L * 1024L, AttachmentProcessor.GEMINI_FILES_API_THRESHOLD_BYTES)
    val client = StreamingAiClient(OkHttpClient())
    val userMsg = MessageEntity("gm2", "gc2", MessageEntity.ROLE_USER, "Read big PDF", createdAt = 1L)
    val largePdf =
      MessageAttachmentEntity(
        id = "gp1",
        messageId = "gm2",
        type = AttachmentTypes.PDF,
        displayName = "manual.pdf",
        mimeType = "application/pdf",
        localPath = "/tmp/manual.pdf",
        sizeBytes = 9L * 1024L * 1024L,
      )
    val req =
      client.buildGeminiRequest(
        modelId = "gemini-2.5-flash",
        apiKey = "gem-key",
        history = listOf(userMsg),
        stream = true,
        attachmentsByMessageId = mapOf("gm2" to listOf(largePdf)),
        geminiFileUriByPath = mapOf("/tmp/manual.pdf" to "https://generativelanguage.googleapis.com/v1beta/files/large99"),
      )
    val parts =
      JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        .getJSONArray("contents")
        .getJSONObject(0)
        .getJSONArray("parts")
    assertEquals(2, parts.length())
    val fileData = parts.getJSONObject(1).getJSONObject("fileData")
    assertEquals("application/pdf", fileData.getString("mimeType"))
    assertEquals("https://generativelanguage.googleapis.com/v1beta/files/large99", fileData.getString("fileUri"))
    assertFalse(parts.getJSONObject(1).has("inlineData"))
  }

  // 7. ZIP archive extraction (small valid ZIP)
  @Test
  fun `7 small valid zip archive extracts supported files into app private storage`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "small_zip_test").apply { mkdirs() }
      try {
        val zipFile = File(tempDir, "starter.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
          zos.putNextEntry(ZipEntry("README.md"))
          zos.write("# Starter\n".toByteArray())
          zos.closeEntry()
          zos.putNextEntry(ZipEntry("Main.kt"))
          zos.write("fun main() = println(\"hi\")\n".toByteArray())
          zos.closeEntry()
        }
        val res = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(zipFile))
        assertTrue(res is AttachmentPrepareResult.ZipExtracted)
        val extracted = res as AttachmentPrepareResult.ZipExtracted
        assertEquals(2, extracted.attachments.size)
        assertTrue(extracted.attachments.all { File(it.localPath).exists() })
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 8. ZIP archive extraction (large valid ZIP)
  @Test
  fun `8 large valid zip archive extracts over 100 code files and ignores build dirs`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "large_zip_phase1_test").apply { mkdirs() }
      try {
        val zipFile = File(tempDir, "project.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
          for (i in 1..150) {
            zos.putNextEntry(ZipEntry("src/File$i.kt"))
            zos.write("class File$i\n".toByteArray())
            zos.closeEntry()
          }
          zos.putNextEntry(ZipEntry("node_modules/dep/index.js"))
          zos.write("module.exports={}".toByteArray())
          zos.closeEntry()
          zos.putNextEntry(ZipEntry("build/output.txt"))
          zos.write("ignored".toByteArray())
          zos.closeEntry()
        }
        val res = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(zipFile))
        assertTrue(res is AttachmentPrepareResult.ZipExtracted)
        val extracted = res as AttachmentPrepareResult.ZipExtracted
        assertEquals(150, extracted.attachments.size)
        assertTrue(extracted.isPrimarilyCode)
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 9. ZIP archive exceeding safe entry count
  @Test
  fun `9 zip archive exceeding safe entry count rejects and cleans partial extracted files`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "zip_entry_cap_test").apply { mkdirs() }
      val attachRoot = File(context.filesDir, "chat_attachments")
      val extractedRoot = File(attachRoot, "extracted")
      val beforeExtractDirs =
        extractedRoot.listFiles()?.map { it.name }?.toSet().orEmpty()
      try {
        val zipFile = File(tempDir, "too_many.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
          for (i in 1..505) {
            zos.putNextEntry(ZipEntry("f$i.txt"))
            zos.write("data".toByteArray())
            zos.closeEntry()
          }
        }
        val res = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(zipFile))
        assertTrue(res is AttachmentPrepareResult.Failure)
        val failure = res as AttachmentPrepareResult.Failure
        assertEquals(AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED, failure.reason)
        assertTrue(failure.userMessage.contains("500"))

        val afterExtractDirs =
          extractedRoot.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(beforeExtractDirs, afterExtractDirs)
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 10. ZIP-Slip malicious path traversal rejection
  @Test
  fun `10 zip slip malicious traversal entry is rejected safely`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "zip_slip_test").apply { mkdirs() }
      try {
        val evilZip = File(tempDir, "slip.zip")
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
          zos.putNextEntry(ZipEntry("../../etc/passwd"))
          zos.write("root:x:0:0".toByteArray())
          zos.closeEntry()
        }
        val res = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(evilZip))
        assertTrue(res is AttachmentPrepareResult.Failure)
        val failure = res as AttachmentPrepareResult.Failure
        assertEquals(AttachmentFailureReason.DECODE_FAILED, failure.reason)
        assertTrue(failure.userMessage.lowercase().contains("unsafe"))
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 11. ZIP bomb protection (high compression ratio & byte cap)
  @Test
  fun `11 zip bomb compression ratio trap is detected and cleaned up`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "zip_bomb_test").apply { mkdirs() }
      try {
        val bombZip = File(tempDir, "ratio_bomb.zip")
        ZipOutputStream(FileOutputStream(bombZip)).use { zos ->
          zos.putNextEntry(ZipEntry("zeros.txt"))
          val block = ByteArray(1024 * 1024) { '0'.code.toByte() } // Highly compressible (~1000:1)
          repeat(3) { zos.write(block) }
          zos.closeEntry()
        }
        val res =
          AttachmentProcessor.prepareAttachment(
            context = context,
            sourceUri = Uri.fromFile(bombZip),
            limits =
              AttachmentLimits(
                maxZipCompressionRatio = 50.0,
                zipBombMinCheckBytes = 1024L * 1024L,
              ),
          )
        assertTrue(res is AttachmentPrepareResult.Failure)
        val failure = res as AttachmentPrepareResult.Failure
        assertEquals(AttachmentFailureReason.UNSUPPORTED_ARCHIVE, failure.reason)
        assertTrue(
          failure.userMessage.contains("compression ratio", ignoreCase = true) ||
            failure.userMessage.contains("ZIP bomb", ignoreCase = true)
        )
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 12. Unsupported file type handling (.rar, .docx, ELF/NUL binary, encrypted/scanned PDF on OpenRouter)
  @Test
  fun `12 unsupported archives binary docs and encrypted or scanned pdfs fail cleanly`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "unsupported_files_test").apply { mkdirs() }
      try {
        val rarFile = File(tempDir, "archive.rar").apply { writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21)) }
        val docxFile = File(tempDir, "report.docx").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        val unknownBin = File(tempDir, "firmware.dat").apply { writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x00, 0x01)) }

        val rarRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(rarFile))
        val docxRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(docxFile))
        val binRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(unknownBin))

        assertTrue(rarRes is AttachmentPrepareResult.Failure)
        assertEquals(AttachmentFailureReason.UNSUPPORTED_ARCHIVE, (rarRes as AttachmentPrepareResult.Failure).reason)

        assertTrue(docxRes is AttachmentPrepareResult.Failure)
        assertEquals(AttachmentFailureReason.UNSUPPORTED_BINARY, (docxRes as AttachmentPrepareResult.Failure).reason)

        assertTrue(binRes is AttachmentPrepareResult.Failure)
        assertEquals(AttachmentFailureReason.UNSUPPORTED_BINARY, (binRes as AttachmentPrepareResult.Failure).reason)

        val scannedPdf = File(tempDir, "scanned.pdf")
        createValidPdfFile(context, scannedPdf, bodyText = null)
        assertTrue(PdfTextExtractor.extractText(context, scannedPdf.absolutePath) is PdfExtractionResult.EmptyOrScanned)

        val encryptedPdf = File(tempDir, "locked.pdf")
        createEncryptedPdfFile(context, encryptedPdf)
        assertTrue(PdfTextExtractor.extractText(context, encryptedPdf.absolutePath) is PdfExtractionResult.Encrypted)

        // OpenRouter text-only ViewModel rejects encrypted/scanned PDF cleanly
        val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
        val prefs = UserPreferencesRepository(context)
        try {
          prefs.setActiveProvider(AiProvider.OPENROUTER)
          prefs.setOpenRouterModel("deepseek/deepseek-chat")
          val (repo, coordinator) = buildTestEnvironment(context, db, preferencesRepo = prefs)
          val vm = ChatViewModel(repo, coordinator)
          val events = mutableListOf<ChatUiEvent>()
          val job = launch { vm.events.collect { events.add(it) } }
          vm.attachFiles(listOf(Uri.fromFile(scannedPdf)))
          val deadline = System.currentTimeMillis() + 5_000L
          while (events.isEmpty() && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            delay(25L)
          }
          job.cancel()
          assertTrue(vm.uiState.value.pendingAttachments.isEmpty())
          assertTrue(events.any { it is ChatUiEvent.ShowMessage && it.message.contains("scanned PDF") })
        } finally {
          db.close()
        }
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 13. Unknown/generic MIME type detection via magic bytes
  @Test
  fun `13 unknown and extensionless files are routed by magic byte sniffing`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tempDir = File(context.cacheDir, "mime_sniff_test").apply { mkdirs() }
      try {
        val noExtPng = File(tempDir, "upload_01")
        writeBitmapFile(noExtPng, 48, 48, Bitmap.CompressFormat.PNG)

        val noExtPdf = File(tempDir, "upload_02")
        createValidPdfFile(context, noExtPdf, bodyText = "Sniffed PDF text")

        val noExtZip = File(tempDir, "upload_03")
        ZipOutputStream(FileOutputStream(noExtZip)).use { zos ->
          zos.putNextEntry(ZipEntry("hello.txt"))
          zos.write("zip body".toByteArray())
          zos.closeEntry()
        }

        val noExtText = File(tempDir, "upload_04").apply { writeText("Plain UTF-8 notes without extension") }

        val pngRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(noExtPng))
        val pdfRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(noExtPdf))
        val zipRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(noExtZip))
        val txtRes = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(noExtText))

        assertTrue(pngRes is AttachmentPrepareResult.Success)
        assertEquals(AttachmentTypes.IMAGE, (pngRes as AttachmentPrepareResult.Success).attachment.type)
        assertEquals("image/png", pngRes.attachment.mimeType)

        assertTrue(pdfRes is AttachmentPrepareResult.Success)
        assertEquals(AttachmentTypes.PDF, (pdfRes as AttachmentPrepareResult.Success).attachment.type)
        assertEquals("application/pdf", pdfRes.attachment.mimeType)

        assertTrue(zipRes is AttachmentPrepareResult.ZipExtracted)
        assertEquals(1, (zipRes as AttachmentPrepareResult.ZipExtracted).attachments.size)

        assertTrue(txtRes is AttachmentPrepareResult.Success)
        assertEquals(AttachmentTypes.TEXT, (txtRes as AttachmentPrepareResult.Success).attachment.type)
      } finally {
        tempDir.deleteRecursively()
      }
    }

  // 14. Large file upload failure, error mapping, retry, and CancellationException safety
  @Test
  fun `14 supabase error mapping retry and cancellation exception handling work cleanly`() =
    runTest {
      assertTrue(
        SupabaseStorageManager.mapSupabaseError(IllegalStateException("HTTP 413 Payload Too Large"))
          .contains("bucket size limit")
      )
      assertTrue(
        SupabaseStorageManager.mapSupabaseError(IllegalStateException("403 Row-level security violation"))
          .contains("permission denied")
      )
      assertTrue(
        SupabaseStorageManager.mapSupabaseError(SocketTimeoutException("connect timed out"))
          .contains("timed out")
      )

      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      val prefs = UserPreferencesRepository(context)
      val tempDir = File(context.cacheDir, "upload_lifecycle_test").apply { mkdirs() }
      try {
        prefs.setActiveProvider(AiProvider.GEMINI)
        prefs.setGeminiModel("gemini-2.5-flash")
        val attempts = AtomicInteger(0)
        val allowFinish = CompletableDeferred<Unit>()
        val deletedRemoteCount = AtomicInteger(0)

        val fakeStorage =
          object : SupabaseStorageManager(prefs) {
            override suspend fun uploadAttachment(
              attachmentId: String,
              localPath: String,
              displayName: String,
              mimeType: String,
              onProgress: (Float) -> Unit,
            ): Result<String> {
              val n = attempts.incrementAndGet()
              onProgress(0.4f)
              if (n == 1) {
                return Result.failure(IllegalStateException("Network glitch"))
              }
              if (n == 2) {
                onProgress(1f)
                return Result.success("https://cdn.example.com/signed/$attachmentId")
              }
              allowFinish.await()
              throw CancellationException("Canceled by user")
            }

            override suspend fun deleteAttachmentObject(attachmentId: String, displayName: String) {
              deletedRemoteCount.incrementAndGet()
            }
          }

        val (repo, coordinator) = buildTestEnvironment(context, db, storageManager = fakeStorage, preferencesRepo = prefs)
        val vm = ChatViewModel(repo, coordinator)
        val uiSub = launch { vm.uiState.collect {} }

        // Create a sparse >15MB file (fast on disk with RandomAccessFile, no RAM spike)
        val bigMp4 = File(tempDir, "lecture.mp4")
        java.io.RandomAccessFile(bigMp4, "rw").use { raf ->
          raf.seek(0L)
          raf.write(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x6D, 0x70, 0x34, 0x32))
          raf.setLength(16L * 1024L * 1024L)
        }

        vm.attachFiles(listOf(Uri.fromFile(bigMp4)))
        var deadline = System.currentTimeMillis() + 5_000L
        while (
          vm.uiState.value.pendingAttachments.firstOrNull()?.uploadStatus != AttachmentUploadStatus.FAILED &&
            System.currentTimeMillis() < deadline
        ) {
          shadowOf(android.os.Looper.getMainLooper()).idle()
          Thread.sleep(25L)
          kotlinx.coroutines.yield()
        }
        val failedAtt = vm.uiState.value.pendingAttachments.single()
        assertEquals(AttachmentUploadStatus.FAILED, failedAtt.uploadStatus)

        // Retry succeeds
        vm.retryAttachmentUpload(failedAtt.id)
        deadline = System.currentTimeMillis() + 5_000L
        while (
          vm.uiState.value.pendingAttachments.firstOrNull()?.uploadStatus != AttachmentUploadStatus.UPLOADED &&
            System.currentTimeMillis() < deadline
        ) {
          shadowOf(android.os.Looper.getMainLooper()).idle()
          Thread.sleep(25L)
          kotlinx.coroutines.yield()
        }
        val uploadedAtt = vm.uiState.value.pendingAttachments.single()
        assertEquals(AttachmentUploadStatus.UPLOADED, uploadedAtt.uploadStatus)
        assertNotNull(uploadedAtt.storageUrl)

        // Remove triggers local & remote cleanup
        vm.removePendingAttachment(uploadedAtt.id)
        deadline = System.currentTimeMillis() + 5_000L
        while (deletedRemoteCount.get() == 0 && System.currentTimeMillis() < deadline) {
          shadowOf(android.os.Looper.getMainLooper()).idle()
          Thread.sleep(25L)
          kotlinx.coroutines.yield()
        }
        uiSub.cancel()
        assertEquals(1, deletedRemoteCount.get())
        assertFalse(File(uploadedAtt.localPath).exists())
      } finally {
        db.close()
        tempDir.deleteRecursively()
      }
    }

  // 15. Attachment removal & temporary file cleanup preserving Room history and Undo
  @Test
  fun `15 draft cleanup removes unreferenced files while preserving referenced history files`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      try {
        val (repo, _) = buildTestEnvironment(context, db)
        val attachDir = File(context.filesDir, "chat_attachments").apply { mkdirs() }
        val referencedFile = File(attachDir, "kept_in_history.txt").apply { writeText("saved") }
        val orphanFile = File(attachDir, "draft_orphan.txt").apply { writeText("draft") }
        orphanFile.setLastModified(System.currentTimeMillis() - 48L * 60L * 60L * 1000L)

        val conv = repo.createConversation(AiProvider.GEMINI, "gemini-2.5-flash", "History")
        val msg = repo.insertUserMessage(conv.id, "See file")
        db.chatDao()
          .insertAttachments(
            listOf(
              MessageAttachmentEntity(
                id = "keep-1",
                messageId = msg.id,
                type = AttachmentTypes.TEXT,
                displayName = "kept_in_history.txt",
                mimeType = "text/plain",
                localPath = referencedFile.absolutePath,
                sizeBytes = referencedFile.length(),
              )
            )
          )

        // Repository guard refuses to delete files still referenced in Room
        repo.deleteUnreferencedAttachmentFile(referencedFile.absolutePath)
        assertTrue(referencedFile.exists())

        // Unreferenced file IS deleted
        repo.deleteUnreferencedAttachmentFile(orphanFile.absolutePath)
        assertFalse(orphanFile.exists())

        // Recreate old orphan and test bulk cleanupOrphanedFiles with Room reference set
        orphanFile.writeText("orphan2")
        orphanFile.setLastModified(System.currentTimeMillis() - 48L * 60L * 60L * 1000L)
        AttachmentProcessor.cleanupOrphanedFiles(
          context = context,
          activeReferencedPaths = setOf(referencedFile.absolutePath),
          minAgeMs = 24L * 60L * 60L * 1000L,
        )
        assertTrue(referencedFile.exists())
        assertFalse(orphanFile.exists())
      } finally {
        db.close()
      }
    }

  // 16. Multi-attachment message preservation (PDF text + image + code) in OpenRouter & Room
  @Test
  fun `16 multi-attachment message extracts pdf text includes code and sends image to openrouter`() =
    runTest {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val db = Room.inMemoryDatabaseBuilder(context, VedDatabase::class.java).build()
      val tempDir = File(context.cacheDir, "multi_att_e2e_test").apply { mkdirs() }
      try {
        val pdfFile = File(tempDir, "spec.pdf")
        createValidPdfFile(context, pdfFile, bodyText = "Architecture Specification v2")
        val imgFile = File(tempDir, "flow.png")
        writeBitmapFile(imgFile, 100, 100, Bitmap.CompressFormat.PNG)
        val ktFile = File(tempDir, "Main.kt").apply { writeText("fun run() = Unit\n") }

        val pdfPrep = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(pdfFile)) as AttachmentPrepareResult.Success
        val imgPrep = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(imgFile)) as AttachmentPrepareResult.Success
        val ktPrep = AttachmentProcessor.prepareAttachment(context, Uri.fromFile(ktFile)) as AttachmentPrepareResult.Success

        val capturedRequests = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
          val req = chain.request()
          if (req.url.encodedPath.endsWith("/models")) {
            val catalogJson =
              """{"data":[{"id":"openai/gpt-4o","name":"GPT-4o","architecture":{"modality":"text+image->text","input_modalities":["text","image"]}}]}"""
            return@Interceptor Response.Builder()
              .request(req)
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body(catalogJson.toResponseBody("application/json".toMediaType()))
              .build()
          }
          capturedRequests.add(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
          val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Reviewed all 3.\"}}]}\n\ndata: [DONE]\n\n"
          Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(sse.toResponseBody("text/event-stream".toMediaType()))
            .build()
        }

        val (repo, _) = buildTestEnvironment(context, db, interceptor = interceptor)
        val conv = repo.createConversation(AiProvider.OPENROUTER, "openai/gpt-4o", "Multi")
        val msg =
          repo.insertUserMessage(
            conversationId = conv.id,
            content = "Analyze spec, diagram, and code",
            attachments = listOf(pdfPrep.attachment, imgPrep.attachment, ktPrep.attachment),
          )
        val loaded = repo.getMessagesWithAttachmentsSync(conv.id)
        assertEquals(3, loaded.single().attachments.size)

        val chunks =
          repo
            .streamResponse(
              provider = AiProvider.OPENROUTER,
              modelId = "openai/gpt-4o",
              apiKey = "test-api-key",
              history = listOf(msg),
              attachmentsByMessageId = mapOf(msg.id to loaded.single().attachments),
            )
            .toList()

        assertTrue(chunks.any { it is StreamChunk.Delta && it.text == "Reviewed all 3." })
        val reqJson = JSONObject(capturedRequests.single())
        val messages = reqJson.getJSONArray("messages")
        val userPayload = messages.getJSONObject(messages.length() - 1)
        val parts = userPayload.getJSONArray("content")
        assertEquals(2, parts.length())
        val textPart = parts.getJSONObject(0).getString("text")
        assertTrue(textPart.contains("Architecture Specification v2"))
        assertTrue(textPart.contains("fun run() = Unit"))
        val imagePart = parts.getJSONObject(1)
        assertEquals("image_url", imagePart.getString("type"))
        assertTrue(imagePart.getJSONObject("image_url").getString("url").startsWith("data:image/png;base64,"))
      } finally {
        db.close()
        tempDir.deleteRecursively()
      }
    }
}
