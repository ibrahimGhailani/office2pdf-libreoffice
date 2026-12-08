/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf

import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * Temporary fixture sanity probe: POI must be able to read back the encrypted
 * workbooks it wrote, otherwise a real-payload failure is a fixture bug and not
 * a LibreOfficeKit/product bug.
 */
class FixtureEncryptionSanityTest {

    @Test
    fun poiReadsBackEncryptedWorkbooks() {
        val factory = Class.forName("org.apache.poi.ss.usermodel.WorkbookFactory")
        val create = factory.getMethod(
            "create",
            java.io.InputStream::class.java,
            String::class.java,
        )
        listOf("enc-standard.xlsx", "enc-cryptoapi.xls").forEach { name ->
            val opened = create.invoke(null, ByteArrayInputStream(TestSupport.bytes(name)), "secret")
            assertNotNull("$name did not open with POI", opened)
            (opened as? java.io.Closeable)?.close()
        }
    }
}
