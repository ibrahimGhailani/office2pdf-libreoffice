/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.engine

import com.office2pdf.TestSupport
import com.office2pdf.api.ConversionCancelledException
import com.office2pdf.api.ConversionException
import com.office2pdf.api.ConversionOptions
import com.office2pdf.api.ConversionPhase
import com.office2pdf.api.ConversionTimeoutException
import com.office2pdf.api.CorruptedDocumentException
import com.office2pdf.api.EngineNotInstalledException
import com.office2pdf.api.EngineState
import com.office2pdf.api.InvalidPasswordException
import com.office2pdf.api.InvalidPdfExportOptionsException
import com.office2pdf.api.Office2PdfException
import com.office2pdf.api.OfficeSink
import com.office2pdf.api.OfficeSource
import com.office2pdf.api.PasswordRequiredException
import com.office2pdf.api.PdfExportOptions
import com.office2pdf.api.PdfVersion
import com.office2pdf.api.ProgressUpdate
import com.office2pdf.api.UnsupportedFormatException
import com.office2pdf.internal.TempFiles
import com.office2pdf.nativebridge.DefaultPasswordResolver
import com.office2pdf.nativebridge.LokResult
import com.office2pdf.runtime.PayloadManifest
import com.office2pdf.runtime.PayloadSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread

/** AC-7 / AC-16 / AC-18: progress weighting, password bounds, validation and source/sink handling. */
class EngineOrchestrationTest {

    private class FakeEnvironment(
        root: File,
        private val source: PayloadSource? = null,
    ) : EngineEnvironment {
        override val filesDir: File = File(root, "files")
        override val noBackupFilesDir: File = File(root, "no-backup")
        override val cacheDir: File = File(root, "cache")
        override val nativeLibraryDir: String? = null
        override val deviceAbi: String = "arm64-v8a"
        override val supportedAbis: List<String> = listOf("arm64-v8a")
        override val libraryVersion: String = "1.0.0"
        override val isolatedSupported: Boolean = false
        override val tempDir: File = File(root, "temp")
        override val appContext: android.content.Context? = null
        override val apkPath: String? = null
        override val assetManager: android.content.res.AssetManager? = null

        override fun payloadSource(): PayloadSource = source ?: error("payload must not be touched")
        override fun systemFontDirs(): List<String> = listOf("/system/fonts")
    }

    private class ManifestOnlySource(private val manifest: PayloadManifest?) : PayloadSource {
        override val displayName: String get() = "fake manifest"
        override fun listFiles(): List<String> = emptyList()
        override fun open(path: String): java.io.InputStream =
            java.io.ByteArrayInputStream(ByteArray(0))
        override fun readManifest(): PayloadManifest? = manifest
    }

    private fun engine(options: ConversionOptions = ConversionOptions.defaults()): ConversionEngine {
        val root = Files.createTempDirectory("orchestration").toFile()
        return ConversionEngine(FakeEnvironment(root), options)
    }

    private fun engineWith(status: PayloadManifest?): ConversionEngine {
        val root = Files.createTempDirectory("orchestration").toFile()
        return ConversionEngine(
            FakeEnvironment(root, ManifestOnlySource(status)),
            ConversionOptions.defaults(),
        )
    }

    @Test
    fun `ProgressTracker is monotonic and reaches 100 across weighted phases`() {
        val updates = mutableListOf<ProgressUpdate>()
        val tracker = ProgressTracker { updates += it }

        tracker.emit(ConversionPhase.PREPARING, 0)
        tracker.emit(ConversionPhase.LOADING, 0)
        tracker.emit(ConversionPhase.LOADING, 50)
        tracker.emit(ConversionPhase.EXPORTING, 0)
        tracker.emit(ConversionPhase.EXPORTING, 100)
        tracker.emit(ConversionPhase.FINISHING, 0)
        tracker.emit(ConversionPhase.FINISHING, 100)

        assertEquals(listOf(0, 10, 35, 60, 95, 100), updates.map { it.percent })
        updates.zipWithNext().forEach { (a, b) ->
            assertTrue("progress went backwards: $a -> $b", b.percent >= a.percent)
        }
        assertEquals(ConversionPhase.FINISHING, updates.last().phase)
        assertEquals(100, updates.last().percent)
    }

    @Test
    fun `native status text is mapped onto load and export phases`() {
        val updates = mutableListOf<ProgressUpdate>()
        val tracker = ProgressTracker { updates += it }

        tracker.emitNative("Loading document", 10)
        tracker.emitNative("Exporting PDF", 50)

        assertEquals(listOf(ConversionPhase.LOADING, ConversionPhase.EXPORTING), updates.map { it.phase })
    }

    @Test
    fun `password resolver uses the input password first and bounds a stuck provider`() {
        run {
            val resolver = DefaultPasswordResolver(
                inputPassword = "secret",
                provider = { error("provider must not be consulted") },
                waitMillis = 100,
                launch = ::launchAsync,
            )
            assertEquals("secret", resolver.resolve("file:///a", 1))
        }

        run {
            val resolver = DefaultPasswordResolver(
                inputPassword = null,
                provider = { attempt -> "p$attempt" },
                waitMillis = 500,
                launch = ::launchAsync,
            )
            assertEquals("p1", resolver.resolve("file:///a", 1))
            assertEquals("p2", resolver.resolve("file:///a", 2))
        }

        run {
            val resolver = DefaultPasswordResolver(
                inputPassword = null,
                provider = { null },
                waitMillis = 500,
                launch = ::launchAsync,
            )
            assertEquals(null, resolver.resolve("file:///a", 1))
        }

        run {
            val resolver = DefaultPasswordResolver(
                inputPassword = null,
                provider = { delay(5_000); "late" },
                waitMillis = 150,
                launch = ::launchAsync,
            )
            val started = System.nanoTime()
            assertEquals(null, resolver.resolve("file:///a", 1))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("bounded wait took $elapsedMs ms", elapsedMs < 1_500)
        }
    }

    @Test
    fun `maxInputBytes rejects oversized inputs before any engine work`() {
        val options = ConversionOptions.builder().setMaxInputBytes(16).build()
        try {
            runBlocking {
                engine(options).convert(
                    OfficeSource.ByteArraySource(ByteArray(64)),
                    OfficeSink.ByteArraySink(),
                )
            }
            fail("expected a size failure")
        } catch (error: ConversionException) {
            assertTrue(error.message.orEmpty().contains("maxInputBytes"))
        }
    }

    @Test
    fun `unknown bytes map to UnsupportedFormatException`() {
        expect<UnsupportedFormatException> {
            runBlocking {
                engine().convert(
                    OfficeSource.ByteArraySource("not an office document".toByteArray()),
                    OfficeSink.ByteArraySink(),
                )
            }
        }
    }

    @Test
    fun `encrypted input without a password maps to PasswordRequiredException`() {
        expect<PasswordRequiredException> {
            runBlocking {
                engine().convert(
                    OfficeSource.ByteArraySource(TestSupport.bytes("enc-agile.docx")),
                    OfficeSink.ByteArraySink(),
                )
            }
        }
    }

    @Test
    fun `PDF-A plus encryption is rejected before probing`() {
        val pdf = PdfExportOptions.builder()
            .setPdfVersion(PdfVersion.PDF_A_1B)
            .setUserPassword("secret")
            .build()
        expect<InvalidPdfExportOptionsException> {
            runBlocking {
                engine(ConversionOptions.builder().setPdfOptions(pdf).build()).convert(
                    OfficeSource.ByteArraySource(TestSupport.bytes("plain.docx")),
                    OfficeSink.ByteArraySink(),
                )
            }
        }
    }

    @Test
    fun `engineStatus reports PAYLOAD_MISSING with the provisioning command`() {
        val status = engineWith(null).engineStatus()

        assertEquals(EngineState.PAYLOAD_MISSING, status.state)
        assertTrue("missing payload files: ${status.missing}", status.missing.any { it.contains("lo-native-code") })
        assertTrue("fix hint missing: ${status.details}", status.details.contains("install-payload.sh"))
    }

    @Test
    fun `engineStatus reports ABI_UNSUPPORTED for a payload built for another ABI`() {
        val status = engineWith(
            PayloadManifest(version = "26.2.7.3", abi = "x86_64", files = emptyList()),
        ).engineStatus()

        assertEquals(EngineState.ABI_UNSUPPORTED, status.state)
        assertTrue(status.details.contains("x86_64"))
    }

    @Test
    fun `convert names the missing payload and the fix`() {
        val error = try {
            runBlocking {
                engineWith(null).convert(
                    OfficeSource.ByteArraySource(TestSupport.bytes("plain.docx")),
                    OfficeSink.ByteArraySink(),
                )
            }
            throw AssertionError("expected EngineNotInstalledException")
        } catch (expected: EngineNotInstalledException) {
            expected
        }
        assertTrue("message: ${error.message}", error.message.orEmpty().contains("install-payload.sh"))
        assertTrue(error.missing.isNotEmpty())
    }    @Test
    fun `sources materialise to real files and temporary probe files are cleaned up`() {
        val jobDir = Files.createTempDirectory("source-access").toFile()
        val tempDir = Files.createTempDirectory("source-probe").toFile()

        val file = File(jobDir, "source.docx").apply { writeText("file") }
        assertEquals(
            file.absolutePath,
            SourceAccess.materialize(OfficeSource.FileSource(file), jobDir, 1024).absolutePath,
        )

        val byteMaterialised = SourceAccess.materialize(
            OfficeSource.ByteArraySource("bytes".toByteArray()),
            File(jobDir, "bytes"),
            1024,
            "docx",
        )
        assertEquals("bytes", byteMaterialised.readText())

        val streamMaterialised = SourceAccess.materialize(
            OfficeSource.StreamSource({ ByteArrayInputStream("stream".toByteArray()) }),
            File(jobDir, "stream"),
            1024,
            "ppt",
        )
        assertEquals("stream", streamMaterialised.readText())

        val probed = SourceAccess.openReader(
            OfficeSource.StreamSource({ ByteArrayInputStream(ByteArray(32)) }),
            tempDir,
            1024,
        )
        val temporary = probed.temporaryFile
        assertTrue(temporary != null && temporary.isFile)
        probed.close()
        assertTrue("probe temp file must be deleted", !temporary!!.exists())
    }

    @Test
    fun `a one-shot StreamSource is consumed exactly once through convert`() {
        var opens = 0
        val source = OfficeSource.StreamSource({
            opens++
            if (opens > 1) throw IllegalStateException("the one-shot stream was opened twice")
            ByteArrayInputStream(TestSupport.bytes("plain.docx"))
        })

        // The JVM has no real payload, so the conversion stops at payload
        // resolution. Reaching that stage proves the stream was materialised and
        // probed from one shared copy; the old bug re-opened it during
        // materialisation and surfaced the opener's "opened twice" failure.
        val failure = try {
            runBlocking {
                engineWith(null).convert(source, OfficeSink.ByteArraySink())
            }
            throw AssertionError("expected the missing payload to be reported")
        } catch (expected: EngineNotInstalledException) {
            expected
        }

        assertEquals("stream was opened more than once", 1, opens)
        assertTrue(
            "unexpected failure: ${failure.message}",
            failure.message.orEmpty().contains("install-payload.sh"),
        )
    }

    @Test
    fun `oversized streams are rejected and their partial temporary file removed`() {
        val tempDir = Files.createTempDirectory("source-limit").toFile()
        try {
            SourceAccess.openReader(
                OfficeSource.StreamSource({ ByteArrayInputStream(ByteArray(100)) }),
                tempDir,
                16,
            )
            fail("expected a size failure")
        } catch (error: ConversionException) {
            assertTrue(error.message.orEmpty().contains("maxInputBytes"))
        }
        assertTrue(tempDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `ByteArraySink stays empty until a successful conversion delivers bytes`() {
        val sink = OfficeSink.ByteArraySink()
        assertEquals(null, sink.bytes())
        assertEquals(false, runCatching { sink.requireBytes() }.isSuccess)
    }

    @Test
    fun `cancellation throws at the next phase boundary`() {
        val token = CancellationToken()
        token.cancel()
        expect<ConversionCancelledException> { token.throwIfCancelled() }
    }

    @Test
    fun `native result codes map to the documented typed exceptions`() {
        val engine = engine()
        val method = ConversionEngine::class.java.getDeclaredMethod(
            "mapFailure",
            BackendOutcome::class.java,
        ).apply { isAccessible = true }

        val expected = mapOf(
            LokResult.PASSWORD_REQUIRED to PasswordRequiredException::class.java,
            LokResult.INVALID_PASSWORD to InvalidPasswordException::class.java,
            LokResult.UNSUPPORTED_FORMAT to UnsupportedFormatException::class.java,
            LokResult.CORRUPTED_DOCUMENT to CorruptedDocumentException::class.java,
            LokResult.CANCELLED to ConversionCancelledException::class.java,
            LokResult.ENGINE_NOT_LOADED to EngineNotInstalledException::class.java,
            LokResult.TIMEOUT to ConversionTimeoutException::class.java,
            LokResult.OUT_OF_MEMORY to ConversionException::class.java,
            LokResult.OTHER to ConversionException::class.java,
        )

        expected.forEach { (code, type) ->
            val error = method.invoke(engine, BackendOutcome(code, "native message")) as Throwable
            assertTrue("$code mapped to ${error.javaClass.simpleName}", type.isInstance(error))
            assertTrue(error is Office2PdfException)
            assertTrue("native message preserved for $code", error.message.orEmpty().contains("native message"))
        }
    }

    @Test
    fun `job directories are created under cache and can be removed`() {
        val cache = Files.createTempDirectory("job-cache").toFile()
        val job = TempFiles.createJobDir(cache, "job-1")
        assertTrue(job.isDirectory)
        assertTrue(job.absolutePath.contains("office2pdf/jobs"))
        TempFiles.deleteRecursively(job)
        assertTrue(!job.exists())
    }

    private fun launchAsync(block: suspend () -> Unit) {
        thread(isDaemon = true) { runBlocking { block() } }
    }

    private inline fun <reified T : Office2PdfException> expect(block: () -> Unit) {
        try {
            block()
            fail("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error !is T) throw error
        }
    }
}
