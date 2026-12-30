package com.blitz.downloader.cloud

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class HomeDiagnosticTest {
    @get:Rule val temp = TemporaryFolder(File("build").canonicalFile)

    private fun entry(name: String, bytes: String): Diagnostic {
        val file = temp.newFile(name).apply { writeText(bytes) }
        return Diagnostic("fixture","work",name,file,file.digest())
    }

    @Test fun unchangedBytesWithUnstableIdentityPassWithoutCaching() {
        val files = listOf(entry("snapshot.json","content"),entry("manifest-1.json","manifest"))
        val latest = files.last().file.readBytes()
        assertTrue(verifyDiagnosticStamp(BackupTarget.HOME,"same","same",files,{}) { error("不应回读") })
        for (after in listOf("other",null)) {
            assertFalse(verifyDiagnosticStamp(BackupTarget.HOME,"old",after,files,{}) { latest })
        }
        assertThrows(Problem::class.java) {
            verifyDiagnosticStamp(BackupTarget.VPS,"old","other",files,{}) { latest }
        }
    }

    @Test fun rejectNewRevisionMissingFileAndSameLengthContentChange() {
        val files = listOf(entry("snapshot.json","content"),entry("manifest-1.json","manifest"))
        fun checkChange(latest: String) {
            val problem = assertThrows(Problem::class.java) {
                verifyDiagnosticStamp(BackupTarget.HOME,"old","other",files,{}) { latest.toByteArray() }
            }
            assertTrue(problem.reason.contains("AI-01"))
        }
        checkChange("revision")
        files.first().file.writeText("altered")
        checkChange("manifest")
        assertTrue(files.first().file.delete())
        checkChange("manifest")
    }

    @Test fun cancellationStopsRecheck() {
        val files = listOf(entry("manifest-1.json","manifest"))
        assertThrows(CancellationException::class.java) {
            verifyDiagnosticStamp(BackupTarget.HOME,"old",null,files,{ throw CancellationException() }) {
                error("已取消")
            }
        }
    }
}
