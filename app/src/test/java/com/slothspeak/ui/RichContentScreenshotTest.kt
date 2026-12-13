package com.slothspeak.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ColorImage
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.serviceLoaderEnabled
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.harness.MediaAttachment
import com.slothspeak.harness.MediaKind
import com.slothspeak.harness.SourceItem
import com.slothspeak.tools.MediaStorage
import com.slothspeak.tools.OpenGraphFetcher
import com.slothspeak.ui.components.ImageLightboxContent
import com.slothspeak.ui.components.InlineImageBlock
import com.slothspeak.ui.components.LinkPreviewCard
import com.slothspeak.ui.components.SourcesRow
import com.slothspeak.ui.markdown.MarkdownText
import com.slothspeak.ui.theme.SlothSpeakTheme
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalRoborazziApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RichContentScreenshotTest {

    @get:Rule
    val roborazziRule = RoborazziRule(
        options = RoborazziRule.Options(
            roborazziOptions = RoborazziOptions(
                taskType = RoborazziTaskType.Record
            )
        )
    )

    @get:Rule
    val rule = createComposeRule()

    private fun appContext(): Context = ApplicationProvider.getApplicationContext()

    private fun fakeSuccessImageLoader(
        fetchCount: AtomicInteger = AtomicInteger(0)
    ): ImageLoader = ImageLoader.Builder(appContext())
        .serviceLoaderEnabled(false)
        .components {
            add(
                Fetcher.Factory<Uri> { _, _, _ ->
                    Fetcher {
                        fetchCount.incrementAndGet()
                        ImageFetchResult(
                            image = ColorImage(
                                color = 0xFF14532D.toInt(),
                                width = 640,
                                height = 360
                            ),
                            isSampled = false,
                            dataSource = DataSource.MEMORY
                        )
                    }
                },
                Uri::class
            )
        }
        .build()

    private fun fakeErrorImageLoader(): ImageLoader = ImageLoader.Builder(appContext())
        .serviceLoaderEnabled(false)
        .components {
            add(
                Fetcher.Factory<Uri> { _, _, _ ->
                    Fetcher { throw IOException("Simulated offline network error") }
                },
                Uri::class
            )
        }
        .build()

    @Test
    fun sourcesRow_richPreviewCards_rendersAndTapOpensUrl_png() {
        val openedUrls = mutableListOf<String>()
        val loader = fakeSuccessImageLoader()
        val sources = listOf(
            SourceItem(
                title = "Kotlin Coroutines Official Guide",
                url = "https://kotlinlang.org/docs/coroutines-guide.html",
                domain = "kotlinlang.org",
                snippet = "Write asynchronous, non-blocking code cleanly with structured concurrency.",
                age = "2 days ago",
                thumbnailUrl = "https://cdn.kotlinlang.org/thumb.png"
            ),
            SourceItem(
                title = "Jetpack Compose Architecture",
                url = "https://developer.android.com/develop/ui/compose",
                domain = "developer.android.com",
                snippet = "Declarative UI toolkit for modern Android apps with Material 3.",
                age = "1 week ago"
            ),
            SourceItem(
                title = "api.example.com/v1/status",
                url = "https://api.example.com/v1/status",
                domain = "api.example.com"
            )
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    SourcesRow(
                        sources = sources,
                        onOpenUrl = { openedUrls += it },
                        imageLoader = loader,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Sources (3)").assertExists()
        rule.onNodeWithText("kotlinlang.org").assertExists()
        rule.onNodeWithText("Kotlin Coroutines Official Guide").assertExists()
        rule.onNodeWithText("2 days ago").assertExists()
        rule.onNodeWithText("developer.android.com").assertExists()
        rule.onNodeWithText("Jetpack Compose Architecture").assertExists()

        rule.onNodeWithText("Kotlin Coroutines Official Guide").performClick()
        assertEquals(listOf("https://kotlinlang.org/docs/coroutines-guide.html"), openedUrls)

        rule.onRoot().captureRoboImage("build/ui-screenshots/richContent_sourcesRow.png")
    }

    @Test
    fun sourcesRow_emptyList_rendersNothing() {
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    SourcesRow(
                        sources = emptyList(),
                        onOpenUrl = {}
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onAllNodesWithText("Sources", substring = true).assertCountEquals(0)
    }

    @Test
    fun linkPreviewCard_hydratesOpenGraphAndBlocksUnsafeUrlTap() {
        val openedUrls = mutableListOf<String>()
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val html = """
                    <html><head>
                      <meta property="og:title" content="Hydrated OG Title" />
                      <meta property="og:description" content="Hydrated description from OpenGraph." />
                    </head></html>
                """.trimIndent()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/html; charset=utf-8")
                    .body(html.toResponseBody("text/html".toMediaType()))
                    .build()
            })
            .build()
        val fetcher = OpenGraphFetcher(httpClient = okHttp)

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(16.dp)
                    ) {
                        LinkPreviewCard(
                            source = SourceItem(
                                title = "example.com/hydrated",
                                url = "https://example.com/hydrated",
                                domain = "example.com"
                            ),
                            onOpenUrl = { openedUrls += it },
                            openGraphFetcher = fetcher,
                            enableOpenGraphPreviews = true,
                            autoLoadExternalImages = false
                        )
                        LinkPreviewCard(
                            source = SourceItem(
                                title = "Blocked Link",
                                url = "javascript:alert(1)",
                                domain = "malicious"
                            ),
                            onOpenUrl = { openedUrls += it },
                            autoLoadExternalImages = false
                        )
                    }
                }
            }
        }

        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithText("Hydrated OG Title").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Hydrated description from OpenGraph.").assertExists()

        // Unsafe URL tap must NOT invoke onOpenUrl
        rule.onNodeWithText("Blocked Link").performClick()
        assertTrue(openedUrls.isEmpty())

        // Safe URL tap invokes onOpenUrl
        rule.onNodeWithText("Hydrated OG Title").performClick()
        assertEquals(listOf("https://example.com/hydrated"), openedUrls)
    }

    @Test
    fun inlineImageBlock_tapToLoadBlockedAndErrorFallbacks_png() {
        val openedUrls = mutableListOf<String>()
        val blockedFetchCount = AtomicInteger(0)
        val successLoader = fakeSuccessImageLoader(blockedFetchCount)
        val errorLoader = fakeErrorImageLoader()

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        // 1. Tap-to-load placeholder when autoLoadExternalImages = false
                        InlineImageBlock(
                            attachment = MediaAttachment(
                                id = "img-tap",
                                kind = MediaKind.REMOTE_IMAGE,
                                uri = "https://images.example.com/architecture.png",
                                altText = "Streaming turn timeline architecture"
                            ),
                            mediaStorage = null,
                            autoLoadExternalImages = false,
                            imageLoader = successLoader
                        )

                        // 2. Unsafe URL blocked fallback (never calls Coil)
                        InlineImageBlock(
                            attachment = MediaAttachment(
                                id = "img-unsafe",
                                kind = MediaKind.REMOTE_IMAGE,
                                uri = "http://127.0.0.1:8080/internal-chart.png",
                                altText = "Internal image"
                            ),
                            mediaStorage = null,
                            autoLoadExternalImages = true,
                            imageLoader = successLoader
                        )

                        // 3. Error fallback state (domain + clickable "Open image")
                        InlineImageBlock(
                            attachment = MediaAttachment(
                                id = "img-error",
                                kind = MediaKind.REMOTE_IMAGE,
                                uri = "https://cdn.example.org/broken.png",
                                altText = "Network error sample"
                            ),
                            mediaStorage = null,
                            autoLoadExternalImages = true,
                            onOpenUrl = { openedUrls += it },
                            imageLoader = errorLoader
                        )
                    }
                }
            }
        }

        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithText("Open image").fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()

        // Tap-to-load placeholder visible and did NOT fetch automatically
        rule.onNodeWithText("Tap to load image from images.example.com").assertExists()
        rule.onNodeWithText("Streaming turn timeline architecture").assertExists()

        // Blocked card visible and Coil was never called for either card
        rule.onNodeWithText("Blocked unsafe image URL").assertExists()
        assertEquals(0, blockedFetchCount.get())

        // Error fallback shows domain + clickable "Open image" link
        rule.onNodeWithText("Couldn't load image from cdn.example.org").assertExists()
        rule.onNodeWithText("Open image").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/richContent_inlineImageStates.png")

        // Verify clicking "Open image" invokes onOpenUrl
        rule.onNodeWithText("Open image").performClick()
        assertEquals(listOf("https://cdn.example.org/broken.png"), openedUrls)

        // Verify tapping the placeholder initiates loading via Coil
        rule.onNodeWithText("Tap to load image from images.example.com").performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithContentDescription("Streaming turn timeline architecture")
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, blockedFetchCount.get())
    }

    @Test
    fun inlineImageBlock_localFileImageLoadsEvenWhenAutoLoadDisabled() {
        val tempRoot: File = Files.createTempDirectory("slothspeak-media-test").toFile()
        try {
            val storage = MediaStorage(tempRoot)
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                eraseColor(0xFF009933.toInt())
            }
            val pngBytes = ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
            val relativePath = storage.saveBase64Image(
                conversationId = 7L,
                base64Data = Base64.getEncoder().encodeToString(pngBytes),
                mimeType = "image/png"
            )!!

            val clickedAttachments = mutableListOf<MediaAttachment>()
            val attachment = MediaAttachment(
                id = "local-1",
                kind = MediaKind.LOCAL_FILE_IMAGE,
                uri = relativePath,
                altText = "MCP rendered chart"
            )

            rule.setContent {
                SlothSpeakTheme {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        InlineImageBlock(
                            attachment = attachment,
                            mediaStorage = storage,
                            autoLoadExternalImages = false,
                            onImageClick = { clickedAttachments += it },
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            }

            rule.waitUntil(timeoutMillis = 5_000) {
                rule.onAllNodesWithContentDescription("MCP rendered chart")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithContentDescription("MCP rendered chart").assertExists().performClick()
            assertEquals(listOf(attachment), clickedAttachments)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun imageLightboxContent_rendersCaptionAndControls_png() {
        var dismissed = false
        var opened = false
        val loader = fakeSuccessImageLoader()

        rule.setContent {
            SlothSpeakTheme {
                ImageLightboxContent(
                    imageModel = "https://cdn.example.com/high-res-chart.png",
                    onDismiss = { dismissed = true },
                    altText = "Quarterly latency distribution across streaming providers (p50 / p95).",
                    onShareOrOpen = { opened = true },
                    shareOrOpenContentDescription = "Open image",
                    imageLoader = loader,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithText("Quarterly latency distribution", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()

        rule.onNodeWithText("Quarterly latency distribution", substring = true).assertExists()
        rule.onNodeWithContentDescription("Close").assertExists()
        rule.onNodeWithContentDescription("Open image").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/richContent_imageLightbox.png")

        rule.onNodeWithContentDescription("Open image").performClick()
        assertTrue(opened)

        rule.onNodeWithContentDescription("Close").performClick()
        assertTrue(dismissed)
    }

    @Test
    fun markdownText_linksAndImagesRenderCleanly_png() {
        val clickedImages = mutableListOf<Pair<String, String?>>()
        val loader = fakeSuccessImageLoader()

        val markdownWithMedia = """
            ### Architecture Overview

            See the [Compose documentation](https://developer.android.com/compose) for details.

            ![Pipeline Diagram](https://cdn.example.com/pipeline.png)

            ![Blocked Local Image](https://127.0.0.1/private.png)
        """.trimIndent()

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    MarkdownText(
                        markdown = markdownWithMedia,
                        autoLoadExternalImages = true,
                        onImageClick = { url, alt -> clickedImages += url to alt },
                        imageLoader = loader,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithText("Pipeline Diagram").fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()

        rule.onNodeWithText("Architecture Overview").assertExists()
        rule.onNodeWithText("Compose documentation", substring = true).assertExists()
        rule.onNodeWithText("Pipeline Diagram").assertExists()
        rule.onNodeWithText("Blocked unsafe image URL").assertExists()

        rule.onRoot().captureRoboImage("build/ui-screenshots/richContent_markdownImages.png")

        // Tapping the loaded markdown image invokes onImageClick with URL and alt text
        rule.onNodeWithContentDescription("Pipeline Diagram").performClick()
        assertEquals(listOf("https://cdn.example.com/pipeline.png" to "Pipeline Diagram"), clickedImages)
    }

    @Test
    fun sourcesRow_minimalSourcesRenderCompactChips_andMarkdownInlineImageRespectsAutoLoadFlag() {
        val openedUrls = mutableListOf<String>()
        val fetchCount = AtomicInteger(0)
        val loader = fakeSuccessImageLoader(fetchCount)

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(16.dp)
                    ) {
                        SourcesRow(
                            sources = listOf(
                                SourceItem(
                                    title = "api.example.com/v1/health",
                                    url = "https://api.example.com/v1/health",
                                    domain = "api.example.com"
                                ),
                                SourceItem(
                                    title = "status.example.org",
                                    url = "https://status.example.org",
                                    domain = "status.example.org"
                                )
                            ),
                            onOpenUrl = { openedUrls += it }
                        )
                        MarkdownText(
                            markdown = "Status ![badge](https://cdn.example.com/badge.png) and ![unsafe](http://127.0.0.1/x.png) ok.",
                            autoLoadExternalImages = false,
                            imageLoader = loader
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Sources (2)").assertExists()
        rule.onNodeWithText("api.example.com").assertExists().performClick()
        assertEquals(listOf("https://api.example.com/v1/health"), openedUrls)

        // Inline markdown images must never fetch when autoLoadExternalImages = false
        assertEquals(0, fetchCount.get())
        rule.onNodeWithText("Status", substring = true).assertExists()
    }
}
