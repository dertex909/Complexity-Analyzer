/*
 * Complexity Analyzer
 * Copyright (C) 2025-2026 dertex909
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package org.complexityanalyzer.util;

import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.server.MinecraftServer;
import org.complexityanalyzer.ComplexityAnalyzer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.*;
import static java.util.Objects.requireNonNull;
import static net.minecraft.world.level.storage.LevelResource.ROOT;
import static org.complexityanalyzer.util.LogMarkers.FILE_MANAGER;

public final class FileManager {

    private static final FileVisitor<Path> DELETE_VISITOR = new SimpleFileVisitor<>() {
        @Override
        public @NotNull FileVisitResult visitFile(@NotNull Path file, @NotNull BasicFileAttributes attrs) throws IOException {
            Files.delete(file);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public @NotNull FileVisitResult postVisitDirectory(@NotNull Path dir, IOException exc) throws IOException {
            if (exc != null) throw exc;
            Files.delete(dir);
            return FileVisitResult.CONTINUE;
        }
    };

    private static final Function<Consumer<Path>, FileVisitor<Path>> WALK_DIRECTORIES_VISITOR = action -> new SimpleFileVisitor<>() {
        @Override
        public @NotNull FileVisitResult preVisitDirectory(@NotNull Path dir, @NotNull BasicFileAttributes attrs) {
            action.accept(dir);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public @NotNull FileVisitResult visitFileFailed(@NotNull Path file, @NotNull IOException exc) {
            return FileVisitResult.CONTINUE;
        }
    };

    private static volatile boolean supportsAtomicMove = true;

    private FileManager() {
    }

    public static @NotNull Path resolve(@NotNull MinecraftServer server, @Nullable String... relativePath) {
        requireNonNull(server, "MinecraftServer cannot be null for resolving path");
        return resolve(server.getWorldPath(ROOT), relativePath);
    }

    public static @NotNull Path resolve(@NotNull Path worldRoot, @Nullable String... relativePath) {
        requireNonNull(worldRoot, "worldRoot cannot be null");

        var baseDir = worldRoot.resolve("data").resolve(ComplexityAnalyzer.MODID).toAbsolutePath().normalize();
        var path = baseDir;

        if (relativePath != null) for (var element : relativePath) {
            if (element != null && !element.isEmpty()) path = path.resolve(element);
        }

        path = path.toAbsolutePath().normalize();
        if (!path.startsWith(baseDir)) throw new IllegalArgumentException("Path traversal attempt detected: " + path);
        return path;
    }

    public static void writeBytesAtomic(@NotNull Path target, byte @NotNull [] bytes) throws IOException {
        requireNonNull(target, "Target path cannot be null");
        requireNonNull(bytes, "Bytes cannot be null");

        ensureParentExists(target);
        var tmp = createTempFileInSameDir(target);

        try {
            Files.write(tmp, bytes, CREATE, TRUNCATE_EXISTING, WRITE);
            moveAtomic(tmp, target);
        } catch (Throwable t) {
            cleanupQuietly(tmp);
            throw t;
        }
    }

    public static void writeStringAtomic(@NotNull Path target, @NotNull String content) throws IOException {
        requireNonNull(content, "Content cannot be null");
        writeBytesAtomic(target, content.getBytes(UTF_8));
    }

    public static void writeCompressedAtomic(@NotNull Path target, byte @NotNull [] uncompressedData, int zstdLevel) throws IOException {
        requireNonNull(target, "Target path cannot be null");
        requireNonNull(uncompressedData, "Uncompressed data cannot be null");

        ensureParentExists(target);
        var tmp = createTempFileInSameDir(target);

        try {
            try (var os = Files.newOutputStream(tmp, CREATE, TRUNCATE_EXISTING, WRITE);
                 var zstdOs = new ZstdOutputStream(os, zstdLevel)) {
                zstdOs.write(uncompressedData);
            }
            moveAtomic(tmp, target);
        } catch (Throwable t) {
            cleanupQuietly(tmp);
            throw t;
        }
    }

    public static byte[] readCompressedBytes(@NotNull Path source) throws IOException {
        requireNonNull(source, "Source path cannot be null");
        try (var is = Files.newInputStream(source); var zstdIs = new ZstdInputStream(is)) {
            return zstdIs.readAllBytes();
        }
    }

    public static @NotNull String readString(@NotNull Path source) throws IOException {
        requireNonNull(source, "Source path cannot be null");
        return Files.readString(source, UTF_8);
    }

    public static byte @NotNull [] readAllBytes(@NotNull Path source) throws IOException {
        requireNonNull(source, "Source path cannot be null");
        return Files.readAllBytes(source);
    }

    public static @NotNull InputStream openInputStream(@NotNull Path source) throws IOException {
        requireNonNull(source, "Source path cannot be null");
        return Files.newInputStream(source);
    }

    public static @NotNull ObjectList<String> readLines(@Nullable Path source) throws IOException {
        if (!isRegularFile(source)) return ObjectLists.emptyList();
        var lines = new ObjectArrayList<String>();

        try (var reader = Files.newBufferedReader(source, UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        }
        return ObjectLists.unmodifiable(lines);
    }

    public static void appendLines(@NotNull Path target, @NotNull Iterable<String> lines) throws IOException {
        requireNonNull(target, "Target path cannot be null");
        requireNonNull(lines, "Lines cannot be null");
        ensureParentExists(target);
        Files.write(target, lines, UTF_8, CREATE, APPEND);
    }

    public static void copy(@NotNull Path source, @NotNull Path target) throws IOException {
        requireNonNull(source, "Source path cannot be null");
        requireNonNull(target, "Target path cannot be null");
        ensureParentExists(target);
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
    }

    public static void move(@NotNull Path source, @NotNull Path target) throws IOException {
        requireNonNull(source, "Source path cannot be null");
        requireNonNull(target, "Target path cannot be null");
        ensureParentExists(target);
        moveAtomic(source, target);
    }

    public static boolean exists(@Nullable Path path) {
        return path != null && Files.exists(path);
    }

    public static boolean isRegularFile(@Nullable Path path) {
        return path != null && Files.isRegularFile(path);
    }

    public static boolean isDirectory(@Nullable Path path) {
        return path != null && Files.isDirectory(path);
    }

    public static long getSize(@NotNull Path path) throws IOException {
        requireNonNull(path, "Path cannot be null");
        return Files.size(path);
    }

    public static @NotNull FileTime getLastModifiedTime(@NotNull Path path) throws IOException {
        requireNonNull(path, "Path cannot be null");
        return Files.getLastModifiedTime(path);
    }

    public static @NotNull ObjectList<Path> list(@Nullable Path dir) throws IOException {
        if (!isDirectory(dir)) return ObjectLists.emptyList();
        var paths = new ObjectArrayList<Path>();

        try (var ds = Files.newDirectoryStream(dir)) {
            for (var p : ds) paths.add(p);
        }
        return ObjectLists.unmodifiable(paths);
    }

    public static @NotNull Path createDirectories(@NotNull Path dir) throws IOException {
        requireNonNull(dir, "Directory path cannot be null");
        return Files.createDirectories(dir);
    }

    public static void walkDirectories(@NotNull Path root, @NotNull Consumer<Path> action) {
        requireNonNull(root, "Root path cannot be null");
        requireNonNull(action, "Action cannot be null");
        if (!isDirectory(root)) return;

        try {
            Files.walkFileTree(root, WALK_DIRECTORIES_VISITOR.apply(action));
        } catch (IOException ignored) {
        }
    }

    public static boolean delete(@Nullable Path path) {
        if (path == null || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.walkFileTree(path, DELETE_VISITOR);
                return true;
            }
            return Files.deleteIfExists(path);
        } catch (Exception e) {
            ComplexityAnalyzer.LOGGER.error(FILE_MANAGER, "Failed to delete path: {}", path, e);
            return false;
        }
    }

    private static Path createTempFileInSameDir(Path target) throws IOException {
        var parent = target.getParent();
        if (parent == null) parent = Path.of("");
        var fileName = target.getFileName();
        var prefix = (fileName != null ? fileName.toString() : "file") + ".tmp.";
        return Files.createTempFile(parent, prefix, null);
    }

    private static void moveAtomic(Path tmp, Path target) throws IOException {
        if (supportsAtomicMove) try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return;
        } catch (AtomicMoveNotSupportedException | UnsupportedOperationException e) {
            supportsAtomicMove = false;
            ComplexityAnalyzer.LOGGER.warn(FILE_MANAGER, "Atomic move not supported on this filesystem. Falling back to non-atomic replace.");
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void ensureParentExists(Path target) throws IOException {
        var parent = target.getParent();
        if (parent != null) Files.createDirectories(parent);
    }

    private static void cleanupQuietly(@Nullable Path path) {
        if (path != null) try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }
}