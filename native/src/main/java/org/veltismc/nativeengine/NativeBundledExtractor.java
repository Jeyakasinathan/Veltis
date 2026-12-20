package org.veltismc.nativeengine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Extracts and verifies host-matching native libraries bundled inside the running
 * server JAR under {@code META-INF/veltis/native/<platform>/}.
 *
 * <p>Resolution priority:
 * <ol>
 *   <li>Explicit {@code veltis.native.path} (handled by {@link NativeLoader})</li>
 *   <li>Bundled JAR native resources (this extractor)</li>
 *   <li>Remote GitHub release distribution ({@link NativeCommitDistributionManager})</li>
 *   <li>Java fallback</li>
 * </ol>
 */
public final class NativeBundledExtractor {

    public static final String RESOURCE_PREFIX = "META-INF/veltis/native/";
    private static final long MAX_MANIFEST_BYTES = 256L * 1024L;
    private static final long MAX_LIBRARY_BYTES = 64L * 1024L * 1024L;

    @FunctionalInterface
    interface ResourceOpener {
        InputStream open(String resourcePath) throws IOException;
    }

    public record BundledModule(String name, String library, int abiVersion, String sha256) {}

    public record BundledManifest(
            String platform,
            String os,
            String architecture,
            int abiVersion,
            List<BundledModule> modules) {}

    private NativeBundledExtractor() {}

    public static Optional<NativeDistributionManager.Result> tryExtract(Path home, NativeConfig nativeConfig) {
        return tryExtract(home, nativeConfig, NativeLoader.platformKey(), defaultResourceOpener());
    }

    static Optional<NativeDistributionManager.Result> tryExtract(
            Path home,
            NativeConfig nativeConfig,
            String platform,
            ResourceOpener opener) {
        if (!nativeConfig.enabled() || nativeConfig.hasLibraryPath()) {
            return Optional.empty();
        }
        if (!NativeLoader.isRecognizedPlatform(platform)) {
            return Optional.empty();
        }

        String manifestPath = RESOURCE_PREFIX + platform + "/manifest.json";
        byte[] manifestBytes;
        try (InputStream in = opener.open(manifestPath)) {
            if (in == null) {
                return Optional.empty();
            }
            manifestBytes = readBounded(in, MAX_MANIFEST_BYTES, manifestPath);
        } catch (IOException e) {
            return Optional.of(new NativeDistributionManager.Result(
                    NativeDistributionManager.Outcome.INSTALL_FAILED,
                    platform,
                    "failed to read bundled native manifest " + manifestPath + ": " + e.getMessage(),
                    List.of()));
        }

        BundledManifest manifest;
        try {
            manifest = parseManifest(manifestBytes, platform);
        } catch (IllegalArgumentException e) {
            return Optional.of(new NativeDistributionManager.Result(
                    NativeDistributionManager.Outcome.INSTALL_FAILED,
                    platform,
                    "invalid bundled native manifest: " + e.getMessage(),
                    List.of()));
        }

        Path cacheDir = home.resolve("cache").resolve("native");
        Path stagingDir = cacheDir.resolve("tmp-" + platform);
        Path installBase = home.resolve("native").resolve(platform);
        try {
            Files.createDirectories(cacheDir);
        } catch (IOException e) {
            return Optional.of(new NativeDistributionManager.Result(
                    NativeDistributionManager.Outcome.INSTALL_FAILED,
                    platform,
                    "cannot create native cache directory: " + e.getMessage(),
                    List.of()));
        }

        try (var lock = tryLock(cacheDir.resolve("." + platform + "-bundled.lock"))) {
            if (lock == null) {
                return Optional.of(new NativeDistributionManager.Result(
                        NativeDistributionManager.Outcome.LOCKED,
                        platform,
                        "another process is extracting bundled native libraries for " + platform,
                        List.of()));
            }

            Files.createDirectories(stagingDir);
            List<String> extractedNames = new ArrayList<>();
            int reusedCount = 0;
            int extractedCount = 0;

            for (BundledModule mod : manifest.modules()) {
                Path targetDir = installBase.resolve(mod.name());
                Path targetFile = targetDir.resolve(mod.library());

                if (isExistingValid(targetFile, platform, mod.sha256())) {
                    reusedCount++;
                    extractedNames.add(mod.name());
                    continue;
                }

                String resourcePath = RESOURCE_PREFIX + platform + "/" + mod.name() + "/" + mod.library();
                Path tempFile = Files.createTempFile(stagingDir, mod.name() + "-", ".tmp");
                try {
                    String actualSha;
                    try (InputStream resIn = opener.open(resourcePath)) {
                        if (resIn == null) {
                            throw new IOException("missing bundled native library resource: " + resourcePath);
                        }
                        actualSha = copyAndHash(resIn, tempFile, MAX_LIBRARY_BYTES);
                    }
                    if (!mod.sha256().equalsIgnoreCase(actualSha)) {
                        throw new IOException("checksum mismatch for " + mod.library()
                                + ": expected " + mod.sha256() + ", got " + actualSha);
                    }
                    String binaryErr = NativeLoader.checkBinary(tempFile, platform);
                    if (binaryErr != null) {
                        throw new IOException("binary verification failed for " + mod.library() + ": " + binaryErr);
                    }

                    Files.createDirectories(targetDir);
                    atomicReplace(tempFile, targetFile);
                    extractedCount++;
                    extractedNames.add(mod.name());
                } finally {
                    Files.deleteIfExists(tempFile);
                }
            }

            if (extractedNames.isEmpty()) {
                return Optional.of(new NativeDistributionManager.Result(
                        NativeDistributionManager.Outcome.INSTALL_FAILED,
                        platform,
                        "bundled native manifest contained no valid modules",
                        List.of()));
            }

            NativeDistributionManager.Outcome outcome = extractedCount > 0
                    ? NativeDistributionManager.Outcome.INSTALLED
                    : NativeDistributionManager.Outcome.REUSED;
            String detail = String.format(
                    "bundled JAR libraries for %s (%d extracted, %d reused, checksums verified) at %s",
                    platform, extractedCount, reusedCount, installBase.toAbsolutePath().normalize());
            return Optional.of(new NativeDistributionManager.Result(outcome, platform, detail, extractedNames));
        } catch (IOException | RuntimeException e) {
            return Optional.of(new NativeDistributionManager.Result(
                    NativeDistributionManager.Outcome.INSTALL_FAILED,
                    platform,
                    "failed to extract bundled native libraries: " + e.getMessage(),
                    List.of()));
        } finally {
            deleteDirectoryQuietly(stagingDir);
        }
    }

    static BundledManifest parseManifest(byte[] bytes, String expectedPlatform) {
        JsonElement rootEl;
        try {
            rootEl = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("malformed JSON", e);
        }
        if (!rootEl.isJsonObject()) {
            throw new IllegalArgumentException("manifest is not a JSON object");
        }
        JsonObject root = rootEl.getAsJsonObject();
        String kind = requireString(root, "kind");
        if (!"veltis-local-native-bundle".equals(kind)) {
            throw new IllegalArgumentException("unexpected manifest kind: " + kind);
        }
        String platform = requireString(root, "platform");
        if (!expectedPlatform.equals(platform)) {
            throw new IllegalArgumentException("manifest platform mismatch: expected "
                    + expectedPlatform + ", got " + platform);
        }
        String os = requireString(root, "os");
        String arch = requireString(root, "architecture");
        int abi = requireInt(root, "abiVersion");
        if (abi != NativeLoader.EXPECTED_ABI_VERSION) {
            throw new IllegalArgumentException("manifest ABI mismatch: expected "
                    + NativeLoader.EXPECTED_ABI_VERSION + ", got " + abi);
        }
        if (!root.has("modules") || !root.get("modules").isJsonArray()) {
            throw new IllegalArgumentException("manifest missing 'modules' array");
        }
        List<BundledModule> modules = new ArrayList<>();
        for (JsonElement el : root.getAsJsonArray("modules")) {
            if (!el.isJsonObject()) {
                throw new IllegalArgumentException("module entry is not a JSON object");
            }
            JsonObject m = el.getAsJsonObject();
            String name = requireString(m, "name");
            if (!NativeLoader.isValidModuleName(name)) {
                throw new IllegalArgumentException("invalid module name: " + name);
            }
            String library = requireString(m, "library");
            if (library.contains("/") || library.contains("\\") || library.contains("..")) {
                throw new IllegalArgumentException("invalid library filename: " + library);
            }
            int modAbi = requireInt(m, "abiVersion");
            if (modAbi != NativeLoader.EXPECTED_ABI_VERSION) {
                throw new IllegalArgumentException("module " + name + " ABI mismatch: " + modAbi);
            }
            String sha = requireString(m, "sha256");
            if (!sha.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("invalid sha256 for module " + name);
            }
            modules.add(new BundledModule(name, library, modAbi, sha.toLowerCase()));
        }
        if (modules.isEmpty()) {
            throw new IllegalArgumentException("manifest modules list is empty");
        }
        return new BundledManifest(platform, os, arch, abi, List.copyOf(modules));
    }

    private static boolean isExistingValid(Path file, String platform, String expectedSha) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            if (NativeLoader.checkBinary(file, platform) != null) {
                return false;
            }
            String actualSha = sha256Of(file);
            return expectedSha.equalsIgnoreCase(actualSha);
        } catch (IOException e) {
            return false;
        }
    }

    private static String sha256Of(Path file) throws IOException {
        MessageDigest md = sha256Digest();
        byte[] buf = new byte[65536];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String copyAndHash(InputStream in, Path dest, long maxBytes) throws IOException {
        MessageDigest md = sha256Digest();
        byte[] buf = new byte[65536];
        long total = 0L;
        try (var out = Files.newOutputStream(dest, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    total += n;
                    if (total > maxBytes) {
                        throw new IOException("bundled library exceeds max size " + maxBytes);
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static byte[] readBounded(InputStream in, long maxBytes, String name) throws IOException {
        byte[] buf = new byte[8192];
        var out = new java.io.ByteArrayOutputStream();
        long total = 0L;
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException(name + " exceeds max manifest size " + maxBytes);
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static void atomicReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static ResourceOpener defaultResourceOpener() {
        return path -> {
            ClassLoader cl = NativeBundledExtractor.class.getClassLoader();
            InputStream in = cl != null ? cl.getResourceAsStream(path) : null;
            if (in == null) {
                in = ClassLoader.getSystemResourceAsStream(path);
            }
            return in;
        };
    }

    private static String requireString(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonPrimitive()) {
            throw new IllegalArgumentException("missing string field '" + key + "'");
        }
        String val = obj.get(key).getAsString();
        if (val.isBlank()) {
            throw new IllegalArgumentException("blank field '" + key + "'");
        }
        return val;
    }

    private static int requireInt(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonPrimitive()) {
            throw new IllegalArgumentException("missing integer field '" + key + "'");
        }
        try {
            return obj.get(key).getAsInt();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid integer field '" + key + "'", e);
        }
    }

    private static LockHandle tryLock(Path lockFile) throws IOException {
        FileChannel ch = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = ch.tryLock();
            if (lock == null) {
                ch.close();
                return null;
            }
            return new LockHandle(ch, lock);
        } catch (OverlappingFileLockException e) {
            ch.close();
            return null;
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private record LockHandle(FileChannel channel, FileLock lock) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try {
                lock.release();
            } finally {
                channel.close();
            }
        }
    }
}
