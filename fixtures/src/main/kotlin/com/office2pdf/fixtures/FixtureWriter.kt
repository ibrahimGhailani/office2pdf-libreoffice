/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.fixtures

import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.hslf.usermodel.HSLFSlideShow
import org.apache.poi.hwpf.HWPFDocument
import org.apache.poi.poifs.crypt.EncryptionInfo
import org.apache.poi.poifs.crypt.EncryptionMode
import org.apache.poi.poifs.crypt.Encryptor
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.xslf.usermodel.SlideLayout
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.Document
import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.util.Units
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

/**
 * Generates the document corpus used by the probe, engine and real-payload
 * tests.
 *
 * The documents are produced by Apache POI, i.e. by a completely independent
 * implementation, so they are a trustworthy oracle for our format/encryption
 * detection. Nothing is committed: [ExportTask] writes them into build dirs.
 *
 * Legacy `.doc` cannot be authored from scratch by POI, so a 19 KB Word 97
 * template generated once with macOS `textutil` ships in `resources/legacy`
 * (documented in `fixtures/README.md`) and is used as the base document.
 */
object FixtureWriter {

    const val PASSWORD = "secret"

    /** Writes every fixture into [outputDir] and returns `name -> file`. */
    fun writeAll(outputDir: File): Map<String, File> {
        outputDir.mkdirs()
        val written = LinkedHashMap<String, File>()

        fun emit(name: String, bytes: ByteArray): File {
            val file = File(outputDir, name)
            file.writeBytes(bytes)
            written[name] = file
            return file
        }

        val docx = docxBytes()
        val xlsx = xlsxBytes()
        val pptx = pptxBytes()
        val doc = docBytes()
        val xls = xlsBytes()
        val ppt = pptBytes()

        emit("plain.docx", docx)
        emit("plain.xlsx", xlsx)
        emit("plain.pptx", pptx)
        emit("plain.doc", doc)
        emit("plain.xls", xls)
        emit("plain.ppt", ppt)

        listOf("docx" to docx, "xlsx" to xlsx, "pptx" to pptx).forEach { (ext, bytes) ->
            emit("enc-agile.$ext", encryptOoxml(bytes, EncryptionMode.agile, PASSWORD))
            emit("enc-standard.$ext", encryptOoxml(bytes, EncryptionMode.standard, PASSWORD))
        }
        // POI's Biff8EncryptionKey writes BIFF8 CryptoAPI/Standard encryption, not
        // 40-bit RC4, and it has no writer for encrypted binary .doc/.ppt at all.
        emit("enc-cryptoapi.xls", encryptLegacyXls(PASSWORD))

        return written
    }

    /* --------------------------------------------------------------- OOXML */

    fun docxBytes(): ByteArray = XWPFDocument().use { document ->
        document.createParagraph().apply {
            alignment = ParagraphAlignment.LEFT
            createRun().apply {
                setText("office2pdf fidelity fixture")
                isBold = true
                fontSize = 22
            }
        }
        document.createParagraph().createRun().apply {
            setText(
                "This paragraph uses Calibri in Word, so the metric-compatible Carlito " +
                    "substitution must keep the line breaks identical.",
            )
            fontSize = 11
        }
        document.createParagraph().apply {
            createRun().apply {
                setText("Second heading")
                isBold = true
                fontSize = 16
            }
        }

        val table = document.createTable(3, 3)
        table.getRow(0).getCell(0).text = "Region"
        table.getRow(0).getCell(1).text = "Revenue"
        table.getRow(0).getCell(2).text = "Margin"
        for (row in 1..2) {
            table.getRow(row).getCell(0).text = if (row == 1) "EMEA" else "APAC"
            table.getRow(row).getCell(1).text = (row * 1_250_000).toString()
            table.getRow(row).getCell(2).text = "${row * 7}%"
        }

        document.createParagraph().createRun().addPicture(
            ByteArrayInputStream(logoPng()),
            Document.PICTURE_TYPE_PNG,
            "logo.png",
            Units.toEMU(120.0),
            Units.toEMU(60.0),
        )

        document.createParagraph().createRun().apply {
            setText("Footer paragraph — styles, spacing and RTL-safe text stay intact.")
            fontSize = 9
        }

        val out = ByteArrayOutputStream()
        document.write(out)
        out.toByteArray()
    }

    fun xlsxBytes(): ByteArray = XSSFWorkbook().use { workbook ->
        val summary = workbook.createSheet("Summary")
        val header = summary.createRow(0)
        listOf("Quarter", "Units", "Price", "Total").forEachIndexed { index, label ->
            header.createCell(index).apply {
                setCellValue(label)
                cellStyle = workbook.createCellStyle().apply {
                    fillForegroundColor = IndexedColors.DARK_TEAL.index
                    fillPattern = FillPatternType.SOLID_FOREGROUND
                    alignment = HorizontalAlignment.CENTER
                    setFont(workbook.createFont().apply {
                        bold = true
                        color = IndexedColors.WHITE.index
                    })
                    borderBottom = BorderStyle.THIN
                }
            }
        }
        for (row in 1..4) {
            val r = summary.createRow(row)
            r.createCell(0).setCellValue("Q$row")
            r.createCell(1).setCellValue((row * 1250).toDouble())
            r.createCell(2).setCellValue(19.99)
            r.createCell(3).setCellFormula("B${row + 1}*C${row + 1}")
        }
        val currency = workbook.createCellStyle().apply { dataFormat = workbook.createDataFormat().getFormat("#,##0.00") }
        for (row in 1..4) {
            summary.getRow(row).getCell(2).cellStyle = currency
            summary.getRow(row).getCell(3).cellStyle = currency
        }
        for (column in 0..3) summary.setColumnWidth(column, 14 * 256)

        val detail = workbook.createSheet("Detail")
        detail.createRow(0).createCell(0).setCellValue("Notes")
        detail.createRow(1).createCell(0).setCellValue(
            "Times New Roman text must be substituted with Liberation Serif.",
        )
        detail.createRow(2).createCell(0).setCellValue(3.14159)
        detail.createRow(2).createCell(1).setCellValue("π")

        ByteArrayOutputStream().also { workbook.write(it) }.toByteArray()
    }

    fun pptxBytes(): ByteArray = XMLSlideShow().use { slideshow ->
        val first = slideshow.createSlide(slideshow.slideMasters[0].getLayout(SlideLayout.TITLE_AND_CONTENT))
        first.getPlaceholder(0).text = "Office to PDF"
        first.getPlaceholder(1).text = "Exact fidelity, entirely on device"

        val second = slideshow.createSlide(slideshow.slideMasters[0].getLayout(SlideLayout.TITLE_AND_CONTENT))
        second.getPlaceholder(0).text = "Why LibreOfficeKit"
        second.getPlaceholder(1).text = "Same layout engine as desktop LibreOffice"

        ByteArrayOutputStream().also { slideshow.write(it) }.toByteArray()
    }

    /* -------------------------------------------------------------- legacy */

    fun docBytes(): ByteArray {
        val template = legacyTemplate("word97-template.doc")
        val output = ByteArrayOutputStream()
        HWPFDocument(template.inputStream()).use { document ->
            document.range.insertAfter(
                "Legacy Word fixture\r\nCourier New and Times New Roman metrics must survive.\r\n",
            )
            document.write(output)
        }
        return output.toByteArray()
    }

    fun xlsBytes(): ByteArray = HSSFWorkbook().use { workbook ->
        val sheet = workbook.createSheet("Legacy")
        val header = sheet.createRow(0)
        header.createCell(0).setCellValue("Item")
        header.createCell(1).setCellValue("Amount")
        for (row in 1..5) {
            val r = sheet.createRow(row)
            r.createCell(0).setCellValue("Line $row")
            r.createCell(1).setCellValue(row * 100.5)
        }
        ByteArrayOutputStream().also { workbook.write(it) }.toByteArray()
    }

    fun pptBytes(): ByteArray = HSLFSlideShow().use { slideshow ->
        val title = slideshow.createSlide()
        title.addTitle().text = "Legacy PowerPoint"
        val body = slideshow.createSlide()
        body.addTitle().text = "Binary .ppt"
        body.createTextBox().apply {
            anchor = java.awt.geom.Rectangle2D.Double(50.0, 120.0, 500.0, 200.0)
            text = "Converted by LibreOfficeKit's impress_pdf_Export filter."
        }
        ByteArrayOutputStream().also { slideshow.write(it) }.toByteArray()
    }

    /* ---------------------------------------------------------- encryption */

    /** ECMA-376 encrypted OOXML (agile AES-128/SHA-1 or standard AES). */
    fun encryptOoxml(plainBytes: ByteArray, mode: EncryptionMode, password: String): ByteArray {
        val filesystem = POIFSFileSystem()
        val info = EncryptionInfo(mode)
        val encryptor: Encryptor = info.encryptor
        encryptor.confirmPassword(password)
        encryptor.getDataStream(filesystem).use { stream -> stream.write(plainBytes) }
        return ByteArrayOutputStream().also { filesystem.writeFilesystem(it) }.toByteArray()
    }

    /**
     * BIFF8 encrypted `.xls`.
     *
     * POI's record encryption defaults to **40-bit** RC4 CryptoAPI, but
     * LibreOffice's `MSCodec_CryptoAPI::InitCipher` always derives a **128-bit**
     * RC4 key from `SHA1(salt + password)` (it ignores `EncryptionHeader.keyBits`).
     * A 40-bit file therefore can never verify in LibreOffice, no matter the
     * password. POI accepts a 128-bit key size on the header, which both
     * LibreOffice and Excel read, so the fixture is written that way.
     *
     * (POI's own javadoc suggests `EncryptionMode.binaryRC4` for LibreOffice;
     * that is the 1997 RC4 scheme. We keep CryptoAPI so the fixture exercises
     * the FILEPASS CryptoAPI path the probe reports.)
     */
    fun encryptLegacyXls(password: String): ByteArray {
        val workbook = HSSFWorkbook()
        val sheet = workbook.createSheet("Secret")
        sheet.createRow(0).createCell(0).setCellValue("Confidential")
        sheet.createRow(1).createCell(0).setCellValue(42.0)

        workbook.setEncryptionMode(EncryptionMode.cryptoAPI)
        val info = requireNotNull(workbook.encryptionInfo) { "POI did not create a FilePass record" }
        info.header.setKeySize(128)
        info.encryptor.confirmPassword(password)

        val output = ByteArrayOutputStream()
        org.apache.poi.hssf.record.crypto.Biff8EncryptionKey.setCurrentUserPassword(password)
        try {
            workbook.write(output)
        } finally {
            org.apache.poi.hssf.record.crypto.Biff8EncryptionKey.setCurrentUserPassword(null)
            workbook.close()
        }
        return output.toByteArray()
    }

    private fun legacyTemplate(name: String): File {
        val resource = FixtureWriter::class.java.getResourceAsStream("/legacy/$name")
            ?: error("Missing legacy template /legacy/$name")
        val file = File.createTempFile("office2pdf-fixture", ".doc")
        resource.use { input -> file.outputStream().use { input.copyTo(it) } }
        file.deleteOnExit()
        return file
    }

    private fun logoPng(): ByteArray {
        val image = BufferedImage(240, 120, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.color = Color(0x1F3D3A)
        graphics.fillRoundRect(0, 0, 240, 120, 24, 24)
        graphics.color = Color(0xE9C46A)
        graphics.fillOval(24, 30, 60, 60)
        graphics.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }
}
