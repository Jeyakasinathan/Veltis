package org.veltismc.nativeengine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bundled-JAR pass of native library resolution: what it accepts, what it
 * refuses, and what it leaves on disk.
 *
 * <p>The extractor is the only thing standing between a JAR that ships native
 * libraries and a server that loads them, so every rejection path is asserted
 * here with the message an operator would see: a checksum that does not match,
 * a binary for the wrong architecture, a manifest describing another platform,
 * an ABI this loader does not speak. A rejection must install nothing — a
 * half-extracted library in {@code <home>/native/} is worse than none, because
 * the loader would find it and try to map it.
 *
 * <p>The tests run against {@code linux-x86_64} regardless of the build host:
 * the platform is a parameter of the package-private entry point, and a fixed
 * key keeps the assertions identical on a laptop and on a runner. The fake
 * libraries are the same minimal headers {@link NativeLoaderTest} probes, which
 * is exactly enough for {@link NativeLoader#checkBinary} to judge the
 * architecture without loading anything.
 */
class NativeBundledExtractorTest {

    /** A platform every test agrees on, so nothing depends on the build host. */
    private static final String PLATFORM = "linux-x86_64";
    private static final String MODULE = "transform";
    private static final String LIBRARY = "libtransform.so";

    @TempDir
    Path home;

    /** The bundle's resources, keyed by their path inside the JAR. */
    private final Map<String, byte[]> resources = new LinkedHashMap<>();

    /** Every resource path the extractor asked for, in order. */
    private final List<String> opened = new java.util.ArrayList<>();

    // ------------------------------------------------------------------
    // The happy path: found, extracted, verified, reused
    // ------------------------------------------------------------------

    @Test
    void aValidBundleIsExtractedChecksumVerifiedAndReported() throws Exception {
        var library = elfImage(0x3E, true);
        bundle(library);

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALLED, result.outcome());
        assertEquals(PLATFORM, result.platform());
        assertEquals(List.of(MODULE), result.modules());

        var installed = installedLibrary();
        assertTrue(Files.isRegularFile(installed), "the library must land in <home>/native/<platform>/");
        assertEquals(sha256(library), sha256(Files.readAllBytes(installed)));

        // The operator-facing line names the destination directory and both counts.
        var installDir = home.resolve("native").resolve(PLATFORM).toAbsolutePath().normalize();
        assertTrue(result.detail().contains(installDir.toString()), result.detail());
        assertTrue(result.detail().contains("1 extracted"), result.detail());
        assertTrue(result.detail().contains("0 reused"), result.detail());
        assertTrue(result.detail().contains("checksums verified"), result.detail());
    }

    @Test
    void anAlreadyVerifiedExtractionIsReusedRatherThanRewritten() throws Exception {
        bundle(elfImage(0x3E, true));
        var first = extract().orElseThrow();
        assertEquals(NativeDistributionManager.Outcome.INSTALLED, first.outcome());

        var installed = installedLibrary();
        var firstBytes = Files.readAllBytes(installed);

        var second = extract().orElseThrow();
        assertEquals(NativeDistributionManager.Outcome.REUSED, second.outcome());
        assertEquals(List.of(MODULE), second.modules());
        assertTrue(second.detail().contains("0 extracted"), second.detail());
        assertTrue(second.detail().contains("1 reused"), second.detail());
        assertArrayEquals(firstBytes, Files.readAllBytes(installed),
                "a reuse must not rewrite a library that already verifies");
    }

    @Test
    void aChangedBundleReplacesTheOldExtraction() throws Exception {
        bundle(elfImage(0x3E, true));
        assertEquals(NativeDistributionManager.Outcome.INSTALLED, extract().orElseThrow().outcome());

        // A rebuild of the same module produces different bytes, and the
        // manifest that travels with them records the new digest. The old
        // extraction no longer matches, so it must be replaced, not trusted.
        var rebuilt = elfImage(0x3E, true);
        rebuilt[rebuilt.length - 1] ^= 0x5A;
        resources.clear();
        bundle(rebuilt);

        var result = extract().orElseThrow();
        assertEquals(NativeDistributionManager.Outcome.INSTALLED, result.outcome());
        assertTrue(result.detail().contains("1 extracted"), result.detail());
        assertArrayEquals(rebuilt, Files.readAllBytes(installedLibrary()));
    }

    @Test
    void aCorruptExtractionOnDiskIsReplacedNotTrusted() throws Exception {
        var library = elfImage(0x3E, true);
        bundle(library);

        // Somebody truncated the installed library. The digest no longer
        // matches, so the extractor must re-extract instead of reporting a
        // reuse of bytes that are not there.
        var installed = installedLibrary();
        Files.createDirectories(installed.getParent());
        Files.write(installed, new byte[] {1, 2, 3, 4});

        var result = extract().orElseThrow();
        assertEquals(NativeDistributionManager.Outcome.INSTALLED, result.outcome());
        assertTrue(result.detail().contains("1 extracted"), result.detail());
        assertArrayEquals(library, Files.readAllBytes(installed));
    }

    // ------------------------------------------------------------------
    // Rejections: nothing may be installed
    // ------------------------------------------------------------------

    @Test
    void aChecksumMismatchInstallsNothing() throws Exception {
        var library = elfImage(0x3E, true);
        bundle(library, manifest -> manifest.replaceFirst(
                "[0-9a-f]{64}", "0".repeat(64)));

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("checksum mismatch"), result.detail());
        assertFalse(Files.exists(home.resolve("native")),
                "a rejected bundle must not create the native directory at all");
        assertFalse(Files.exists(home.resolve("cache").resolve("native").resolve(stagingName())),
                "the staging directory must be cleaned up after a failure");
    }

    @Test
    void aLibraryForTheWrongArchitectureIsRejectedBeforeItIsInstalled() throws Exception {
        // A perfectly valid PE image — for Windows. The manifest's own digest
        // matches, so only the architecture check can catch it.
        var windowsDll = peImage(0x8664);
        bundle(windowsDll);

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("binary verification failed"), result.detail());
        assertTrue(result.detail().contains(LIBRARY), result.detail());
        assertFalse(Files.exists(home.resolve("native")),
                "a wrong-architecture library must never reach <home>/native/");
    }

    @Test
    void aManifestForAnotherPlatformIsRejected() throws Exception {
        bundle(elfImage(0x3E, true), manifest -> manifest.replace(PLATFORM, "linux-aarch64"));

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("platform mismatch"), result.detail());
        assertFalse(Files.exists(home.resolve("native")));
    }

    @Test
    void aManifestForAForeignKindIsRejected() throws Exception {
        bundle(elfImage(0x3E, true), manifest -> manifest.replace(
                "veltis-local-native-bundle", "something-else-entirely"));

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("unexpected manifest kind"), result.detail());
        assertFalse(Files.exists(home.resolve("native")));
    }

    @Test
    void anAbiThisLoaderDoesNotSpeakIsRejected() throws Exception {
        bundle(elfImage(0x3E, true), manifest -> manifest.replace(
                "\"abiVersion\": 1", "\"abiVersion\": 999"));

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("ABI mismatch"), result.detail());
        assertFalse(Files.exists(home.resolve("native")));
    }

    @Test
    void malformedManifestJsonIsRejectedWithTheReason() throws Exception {
        resources.put(manifestPath(), "{ this is not json".getBytes(StandardCharsets.UTF_8));

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("malformed JSON"), result.detail());
        assertFalse(Files.exists(home.resolve("native")));
    }

    @Test
    void aLibraryResourceThatIsNotInThisJarIsAFailureNotASilentSkip() throws Exception {
        // Manifest present, library absent: the bundle is broken, and quietly
        // falling through would hide a packaging bug behind a download.
        resources.put(manifestPath(), manifestJson(elfSha()).getBytes(StandardCharsets.UTF_8));

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("missing bundled native library resource"), result.detail());
        assertFalse(Files.exists(home.resolve("native")));
    }

    @Test
    void aModuleNameTryingToEscapeTheInstallDirectoryIsRejected() throws Exception {
        var library = elfImage(0x3E, true);
        resources.put(libraryPath("../../escape", LIBRARY), library);
        resources.put(manifestPath(), manifestJson(sha256(library), "../../escape", LIBRARY)
                .getBytes(StandardCharsets.UTF_8));

        var result = extract().orElseThrow();

        assertEquals(NativeDistributionManager.Outcome.INSTALL_FAILED, result.outcome());
        assertTrue(result.detail().contains("invalid module name")
                || result.detail().contains("invalid library filename"), result.detail());
        assertFalse(Files.exists(home.resolve("native")));
    }

    // ------------------------------------------------------------------
    // Not applicable: the pass declines and the next step runs
    // ------------------------------------------------------------------

    @Test
    void noManifestResourceFallsThroughToTheNextResolutionStep() {
        // A Java-only JAR: no bundled natives at all. Empty means "not my
        // job" — the caller moves on to the published distribution.
        assertTrue(extract().isEmpty());
        assertFalse(Files.exists(home.resolve("native")),
                "a decline must not create an empty native directory that looks like success");
    }

    @Test
    void nativeSupportDisabledFallsThrough() throws Exception {
        bundle(elfImage(0x3E, true));
        var disabled = new NativeConfig(false, true, true, false, "");

        var result = NativeBundledExtractor.tryExtract(home, disabled, PLATFORM, this::open);

        assertTrue(result.isEmpty(), "a disabled engine must not extract anything");
        assertFalse(Files.exists(home.resolve("native")));
    }

    @Test
    void anExplicitLibraryPathFallsThrough() throws Exception {
        bundle(elfImage(0x3E, true));
        var pinned = new NativeConfig(true, true, true, false, "/opt/veltis/libtransform.so");

        var result = NativeBundledExtractor.tryExtract(home, pinned, PLATFORM, this::open);

        assertTrue(result.isEmpty(),
                "an explicitly configured library path outranks the bundled JAR");
        assertFalse(Files.exists(home.resolve("native")));
    }

    @Test
    void anUnrecognizedPlatformFallsThroughWithoutAskingForAnything() throws Exception {
        bundle(elfImage(0x3E, true));

        var result = NativeBundledExtractor.tryExtract(home, config(), "plan9-vax", this::open);

        assertTrue(result.isEmpty(), "a platform the loader has no layout for cannot be extracted");
        assertTrue(opened.isEmpty(), "an unrecognized platform must not even be looked up");
        assertFalse(Files.exists(home.resolve("native")));
    }

    // ------------------------------------------------------------------
    // Concurrency: one extractor at a time, and never a fight
    // ------------------------------------------------------------------

    @Test
    void anotherProcessHoldingTheLockIsReportedNotFought() throws Exception {
        bundle(elfImage(0x3E, true));

        var lockFile = home.resolve("cache").resolve("native").resolve("." + PLATFORM + "-bundled.lock");
        Files.createDirectories(lockFile.getParent());
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock held = channel.tryLock()) {
            assertNotNull(held, "the test itself must hold the lock it is testing against");

            var result = extract().orElseThrow();

            assertEquals(NativeDistributionManager.Outcome.LOCKED, result.outcome());
            assertTrue(result.detail().contains("another process"), result.detail());
            assertFalse(Files.exists(home.resolve("native").resolve(PLATFORM)),
                    "a locked pass must not install alongside the process that holds the lock");
        }
    }

    @Test
    void onlyTheRunningPlatformsResourcesAreEverOpened() throws Exception {
        bundle(elfImage(0x3E, true));

        assertTrue(extract().isPresent());

        assertFalse(opened.isEmpty());
        for (var path : opened) {
            assertTrue(path.startsWith(NativeBundledExtractor.RESOURCE_PREFIX + PLATFORM + "/"),
                    "extractor opened a resource outside this platform's directory: " + path);
        }
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private NativeConfig config() {
        return new NativeConfig(true, true, true, false, "");
    }

    private Optional<NativeDistributionManager.Result> extract() {
        return NativeBundledExtractor.tryExtract(home, config(), PLATFORM, this::open);
    }

    private Path installedLibrary() {
        return home.resolve("native").resolve(PLATFORM).resolve(MODULE).resolve(LIBRARY);
    }

    private String stagingName() {
        return "tmp-" + PLATFORM;
    }

    private String manifestPath() {
        return NativeBundledExtractor.RESOURCE_PREFIX + PLATFORM + "/manifest.json";
    }

    private String libraryPath(String module, String library) {
        return NativeBundledExtractor.RESOURCE_PREFIX + PLATFORM + "/" + module + "/" + library;
    }

    /** Puts a manifest and its library into the fake JAR contents. */
    private void bundle(byte[] library) throws Exception {
        bundle(library, manifest -> manifest);
    }

    /** As {@link #bundle(byte[])}, with a last-minute edit of the manifest text. */
    private void bundle(byte[] library, java.util.function.UnaryOperator<String> edit) throws Exception {
        resources.clear();
        opened.clear();
        var manifest = edit.apply(manifestJson(sha256(library)));
        resources.put(manifestPath(), manifest.getBytes(StandardCharsets.UTF_8));
        resources.put(libraryPath(MODULE, LIBRARY), library);
    }

    private java.io.InputStream open(String path) throws IOException {
        opened.add(path);
        var data = resources.get(path);
        return data == null ? null : new ByteArrayInputStream(data);
    }

    /** The manifest this build's staging task writes, in miniature. */
    private static String manifestJson(String librarySha) {
        return manifestJson(librarySha, MODULE, LIBRARY);
    }

    private static String manifestJson(String librarySha, String moduleName, String libraryName) {
        return """
                {
                  "schemaVersion": 1,
                  "kind": "veltis-local-native-bundle",
                  "platform": "%s",
                  "os": "Linux",
                  "architecture": "x86_64",
                  "abiVersion": 1,
                  "modules": [
                    {
                      "name": "%s",
                      "library": "%s",
                      "abiVersion": 1,
                      "sha256": "%s",
                      "sizeBytes": 64
                    }
                  ]
                }
                """.formatted(PLATFORM, moduleName, libraryName, librarySha);
    }

    private static String elfSha() {
        return sha256(elfImage(0x3E, true));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** The same 64-byte little-endian x86_64 ELF header {@link NativeLoaderTest} probes. */
    private static byte[] elfImage(int machine, boolean littleEndian) {
        var bytes = new byte[64];
        bytes[0] = 0x7F;
        bytes[1] = 'E';
        bytes[2] = 'L';
        bytes[3] = 'F';
        bytes[4] = 2;
        bytes[5] = (byte) (littleEndian ? 1 : 2);
        if (littleEndian) {
            putLe16(bytes, 18, machine);
        } else {
            putBe16(bytes, 18, machine);
        }
        return bytes;
    }

    /** A minimal MZ + PE header naming {@code machine}, enough for checkBinary. */
    private static byte[] peImage(int machine) {
        var bytes = new byte[0x80];
        bytes[0] = 'M';
        bytes[1] = 'Z';
        putLe32(bytes, 0x3C, 0x40);
        bytes[0x40] = 'P';
        bytes[0x41] = 'E';
        putLe16(bytes, 0x44, machine);
        return bytes;
    }

    private static void putLe16(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) value;
        bytes[offset + 1] = (byte) (value >>> 8);
    }

    private static void putBe16(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 8);
        bytes[offset + 1] = (byte) value;
    }

    private static void putLe32(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) value;
        bytes[offset + 1] = (byte) (value >>> 8);
        bytes[offset + 2] = (byte) (value >>> 16);
        bytes[offset + 3] = (byte) (value >>> 24);
    }
}
