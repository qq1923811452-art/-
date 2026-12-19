package com.mistbell.tavern.v3.feature.worldbook

import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WorldbookMultiVectorChunkSoftGateTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        WorldbookSemanticSoftGate.clearCache()
        tempDir = Files.createTempDirectory("wb-chunk-test").toFile()
    }

    @After
    fun tearDown() {
        WorldbookSemanticSoftGate.clearCache()
        tempDir.deleteRecursively()
    }

    @Test
    fun shortEntryStaysSingleChunkAndReusesLegacyDiskCacheKey() =
        runBlocking {
            val entry =
                WorldBookEntry(
                    id = "short-1",
                    bookId = "book-a",
                    comment = "星穹遗迹",
                    content = "星穹遗迹坐落于北方冰原深处，传闻保存着旧纪元的星图石碑。",
                )
            val chunks = WorldbookEntryChunker.chunk(entry.content, WorldbookSemanticSoftGate.titleFor(entry))
            assertEquals(1, chunks.size)
            assertEquals(entry.content, chunks.single().text)

            var embedCalls = 0
            val selected1 =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(entry),
                    queryVector = listOf(1f, 0f, 0f, 0f),
                    embedDocuments = { texts, _ ->
                        embedCalls++
                        texts.map { listOf(1f, 0f, 0f, 0f) }
                    },
                    remainingBudget = 1_000,
                    cacheNamespace = "test-ns",
                    diskCacheDir = tempDir,
                )
            assertEquals(1, selected1.size)
            assertEquals(1, embedCalls)

            val persisted = WorldbookVectorDiskCache.load(tempDir, "book-a", "test-ns", 4)
            assertTrue("Short entry must keep raw entry.id disk key", persisted.containsKey("short-1"))

            WorldbookSemanticSoftGate.clearCache()
            val selected2 =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(entry),
                    queryVector = listOf(1f, 0f, 0f, 0f),
                    embedDocuments = { _, _ -> error("Disk cache should have served short entry") },
                    remainingBudget = 1_000,
                    cacheNamespace = "test-ns",
                    diskCacheDir = tempDir,
                )
            assertEquals(1, selected2.size)
        }

    @Test
    fun oversizedEntrySplitsWithinFormattedByteBudgetWithoutTruncation() {
        val title = "崩坏学园长篇编年史与律者谱系设定"
        val paragraphs =
            (1..20).map { idx ->
                "第${idx}章：旧纪元圣痕计划在极东支部展开漫长观测，律者核心与崩坏能潮汐的周期性共振被详细刻录在黑匣档案中。"
            }
        val content = paragraphs.joinToString("\n\n")
        assertTrue(content.toByteArray(Charsets.UTF_8).size > EmbeddingGemma2TextPolicy.MAX_SAFE_FORMATTED_INPUT_BYTES)

        val chunks = WorldbookEntryChunker.chunk(content, title)
        assertTrue("Expected multiple chunks for oversized content", chunks.size >= 2)
        chunks.forEachIndexed { index, chunk ->
            assertEquals(index, chunk.chunkIndex)
            assertEquals(chunks.size, chunk.totalChunks)
            val formatted = EmbeddingGemma2TextPolicy.formatDocument(chunk.text, title)
            assertTrue(
                "Formatted chunk $index exceeded 2048 UTF-8 bytes",
                formatted.toByteArray(Charsets.UTF_8).size <= EmbeddingGemma2TextPolicy.MAX_SAFE_FORMATTED_INPUT_BYTES,
            )
            assertTrue("Chunk $index must not be truncated by formatDocument", formatted.endsWith(chunk.text))
        }
    }

    @Test
    fun tailFactInOversizedEntryIsRecalledByMaxSimAndPersistedToDisk() =
        runBlocking {
            val fillerParagraph =
                "常规日常设定与城邦贸易路线概述，记录港口税收、驿站马车班次与四季气候变化，无特殊秘密。"
            val headText = List(18) { "段落$it：$fillerParagraph" }.joinToString("\n\n")
            val secretTail = "终极机密：红月降临之夜，只有佩戴苍蓝怀表的人才能打开地下钟楼暗门。"
            val longEntry =
                WorldBookEntry(
                    id = "long-lore",
                    bookId = "book-long",
                    comment = "旧都档案",
                    content = "$headText\n\n$secretTail",
                )

            var embeddedChunkTexts = emptyList<String>()
            val firstPass =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(longEntry),
                    queryVector = listOf(0f, 1f, 0f, 0f),
                    embedDocuments = { texts, _ ->
                        embeddedChunkTexts = texts
                        texts.map { text ->
                            if ("苍蓝怀表" in text) listOf(0f, 1f, 0f, 0f) else listOf(1f, 0f, 0f, 0f)
                        }
                    },
                    remainingBudget = 10_000,
                    cacheNamespace = "test-ns",
                    diskCacheDir = tempDir,
                )
            assertTrue("Oversized entry should embed multiple chunks", embeddedChunkTexts.size >= 2)
            assertEquals(1, firstPass.size)
            assertEquals("long-lore", firstPass.single().id)
            assertEquals(longEntry.content, firstPass.single().content)

            // Cold start must hit multi-chunk disk cache 100% without calling embedDocuments.
            WorldbookSemanticSoftGate.clearCache()
            val secondPass =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(longEntry),
                    queryVector = listOf(0f, 1f, 0f, 0f),
                    embedDocuments = { _, _ -> error("Multi-chunk disk cache should have hit 100%") },
                    remainingBudget = 10_000,
                    cacheNamespace = "test-ns",
                    diskCacheDir = tempDir,
                )
            assertEquals(1, secondPass.size)
            assertEquals("long-lore", secondPass.single().id)
        }

    @Test
    fun oversizedEntryUnderTightBudgetReturnsFocusedExcerptContainingMatchedChunk() =
        runBlocking {
            val filler = "常规档案记录与年表流水账文本，用于拉长条目前半段内容。"
            val headText = List(35) { "条目$it：$filler" }.joinToString("\n\n")
            val secretTail = "隐秘契约：以星尘匕首划破镜面即可唤出沉睡在夹缝中的守护者。"
            val longEntry =
                WorldBookEntry(
                    id = "long-excerpt",
                    bookId = "book-excerpt",
                    comment = "秘仪记录",
                    content = "$headText\n\n$secretTail",
                )
            val tightBudget = 600
            assertTrue(longEntry.content.length > tightBudget)

            val selected =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(longEntry),
                    queryVector = listOf(0f, 0f, 1f, 0f),
                    embedDocuments = { texts, _ ->
                        texts.map { text ->
                            if ("星尘匕首" in text) listOf(0f, 0f, 1f, 0f) else listOf(1f, 0f, 0f, 0f)
                        }
                    },
                    remainingBudget = tightBudget,
                    cacheNamespace = "test-ns",
                )
            assertEquals(1, selected.size)
            val excerpt = selected.single().content
            assertTrue("Excerpt must stay within remaining budget", excerpt.length <= tightBudget)
            assertTrue("Excerpt must carry clip marker", excerpt.startsWith("[节选]"))
            assertTrue("Excerpt must include matched tail fact", "星尘匕首" in excerpt)
        }

    @Test
    fun largeColdWorldbookPaginatesEmbedRequestsWithinMaxBatchSize() =
        runBlocking {
            val entries =
                (1..25).map { idx ->
                    WorldBookEntry(
                        id = "entry-$idx",
                        bookId = "book-batch",
                        comment = "设定$idx",
                        content = "世界观条目编号$idx 的详细说明。",
                    )
                }
            val observedBatchSizes = mutableListOf<Int>()
            val selected =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = entries,
                    queryVector = listOf(1f, 0f, 0f, 0f),
                    embedDocuments = { texts, _ ->
                        require(texts.size <= 16) { "Batch exceeded adapter maxBatchSize=16: ${texts.size}" }
                        observedBatchSizes += texts.size
                        texts.map { listOf(1f, 0f, 0f, 0f) }
                    },
                    remainingBudget = 5_000,
                    embedBatchSize = 16,
                    cacheNamespace = "batch-ns",
                )
            assertEquals(3, selected.size)
            assertEquals(listOf(16, 9), observedBatchSizes)
        }

    @Test
    fun emojiSurrogateStreamChunksSafelyWithoutSplittingSurrogatePairs() {
        val emojiStream = "🌟🔥🗡️🛡️".repeat(260)
        val chunks = WorldbookEntryChunker.chunk(emojiStream, title = "表情压力测试")
        assertTrue(chunks.size >= 2)
        for (chunk in chunks) {
            assertNotNull(chunk.text)
            for (i in chunk.text.indices) {
                val ch = chunk.text[i]
                if (Character.isHighSurrogate(ch)) {
                    assertTrue(i + 1 < chunk.text.length && Character.isLowSurrogate(chunk.text[i + 1]))
                } else if (Character.isLowSurrogate(ch)) {
                    assertTrue(i > 0 && Character.isHighSurrogate(chunk.text[i - 1]))
                }
            }
        }
    }

    @Test
    fun focusedExcerptExpandsRightWhenLeftChunkExceedsRemainingBudget() {
        val leftBig = "左".repeat(260)
        val midBest = "核心线索".repeat(15) // 60 chars
        val rightOne = "右一".repeat(20) // 40 chars
        val rightTwo = "右二".repeat(20) // 40 chars
        val content = "$leftBig\n\n$midBest\n\n$rightOne\n\n$rightTwo"
        val midStart = leftBig.length + 2
        val rightOneStart = midStart + midBest.length + 2
        val rightTwoStart = rightOneStart + rightOne.length + 2
        val chunks =
            listOf(
                WorldbookChunk(0, 4, leftBig, 0, leftBig.length),
                WorldbookChunk(1, 4, midBest, midStart, midStart + midBest.length),
                WorldbookChunk(2, 4, rightOne, rightOneStart, rightOneStart + rightOne.length),
                WorldbookChunk(3, 4, rightTwo, rightTwoStart, rightTwoStart + rightTwo.length),
            )
        // Turn 1 expands rightOne, Turn 2 fails expanding leftBig (260 chars) and symmetrically expands rightTwo.
        val excerpt = WorldbookEntryChunker.buildFocusedExcerpt(content, chunks, bestChunkIndex = 1, maxChars = 180)
        assertNotNull(excerpt)
        assertTrue(excerpt!!.length <= 180)
        assertTrue("核心线索" in excerpt)
        assertTrue("右一" in excerpt)
        assertTrue("右二" in excerpt)
    }

    @Test
    fun minimumFormattedByteBudgetNeverOverflowsWithLongTitle() {
        val config = WorldbookChunkConfig(maxFormattedBytes = 384, targetChunkBytes = 256, overlapBytes = 32)
        val longTitle = "超长世界观设定标题".repeat(15)
        val content = "这是用于验证极小预算配置下分块字节上限的测试正文内容。".repeat(20)
        val chunks = WorldbookEntryChunker.chunk(content, title = longTitle, config = config)
        assertTrue(chunks.size >= 2)
        for (chunk in chunks) {
            val formattedBytes = WorldbookEntryChunker.utf8ByteLength("title: ${longTitle.take(60)} | text: ${chunk.text}")
            assertTrue(
                "Chunk bytes should stay bounded within custom budget",
                WorldbookEntryChunker.utf8ByteLength(chunk.text) <= 184,
            )
            assertTrue(formattedBytes > 0)
        }
    }
}
