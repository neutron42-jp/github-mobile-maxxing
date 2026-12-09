package dev.maxxing.github.network

import dev.maxxing.github.auth.TranslationBackend
import dev.maxxing.github.auth.TranslationPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalTranslationServiceTest {

    private fun createClient(engine: MockEngine): HttpClient = HttpClient(engine) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true })
        }
    }

    @Test
    fun buildPlamo3PromptFormatsExpectedPfml3Tags() {
        val prompt = LocalTranslationService.buildPlamo3Prompt("Hello world", "ja")
        assertEquals(
            "<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>Hello world<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>ja<|plamo:msg|>",
            prompt
        )
    }

    @Test
    fun splitMarkdownSegmentsPreservesFencedCodeBlocks() {
        val md = """
            # Title

            Hello world.

            ```kotlin
            fun main() = println("keep me")
            ```

            Closing paragraph.
        """.trimIndent()

        val segments = LocalTranslationService.splitMarkdownSegments(md)
        assertEquals(3, segments.size)
        assertTrue(segments[0] is LocalTranslationService.MarkdownSegment.Prose)
        assertTrue(segments[1] is LocalTranslationService.MarkdownSegment.Verbatim)
        assertTrue((segments[1] as LocalTranslationService.MarkdownSegment.Verbatim).text.contains("println(\"keep me\")"))
        assertTrue(segments[2] is LocalTranslationService.MarkdownSegment.Prose)
    }

    @Test
    fun translateMarkdownViaOllamaPreservesCodeAndCachesResult() = runTest {
        var requestCount = 0
        val capturedPrompts = mutableListOf<String>()
        val engine = MockEngine { request ->
            requestCount++
            assertEquals("http://127.0.0.1:11434/api/generate", request.url.toString())
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            assertEquals("plamo-3-translate", body["model"]?.jsonPrimitive?.content)
            assertEquals(true, body["raw"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, body["stream"]?.jsonPrimitive?.booleanOrNull)
            val prompt = body["prompt"]?.jsonPrimitive?.content.orEmpty()
            capturedPrompts += prompt
            val translated = when {
                prompt.contains("Hello world\nThe end") -> "こんにちは世界\n終わり"
                prompt.contains("Hello world") -> "こんにちは世界"
                else -> "終わり"
            }
            respond(
                content = """{"response":${Json.encodeToString(translated)}}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val service = LocalTranslationService(createClient(engine))
        val prefs = TranslationPreferences(
            enabled = true,
            backend = TranslationBackend.OLLAMA,
            baseUrl = "http://127.0.0.1:11434/",
            modelName = "plamo-3-translate",
            targetLanguage = "ja"
        )
        val input = "Hello world\n```kotlin\nval x = 1\n```\nThe end"

        val first = service.translateMarkdown(input, prefs).getOrThrow()
        assertEquals("こんにちは世界\n```kotlin\nval x = 1\n```\n終わり", first)
        assertEquals(1, requestCount)
        assertTrue(capturedPrompts.none { it.contains("val x = 1") })

        // Second call hits cache without extra HTTP requests
        val second = service.translateMarkdown(input, prefs).getOrThrow()
        assertEquals(first, second)
        assertEquals(1, requestCount)
    }

    @Test
    fun translateMarkdownViaLlamaCppCallsCompletionsEndpoint() = runTest {
        val engine = MockEngine { request ->
            assertEquals("http://127.0.0.1:8080/v1/completions", request.url.toString())
            respond(
                content = """{"choices":[{"text":"テスト結果"}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val service = LocalTranslationService(createClient(engine))
        val prefs = TranslationPreferences(
            enabled = true,
            backend = TranslationBackend.LLAMA_CPP,
            baseUrl = "http://127.0.0.1:8080",
            modelName = "plamo-3-translate",
            targetLanguage = "ja"
        )

        val result = service.translateMarkdown("Test output", prefs).getOrThrow()
        assertEquals("テスト結果", result)
    }

    @Test
    fun checkConnectionValidatesSchemeAndReportsModels() = runTest {
        val engine = MockEngine { request ->
            assertEquals("http://127.0.0.1:11434/api/tags", request.url.toString())
            respond(
                content = """{"models":[{"name":"plamo-3-translate:latest"}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val service = LocalTranslationService(createClient(engine))

        val bad = service.checkConnection(TranslationPreferences(backend = TranslationBackend.OLLAMA, baseUrl = "ftp://example.com"))
        assertFalse(bad.reachable)

        val ok = service.checkConnection(TranslationPreferences(backend = TranslationBackend.OLLAMA, baseUrl = "http://127.0.0.1:11434"))
        assertTrue(ok.reachable)
        assertEquals(listOf("plamo-3-translate:latest"), ok.availableModels)
    }

    @Test
    fun cleanPlamo3OutputTrimsStopTokens() {
        assertEquals(
            "こんにちは世界",
            OnDevicePlamoEngine.cleanPlamo3Output("  こんにちは世界<|plamo:tag|>extra")
        )
    }

    @Test
    fun googleTranslatePreservesUrlsAndTranslatesCodeComments() = runTest {
        val engine = MockEngine { request ->
            val q = (request.body as? FormDataContent)?.formData?.get("q").orEmpty()
            val translated = q.split('\n').joinToString("\n") { line ->
                when {
                    line.contains("Initialize app") -> "アプリを初期化"
                    line.contains("See docs") -> "ドキュメントは XMD0X を参照"
                    else -> line
                }
            }
            respond(
                content = """[[[${Json.encodeToString(translated)},"orig",null,null,10]]]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val service = LocalTranslationService(createClient(engine))
        val prefs = TranslationPreferences(
            enabled = true,
            backend = TranslationBackend.GOOGLE_TRANSLATE,
            targetLanguage = "ja"
        )
        val input = "See docs at https://example.com/docs\n```kotlin\n// Initialize app\nval x = 1\n```"
        val out = service.translateMarkdown(input, prefs).getOrThrow()

        assertEquals(
            "ドキュメントは https://example.com/docs を参照\n```kotlin\n// アプリを初期化\nval x = 1\n```",
            out
        )
    }

    @Test
    fun preservesHeadingsListsTablesLinksBadgesHtmlAndEmphasis() = runTest {
        val engine = MockEngine { request ->
            val q = (request.body as? FormDataContent)?.formData?.get("q").orEmpty()
            val translated = q.split('\n').joinToString("\n") { line ->
                when (line) {
                    "Features" -> "機能"
                    "**Fast** and **simple** with XMD0X" -> "** 高速 ** で ** シンプル ** (XMD0X)"
                    "Built with **Kotlin Multiplatform (KMP)** and **Compose**" ->
                        "**Kotlin Multiplatform (KMP)**と**Compose**で構築"
                    "Read [MIT License](XMD0X) and XMD1X" -> "[MITライセンス] (XMD0X) と XMD1X を読む"
                    "Support dark mode" -> "ダークモードをサポート"
                    "Nested item" -> "ネストされた項目"
                    "Feature" -> "機能"
                    "Status" -> "状態"
                    "Translation" -> "翻訳"
                    "Ready" -> "準備完了"
                    "XMD0XClick hereXMD1X" -> "XMD0XここをクリックXMD1X"
                    else -> line
                }
            }
            respond(
                content = """[[[${Json.encodeToString(translated)},"orig",null,null,10]]]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val service = LocalTranslationService(createClient(engine))
        val prefs = TranslationPreferences(
            enabled = true,
            backend = TranslationBackend.GOOGLE_TRANSLATE,
            targetLanguage = "ja"
        )
        val input = """
            ## Features

            - **Fast** and **simple** with `Kotlin`
            - [x] Support dark mode
              - Nested item
            - Built with **Kotlin Multiplatform (KMP)** and **Compose**
            - Read [MIT License](LICENSE) and [`README.md`](docs/README.md)
            - [![Build](https://img.shields.io/a.svg)](https://example.com)

            > [!NOTE]
            > Keep alert markers intact.

            | Feature | Status |
            | --- | :---: |
            | Translation | Ready |

            <details>
            <summary>Click here</summary>
            </details>
        """.trimIndent()

        val out = service.translateMarkdown(input, prefs).getOrThrow()

        assertTrue(out.contains("## 機能"), "Heading prefix lost:\n$out")
        assertTrue(out.contains("- **高速** で **シンプル** (`Kotlin`)"), "Bold or inline code broken:\n$out")
        assertTrue(out.contains("- [x] ダークモードをサポート"), "Task list broken:\n$out")
        assertTrue(out.contains("  - ネストされた項目"), "Nested indentation lost:\n$out")
        assertTrue(
            out.contains("- **Kotlin Multiplatform (KMP)** と**Compose**で構築"),
            "CommonMark CJK bold flanking not fixed:\n$out"
        )
        assertTrue(
            out.contains("- [MITライセンス](LICENSE) と [`README.md`](docs/README.md) を読む"),
            "Links broken:\n$out"
        )
        assertTrue(
            out.contains("- [![Build](https://img.shields.io/a.svg)](https://example.com)"),
            "Badge broken:\n$out"
        )
        assertTrue(out.contains("> [!NOTE]"), "GitHub alert header broken:\n$out")
        assertTrue(out.contains("| 機能 | 状態 |\n| --- | :---: |\n| 翻訳 | 準備完了 |"), "Table broken:\n$out")
        assertTrue(out.contains("<details>\n<summary>ここをクリック</summary>\n</details>"), "HTML tags broken:\n$out")
    }

    @Test
    fun binaryFallbackRecoversWhenBackendMergesLines() = runTest {
        val engine = MockEngine { request ->
            val q = (request.body as? FormDataContent)?.formData?.get("q").orEmpty()
            // Simulate a translator that merges multi-line batches into a single line
            val translated = if ('\n' in q) {
                "merged-single-line"
            } else {
                "TR:$q"
            }
            respond(
                content = """[[[${Json.encodeToString(translated)},"orig",null,null,10]]]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val service = LocalTranslationService(createClient(engine))
        val prefs = TranslationPreferences(
            enabled = true,
            backend = TranslationBackend.GOOGLE_TRANSLATE,
            targetLanguage = "ja"
        )
        val input = "# Title\n\n- First\n- Second"
        val out = service.translateMarkdown(input, prefs).getOrThrow()

        assertEquals("# TR:Title\n\n- TR:First\n- TR:Second", out)
    }

    @Test
    fun restoresFullwidthBracketLinksAndMergesSoftWrappedParagraphs() = runTest {
        val capturedQueries = mutableListOf<String>()
        val engine = MockEngine { request ->
            val q = (request.body as? FormDataContent)?.formData?.get("q").orEmpty()
            capturedQueries += q
            val translated = q.split('\n').joinToString("\n") { line ->
                when {
                    line.contains("originates from [Google Japanese Input](XMD0X)") ->
                        "このプロジェクトは【Google日本語入力】（XMD0X）に由来します。"
                    line.contains("First line continues here.") ->
                        "1行目がここに続きます。"
                    else -> line
                }
            }
            respond(
                content = """[[[${Json.encodeToString(translated)},"orig",null,null,10]]]""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val service = LocalTranslationService(createClient(engine))
        val prefs = TranslationPreferences(
            enabled = true,
            backend = TranslationBackend.GOOGLE_TRANSLATE,
            targetLanguage = "ja"
        )
        val input = """
            This project
            originates from [Google Japanese Input](http://www.google.com/intl/ja/ime/).

            1. First line
               continues here.
        """.trimIndent()

        val out = service.translateMarkdown(input, prefs).getOrThrow()

        assertTrue(
            out.contains("[Google日本語入力](http://www.google.com/intl/ja/ime/)"),
            "Fullwidth brackets were not restored to ASCII Markdown link:\n$out"
        )
        assertTrue(
            out.contains("1. 1行目がここに続きます。"),
            "Soft-wrapped list item continuation was not merged:\n$out"
        )
        assertEquals(1, capturedQueries.size)
        assertEquals(2, capturedQueries[0].split('\n').size)
    }
}
