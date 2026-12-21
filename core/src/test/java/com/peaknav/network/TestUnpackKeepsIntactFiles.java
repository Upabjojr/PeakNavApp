package com.peaknav.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.peaknav.compatibility.LoadFactory;
import com.peaknav.utils.NioFileMover;
import com.peaknav.utils.PeakNavUtils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * An archive kept from an earlier download and unpacked again - an overlapping area re-queues
 * its tiles - leaves the files it wrote last time as they are, and writes again only the ones
 * missing, cut short or older than that unpacking (#110). A file that is not rewritten is told
 * by its content: the tests change a file's bytes without changing its size.
 */
class TestUnpackKeepsIntactFiles {

    private static final byte[] TILE = "elevation tile bytes".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] OTHER = "ELEVATION TILE BYTES".getBytes(StandardCharsets.US_ASCII);

    private LoadFactory previous;

    @BeforeEach
    void fileMover() {
        previous = PeakNavUtils.getLoadFactory();
        NioFileMover mover = new NioFileMover();
        PeakNavUtils.setLoadFactory((LoadFactory) Proxy.newProxyInstance(
                LoadFactory.class.getClassLoader(), new Class<?>[]{LoadFactory.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getFileMover")) {
                        return mover;
                    }
                    throw new UnsupportedOperationException(method.getName());
                }));
    }

    @AfterEach
    void restore() {
        PeakNavUtils.setLoadFactory(previous);
    }

    @Test
    @DisplayName("a file written since the archive's last unpacking, at its size, is kept")
    void intactFileKept(@TempDir Path dir) throws IOException {
        File archive = tar(dir, "elev_tiles/zoom_06/tile.bin", TILE);
        File out = dir.resolve("out").toFile();
        File tile = new File(out, "elev_tiles/zoom_06/tile.bin");

        long since = System.currentTimeMillis() - 60_000;
        PeakNavDownloadManager.unpackTarGz(archive, out);
        Files.write(tile.toPath(), OTHER);   // same size, written after `since`

        PeakNavDownloadManager.unpackTarGz(archive, out, since);
        assertArrayEquals(OTHER, Files.readAllBytes(tile.toPath()), "kept, not rewritten");
    }

    @Test
    @DisplayName("a missing, cut or older file is written again")
    void damagedFilesRewritten(@TempDir Path dir) throws IOException {
        File archive = tar(dir, "elev_tiles/zoom_06/tile.bin", TILE);
        File out = dir.resolve("out").toFile();
        File tile = new File(out, "elev_tiles/zoom_06/tile.bin");
        PeakNavDownloadManager.unpackTarGz(archive, out);
        long since = System.currentTimeMillis() - 60_000;

        tile.delete();
        PeakNavDownloadManager.unpackTarGz(archive, out, since);
        assertArrayEquals(TILE, Files.readAllBytes(tile.toPath()), "missing: written");

        Files.write(tile.toPath(), new byte[3]);
        PeakNavDownloadManager.unpackTarGz(archive, out, since);
        assertArrayEquals(TILE, Files.readAllBytes(tile.toPath()), "cut short: written");

        // Same size, but from before the archive's last unpacking: an older edition's file.
        Files.write(tile.toPath(), OTHER);
        tile.setLastModified(since - 60_000);
        PeakNavDownloadManager.unpackTarGz(archive, out, since);
        assertArrayEquals(TILE, Files.readAllBytes(tile.toPath()), "older: written");

        // An archive fetched just now is unpacked whole.
        Files.write(tile.toPath(), OTHER);
        PeakNavDownloadManager.unpackTarGz(archive, out);
        assertArrayEquals(TILE, Files.readAllBytes(tile.toPath()), "rewrite all: written");
    }

    @Test
    @DisplayName("an archive cut short is refused even when its file is kept")
    void damagedArchiveStillRefused(@TempDir Path dir) throws IOException {
        File archive = tar(dir, "elev_tiles/zoom_06/tile.bin", new byte[4096]);
        File out = dir.resolve("out").toFile();
        PeakNavDownloadManager.unpackTarGz(archive, out);
        long since = System.currentTimeMillis() - 60_000;

        byte[] whole = Files.readAllBytes(archive.toPath());
        byte[] cut = java.util.Arrays.copyOf(whole, 512 + 1000);
        Files.write(archive.toPath(), cut);
        assertThrows(IOException.class, () -> PeakNavDownloadManager.unpackTarGz(archive, out, since));
    }

    /** A plain ustar archive of one file. */
    private static File tar(Path dir, String name, byte[] content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] header = new byte[512];
        put(header, 0, name);
        put(header, 100, "0000644\0");
        put(header, 108, "0000000\0");
        put(header, 116, "0000000\0");
        put(header, 124, String.format("%011o\0", content.length));
        put(header, 136, String.format("%011o\0", 0));
        header[156] = '0';
        put(header, 257, "ustar\0");
        put(header, 263, "00");
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        int sum = 0;
        for (byte b : header) {
            sum += b & 0xff;
        }
        put(header, 148, String.format("%06o\0 ", sum));
        bytes.write(header);
        bytes.write(content);
        bytes.write(new byte[(512 - content.length % 512) % 512]);
        bytes.write(new byte[1024]);
        File f = dir.resolve("archive.tar").toFile();
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(bytes.toByteArray());
        }
        return f;
    }

    private static void put(byte[] header, int at, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, header, at, b.length);
    }
}
