package com.vulti.desktop.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class DroppedFilesTest {
    @Test
    fun aDroppedFolderBringsItsFilesUnderItsNameAndSubfolders() {
        val tmp = Files.createTempDirectory("drop")
        val root = tmp.resolve("Taxes")
        Files.createDirectories(root.resolve("2025/Receipts"))
        Files.createDirectories(root.resolve(".git"))
        Files.writeString(root.resolve("summary.txt"), "a")
        Files.writeString(root.resolve("2025/return.pdf"), "b")
        Files.writeString(root.resolve("2025/Receipts/r1.jpg"), "c")
        Files.writeString(root.resolve(".DS_Store"), "hidden")
        Files.writeString(root.resolve(".git/config"), "hidden")
        Files.writeString(root.resolve("Thumbs.db"), "hidden")
        val loose = Files.writeString(tmp.resolve("loose.txt"), "d")

        val (items, skipped) = DroppedFiles.expand(listOf(root, loose))
        assertEquals(listOf("Taxes/2025/Receipts|r1.jpg", "Taxes/2025|return.pdf", "Taxes|summary.txt", "|loose.txt"),
            items.map { "${it.folder}|${it.path.fileName}" })
        assertEquals(0, skipped)
        assertEquals(1, DroppedFiles.expand(listOf(root), limit = 2).second, "past the limit the rest are left out and counted")
        assertEquals("Work/Taxes/2025", DroppedFiles.join("Work", "Taxes/2025"))
        assertEquals("Taxes", DroppedFiles.join("", "Taxes"))
        assertEquals(0, DroppedFiles.expand(listOf(tmp.resolve("missing"))).first.size, "a path that is gone brings nothing")
    }
}
