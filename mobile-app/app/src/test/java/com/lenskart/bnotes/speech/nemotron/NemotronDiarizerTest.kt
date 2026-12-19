package com.lenskart.bnotes.speech.nemotron

import com.lenskart.bnotes.speech.DiarizationSpan
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Host scheduling and state tests. No LiteRT native code, model downloads, or audio fixtures. */
class NemotronDiarizerTest {
    @get:Rule val temp = TemporaryFolder()
    private val models get() = temp.root

    @Before fun sparseModelPack() {
        val dir = temp.newFolder("diarization-nemotron")
        fun sparse(name: String, bytes: Long) {
            RandomAccessFile(File(dir, name), "rw").use { it.setLength(bytes) }
        }
        sparse(LiteRtEngine.FRONTEND, 2_098_556)
        sparse(LiteRtEngine.ENCODER, 198_693_728)
        sparse(LiteRtEngine.FILE_ENCODER, 198_694_768)
        sparse("frontend_mel128_257.bin", 131_584)
        sparse("hann400.bin", 1_600)
        sparse("silence_embeds.bin", 2_048)
    }

    // Mark each 80 ms row with its chronological index so a skipped, repeated or
    // misplaced FIFO row is observable even when speaker activity stays constant.
    private class Graphs(private val file: Boolean = false) : Engine {
        val packedRows = mutableListOf<List<Int>>()
        val masks = mutableListOf<FloatArray>()
        var blocks = 0
        var closes = 0

        override fun frontend(mel: FloatArray): FloatArray {
            val first = blocks++ * if (file) 13 else 9
            return FloatArray(13 * 512).also { result ->
                for (row in 0 until 13) result[row * 512] = (first + row + 1).toFloat()
            }
        }

        override fun encoder(packed: FloatArray, bias: FloatArray): FloatArray {
            assertEquals(if (file) 684 else 541, bias.size)
            assertEquals(512 * bias.size, packed.size)
            packedRows += bias.indices.map { packed[it * 512].toInt() }
            masks += bias.copyOf()
            return FloatArray(bias.size * 8 * 8) { i ->
                when {
                    i % 8 == 0 -> 5f
                    i % 8 == 2 && i / 8 in 1..3 -> 4f
                    else -> -5f
                }
            }
        }

        override fun close() { closes++ }
    }

    @Test fun modelReadinessDoesNotRequireTheOtherEncoder() {
        assertTrue(NemotronDiarizer.isAvailable(models))
        assertTrue(NemotronDiarizer.isFileModeAvailable(models))
        File(models, "diarization-nemotron/${LiteRtEngine.ENCODER}").writeBytes(byteArrayOf(0))
        assertFalse(NemotronDiarizer.isAvailable(models))
        assertTrue(NemotronDiarizer.isFileModeAvailable(models))
        File(models, "diarization-nemotron/hann400.bin").delete()
        assertFalse(NemotronDiarizer.isFileModeAvailable(models))
    }

    @Test fun liveLookaheadHasNoDuplicateOrMissingFramesAndPreservesOverlap() {
        val graph = Graphs()
        val d = NemotronDiarizer(models) { graph }
        assertTrue(d.push(FloatArray(16_679)).isEmpty())
        assertEquals(
            listOf(DiarizationSpan(0.0, 0.72, 0), DiarizationSpan(0.01, 0.04, 2)),
            d.push(FloatArray(1))
        )
        assertTrue(d.push(FloatArray(11_623)).isEmpty())
        assertEquals(listOf(DiarizationSpan(0.72, 1.44, 0)), d.push(FloatArray(1)))
        assertEquals((1..22).toList(), graph.packedRows[1].take(22))
        assertEquals(-30000f, graph.masks[1][22], 0f)
        assertEquals(listOf(DiarizationSpan(1.44, 1.76, 0)), d.finish())
        assertTrue(d.finish().isEmpty())
        assertThrows(IllegalStateException::class.java) { d.push(floatArrayOf(0f)) }
        d.reset()
        assertEquals(0.0, d.processedSeconds, 0.0)
        assertTrue(d.push(FloatArray(160)).isEmpty())
        assertEquals(listOf(DiarizationSpan(0.0, 0.01, 0)), d.finish())
        assertEquals(1, graph.masks.last().count { it == 0f })
        d.close()
        d.close()
        assertEquals(1, graph.closes)
    }

    @Test fun liveCompressionKeepsChronologicalFifoAfterCache() {
        val graph = Graphs()
        NemotronDiarizer(models) { graph }.use { d ->
            d.push(FloatArray(16_784 + 55 * 11_520))
            assertEquals(56, graph.packedRows.size)
            // 55 * 9 committed rows, two pops of 222. The remaining 51 rows precede 13 new rows.
            assertEquals((445..508).toList(), graph.packedRows.last().subList(264, 328))
            assertEquals(56 * 0.72, d.processedSeconds, 1e-9)
        }
    }

    @Test fun fileBatchesReuseFutureContextAndMaskOnlyTheFinalPaddedKey() {
        val graph = Graphs(file = true)
        NemotronDiarizer(models, fileMode = true) { graph }.use { d ->
            assertTrue(d.push(FloatArray(499_239)).isEmpty())
            val spans = d.push(FloatArray(1)) + d.push(FloatArray(960_000 - 499_240)) + d.finish()
            assertEquals(
                listOf(
                    DiarizationSpan(0.0, 27.2, 0), DiarizationSpan(0.01, 0.04, 2),
                    DiarizationSpan(27.2, 54.4, 0), DiarizationSpan(54.4, 60.0, 0)
                ), spans
            )
            assertEquals(3, graph.packedRows.size)
            assertEquals((301..720).toList(), graph.packedRows[1].drop(264))
            assertEquals((641..750).toList(), graph.packedRows[2].subList(264, 374))
            assertTrue(graph.masks[1].all { it == 0f })
            assertEquals(-16384f, graph.masks[2][374], 0f)
            assertEquals(-32768f, graph.masks[2][375], 0f)
            assertEquals(60.0, d.processedSeconds, 0.0)
            assertTrue(d.finish().isEmpty())
            d.reset()
            assertTrue(d.finish().isEmpty())
            assertEquals(3, graph.packedRows.size)
        }
    }

    @Test fun fileFlushHandlesPartialAndExactFrontendBlocks() {
        val graph = Graphs(file = true)
        NemotronDiarizer(models, fileMode = true) { graph }.use { d ->
            for (frames in listOf(1, 7, 8, 103, 104, 105)) {
                d.reset()
                d.push(FloatArray(frames * 160))
                val speech = d.finish().first()
                assertEquals(DiarizationSpan(0.0, frames / 100.0, 0), speech)
                val bias = graph.masks.last()
                assertEquals((frames + 7) / 8, bias.count { it == 0f })
                assertEquals(if (frames % 8 == 0) 1 else 0, bias.count { it == -16384f })
            }
        }
    }
}
