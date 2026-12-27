package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileUtilsTest {

    @TempDir
    Path dir;

    @Test
    void readsOnlyTheFirstMatchingTarEntryWithItsOriginalLineEndings() throws IOException {
        Path archive = dir.resolve("data.tar.gz");
        String text = "开头\r\n" + "文件".repeat(5000) + "\n";
        try (var tar = new TarArchiveOutputStream(new GZIPOutputStream(Files.newOutputStream(archive)))) {
            writeEntry(tar, "dir/", "");
            writeEntry(tar, "dir/ignore", "other");
            writeEntry(tar, "dir/a.txt", text);
            writeEntry(tar, "next/a.txt", "second");
            writeEntry(tar, "empty", "");
        }
        assertEquals(text, FileUtils.readTargzTextFile(archive.toFile(), "a.txt", StandardCharsets.UTF_16LE));
        assertEquals("", FileUtils.readTargzTextFile(archive.toFile(), "empty", StandardCharsets.UTF_16LE));
        assertNull(FileUtils.readTargzTextFile(archive.toFile(), "dir/", StandardCharsets.UTF_16LE));
        assertNull(FileUtils.readTargzTextFile(archive.toFile(), "missing", StandardCharsets.UTF_16LE));
        Files.writeString(archive, "invalid");
        assertThrows(IOException.class, () -> FileUtils.readTargzTextFile(archive.toFile(), "a.txt", StandardCharsets.UTF_8));
    }

    private void writeEntry(TarArchiveOutputStream tar, String path, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_16LE);
        TarArchiveEntry entry = new TarArchiveEntry(path);
        entry.setSize(bytes.length);
        tar.putArchiveEntry(entry);
        tar.write(bytes);
        tar.closeArchiveEntry();
    }

    @Test
    void preservesFirstNonBlankLineAndAllBlankFallback() throws Exception {
        Path file = dir.resolve("lines");
        Files.writeString(file, "\n  \r\n  value  \r\nignored");
        assertEquals("  value  ", FileUtils.readFirstLine(file.toFile()));
        Files.writeString(file, "  \n\t\n");
        assertEquals("\t", FileUtils.readFirstLine(file.toFile()));
        Files.writeString(file, "");
        assertNull(FileUtils.readFirstLine(file.toFile()));
    }

    @Test
    void hashesFileBytesInOrderAndReportsProgress() throws IOException {
        var first = Files.writeString(dir.resolve("a"), "abc").toFile();
        var second = Files.writeString(dir.resolve("b"), "bc").toFile();
        assertEquals("900150983cd24fb0d6963f7d28e17f72", FileUtils.md5(first));
        Files.writeString(first.toPath(), "a");
        AtomicInteger bytes = new AtomicInteger();
        assertEquals("900150983cd24fb0d6963f7d28e17f72", FileUtils.md5(List.of(first, second).iterator(), bytes::addAndGet));
        assertEquals(3, bytes.get());
    }
}
