/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.fonts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/** AC-11: Fontconfig output — dirs, cachedir, strong-binding Office aliases, valid XML. */
class FontConfigGeneratorTest {

    private fun parse(xml: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isExpandEntityReferences = false
        }
        val builder = factory.newDocumentBuilder().apply {
            // The DOCTYPE points at the well-known fonts.dtd; never fetch it in a unit test.
            setEntityResolver { _, _ -> InputSource(StringReader("")) }
        }
        return builder.parse(InputSource(StringReader(xml))).documentElement
    }

    private fun Element.childElements(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    @Test
    fun `strong-binding aliases cover the five Office metric families`() {
        val xml = FontConfigGenerator.generate(
            fontDirs = listOf("/payload/fonts"),
            cacheDir = "/payload/fc-cache",
        )
        val root = parse(xml)
        assertEquals("fontconfig", root.tagName)

        val expected = mapOf(
            "Calibri" to "Carlito",
            "Cambria" to "Caladea",
            "Arial" to "Liberation Sans",
            "Times New Roman" to "Liberation Serif",
            "Courier New" to "Liberation Mono",
        )

        expected.forEach { (family, substitute) ->
            val match = root.childElements("match").first { element ->
                val test = element.childElements("test").firstOrNull()
                test != null &&
                    test.getAttribute("name") == "family" &&
                    test.getAttribute("compare") == "eq" &&
                    test.textContent == family
            }
            val edit = match.childElements("edit").first()
            assertEquals("family", edit.getAttribute("name"))
            assertEquals("assign", edit.getAttribute("mode"))
            assertEquals("strong", edit.getAttribute("binding"))
            assertEquals(substitute, edit.textContent)
        }
    }

    @Test
    fun `directories, system fonts and extra font dirs are all present in order`() {
        val xml = FontConfigGenerator.generate(
            payloadFontsDir = File("/payload/fonts"),
            payloadUserFontsDir = File("/payload/user/fonts"),
            extraFontDirs = listOf(File("/corporate/fonts")),
            systemFontDirs = listOf("/system/fonts"),
            cacheDir = File("/payload/fc-cache"),
        )
        val root = parse(xml)

        assertEquals(
            listOf("/payload/fonts", "/payload/user/fonts", "/system/fonts", "/corporate/fonts"),
            root.childElements("dir").map { it.textContent },
        )
        assertEquals(
            listOf("/payload/fc-cache"),
            root.childElements("cachedir").map { it.textContent },
        )
    }

    @Test
    fun `paths are XML-escaped`() {
        val xml = FontConfigGenerator.generate(
            fontDirs = listOf("/tmp/a&b<c>\"quoted\""),
            cacheDir = "/tmp/cache&more",
        )
        val root = parse(xml)
        assertEquals("/tmp/a&b<c>\"quoted\"", root.childElements("dir").single().textContent)
        assertEquals("/tmp/cache&more", root.childElements("cachedir").single().textContent)
        assertTrue(xml.contains("&amp;"))
        assertTrue(xml.contains("&lt;"))
    }
}
