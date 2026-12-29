package com.blitz.core.nas

import com.blitz.core.nas.NasProfileImport.Error
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class NasProfileImportTest {
    private val sample = """
        network_name = "test"
        network_secret = "test-only-not-for-production"
        ipv4 = "10.5.6.11/24"
        uri = "udp://192.0.2.4:11010"
    """.trimIndent()

    private fun read(s: String) = readNasProfile { s.byteInputStream() }

    @Test fun importsWithBomAndUsesAppNode() {
        val imported = read("\uFEFF" + sample.replace("\n", "\r\n")) as NasProfileImport.Success
        val config = imported.profile.config(1234, node = NasNode.WATCH, address = 12)
        assertTrue(config.contains("10.5.6.12/24"))
    }

    @Test fun distinguishesBadDownloadsAndInvalidTemplates() {
        assertEquals(Error.WEB, read(" \n<!DOCTYPE html><title>login</title>"))
        assertEquals(Error.EMPTY, read(""))
        assertEquals(Error.INVALID, read("network_name = \"test\""))
        assertEquals(Error.INVALID, read(sample + "\n" + sample))
        assertEquals(Error.LARGE, read(sample.padEnd(65537)))
        assertTrue(read(sample.padEnd(65536)) is NasProfileImport.Success)
    }

    @Test fun distinguishesMissingAccessFromReadFailure() {
        assertEquals(Error.PERMISSION, readNasProfile { throw SecurityException() })
        assertEquals(Error.READ, readNasProfile { throw IOException() })
        assertEquals(Error.READ, readNasProfile { null })
    }

    @Test fun pasteUsesSameTemplateValidationAndByteLimit() {
        val pasted = readNasText(StringBuilder("\uFEFF$sample")) as NasProfileImport.Success
        val fromFile = read(sample) as NasProfileImport.Success
        assertTrue(pasted.profile.savedFields() == fromFile.profile.savedFields())
        assertEquals(Error.NO_TEXT, readNasText(null))
        assertEquals(Error.NO_TEXT, readNasText(" \r\n"))
        assertEquals(Error.INVALID, readNasText("content://example/car.toml"))
        assertEquals(Error.INVALID, readNasText(sample + "\n" + sample))
        assertEquals(Error.WEB, readNasText("<html>login</html>"))
        assertEquals(Error.LARGE, readNasText(sample + "\n#" + "中".repeat(22000)))
    }
}
