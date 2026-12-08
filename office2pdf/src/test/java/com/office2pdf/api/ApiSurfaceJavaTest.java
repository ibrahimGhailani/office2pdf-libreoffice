/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import com.office2pdf.fixtures.MiniContainers;
import com.office2pdf.probe.EncryptionScheme;
import com.office2pdf.probe.EncryptionStatus;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Test;

/**
 * AC-21: the public surface must be usable from plain Java — builders, enums,
 * typed exceptions, blocking/async entry points and cancellation handles.
 *
 * <p>Context-backed calls are verified statically here (no Android framework on
 * the JVM) and exercised for real by the instrumented suite.
 */
public class ApiSurfaceJavaTest {

    @Test
    public void buildersAreJavaFriendly() {
        ConversionOptions options = ConversionOptions.builder()
                .setInputPassword("secret")
                .setExecutionMode(ExecutionMode.ISOLATED)
                .setConversionTimeoutMs(30_000L)
                .setPasswordWaitMs(5_000)
                .setMaxPasswordAttempts(2)
                .setPdfOptions(PdfExportOptions.builder()
                        .setUserPassword("reader")
                        .setOwnerPassword("owner")
                        .setPermissions(PdfPermissions.READ_ONLY)
                        .setPdfVersion(PdfVersion.PDF_1_6)
                        .setPageRange("1-2")
                        .setJpegQuality(75)
                        .setMaxImageResolutionDpi(200)
                        .setTaggedPdf(true)
                        .setExportBookmarks(false)
                        .setExportFormFields(false)
                        .setIsAddStream(true)
                        .build())
                .addExtraFontDir(new File("/tmp/fonts"))
                .setRuntimeDir(new File("/tmp/payload"))
                .setLocale("en-GB")
                .setMaxInputBytes(1024L)
                .setKeepTemporaryFiles(true)
                .build();

        assertEquals("secret", options.getInputPassword());
        assertEquals(ExecutionMode.ISOLATED, options.getExecutionMode());
        assertEquals(30_000L, options.getConversionTimeoutMs());
        assertEquals(2, options.getMaxPasswordAttempts());
        assertEquals("reader", options.getPdf().getUserPassword());
        assertEquals(PdfVersion.PDF_1_6, options.getPdf().getPdfVersion());
        assertEquals(PdfPrintPermission.HIGH, PdfPermissions.ALL_ALLOWED.getPrint());
        assertEquals(1, options.getExtraFontDirs().size());
        assertEquals("en-GB", options.getLocale());
        assertEquals(true, options.getPdf().getEncryptsOutput());
    }

    @Test
    public void detectAndIsEncryptedWorkFromJava() throws Exception {
        assertEquals(OfficeFormat.DOCX, Office2Pdf.detect(docxBytes()));

        Map<String, byte[]> mini = MiniContainers.INSTANCE.all();
        byte[] encryptedWrapper = mini.get("mini/encrypted-ooxml-wrapper.docx");
        assertNotNull(encryptedWrapper);
        assertEquals(OfficeFormat.ENCRYPTED_OOXML, Office2Pdf.detect(encryptedWrapper));

        EncryptionStatus status = Office2Pdf.isEncrypted(encryptedWrapper);
        assertTrue(status.isEncrypted());
        assertEquals(EncryptionScheme.AGILE,
                ((EncryptionStatus.Required) status).getScheme());

        assertEquals(OfficeFormat.UNKNOWN,
                Office2Pdf.detect("garbage".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    public void asyncConversionReportsFailuresThroughTheTypedCallback() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Office2PdfException> failure = new AtomicReference<>();
        AtomicReference<ConversionResult> success = new AtomicReference<>();

        // No real Android runtime on the JVM: a bare mockable Application exposes no
        // cacheDir/AssetManager, so this conversion fails while building its Android
        // environment. The contract under test is that async failures still arrive as
        // a typed Office2PdfException (the catch-all is ConversionException, wrapping
        // the underlying cause). The specific engine error types are covered by
        // EngineOrchestrationTest/PasswordFlowTest, not here.
        Context context = new android.app.Application();
        Cancellable handle = Office2Pdf.convertAsync(
                context,
                new OfficeSource.ByteArraySource(docxBytes()),
                new OfficeSink.ByteArraySink(),
                new ConversionCallback() {
                    @Override
                    public void onSuccess(ConversionResult result) {
                        success.set(result);
                        done.countDown();
                    }

                    @Override
                    public void onError(Office2PdfException error) {
                        failure.set(error);
                        done.countDown();
                    }

                    @Override
                    public void onProgress(ProgressUpdate update) {
                        // Optional hook; the async plumbing forwards progress here.
                    }
                });

        assertNotNull(handle);
        assertTrue("callback was never invoked", done.await(10, TimeUnit.SECONDS));
        assertNotNull("expected an Office2PdfException", failure.get());
        assertTrue(failure.get() instanceof Office2PdfException);
        assertNotNull("the catch-all must keep the underlying cause", failure.get().getCause());
        assertTrue("unexpected failure: " + failure.get().getMessage(),
                failure.get().getMessage().contains("Unexpected failure"));
        handle.cancel(); // must be safe after completion
    }

    @Test
    public void typedExceptionsAreCatchableFromJava() {
        try {
            throw new InvalidPasswordException("nope", 3, null);
        } catch (InvalidPasswordException expected) {
            assertEquals(3, expected.getMaxAttempts());
        }

        try {
            throw new PasswordRequiredException();
        } catch (Office2PdfException expected) {
            assertTrue(expected instanceof PasswordRequiredException);
        }
    }

    /* --- compile-time surface checks (never invoked on the JVM: no Context) --- */

    @SuppressWarnings("unused")
    private static ConversionResult blockingOverloads(
            Context context, OfficeSource source, OfficeSink sink, ConversionOptions options) {
        ConversionResult first = Office2Pdf.convertBlocking(context, source, sink);
        return Office2Pdf.convertBlocking(context, source, sink, options, update -> { });
    }

    @SuppressWarnings("unused")
    private static Cancellable asyncOverloads(
            Context context, OfficeSource source, OfficeSink sink, ConversionOptions options,
            ConversionCallback callback) {
        Cancellable first = Office2Pdf.convertAsync(context, source, sink, callback);
        return Office2Pdf.convertAsync(context, source, sink, options, callback);
    }

    @SuppressWarnings("unused")
    private static EngineStatus diagnostics(Context context) {
        return Office2Pdf.engineStatus(context);
    }

    private static byte[] docxBytes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write("<w:document/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }
}
