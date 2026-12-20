package org.veltismc.patchengine;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.veltismc.nativeengine.NativeLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The local-native-bundle feature, held to the build scripts that wire it and
 * to the jar that results.
 *
 * <p>Two halves. The first reads the three scripts that must agree — the root
 * policy (CI decided before the property is even parsed), the launcher's
 * conditional dependency and exclusion, the native module's staging task —
 * because a disagreement between them is invisible at runtime until a CI run
 * ships binaries or a developer's jar ships none.
 *
 * <p>The second reads the packaged jar itself, which is the only witness that
 * counts: when this build bundles, every staged library is inside with a
 * manifest whose platform is the running host's key, whose ABI is the one the
 * loader will demand, and whose SHA-256 describes the very bytes in the jar;
 * when it does not — CI, or {@code -PveltisLocalNativeBundle=false} — the jar
 * carries no {@code META-INF/veltis/native/} entry at all, even if an earlier
 * local build left staged files behind.
 */
class LocalNativeBundlePackagingTest {

    private static final String NATIVE_PREFIX = "META-INF/veltis/native/";
    private static final String DISTRIBUTION_ARTIFACT = "veltis.jar";

    /** Walks up from the test JVM's working directory to the repository root. */
    private static final Path REPO = findRepo();

    private static Path findRepo() {
        var candidate = Path.of("").toAbsolutePath().normalize();
        while (candidate != null && !Files.isRegularFile(candidate.resolve("settings.gradle.kts"))) {
            candidate = candidate.getParent();
        }
        if (candidate == null) {
            throw new IllegalStateException("cannot find the repository root above "
                    + Path.of("").toAbsolutePath());
        }
        return candidate;
    }

    private static String read(String relativePath) {
        try {
            return Files.readString(REPO.resolve(relativePath), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + relativePath, e);
        }
    }

    /** A build script with its {@code //} comments stripped, so prose is never read as code. */
    private static String withoutComments(String script) {
        var code = new StringBuilder();
        for (var line : script.split("\n", -1)) {
            var comment = line.indexOf("//");
            var kept = (comment < 0 ? line : line.substring(0, comment)).strip();
            if (!kept.isEmpty()) {
                code.append(kept).append('\n');
            }
        }
        return code.toString();
    }

    /** Whether this build was asked to bundle host-native libraries (false on CI). */
    private static boolean bundlingActive() {
        return Boolean.parseBoolean(System.getProperty("veltis.localNativeBundle.active", "false"));
    }

    // ------------------------------------------------------------------
    // The wiring: one policy, three consumers, CI decided first
    // ------------------------------------------------------------------

    @Test
    void theRootDecidesCiBeforeItEverReadsTheProperty() {
        var root = withoutComments(read("build.gradle.kts"));

        var ciDeclaration = root.indexOf("val veltisIsCiEnvironment");
        assertTrue(ciDeclaration >= 0, "the root build must declare the CI decision");

        var propertyRead = root.indexOf("providers.gradleProperty(\"veltisLocalNativeBundle\")");
        assertTrue(propertyRead > ciDeclaration,
                "CI must be decided before the property is parsed, so a malformed"
                        + " -PveltisLocalNativeBundle value cannot fail a CI build");

        var guardedBranch = root.indexOf("if (veltisIsCiEnvironment) {", ciDeclaration);
        assertTrue(guardedBranch >= 0 && guardedBranch < propertyRead,
                "the property read must sit in the branch that is only reached"
                        + " when this is not a CI environment");

        assertTrue(root.contains("extra[\"veltisLocalNativeBundleActive\"]"),
                "the decision must be published for :launcher and :veltis-native to read");
    }

    @Test
    void theLauncherReadsTheSharedDecisionAndNeverDerivesItsOwn() {
        var launcher = withoutComments(read("launcher/build.gradle.kts"));

        assertTrue(launcher.contains("get(\"veltisLocalNativeBundleActive\")"),
                ":launcher must read the root script's decision");
        assertFalse(launcher.contains("System.getenv(\"CI\")"),
                ":launcher must not re-derive the CI answer; two answers is how"
                        + " the dependency and the exclusion disagree");

        var conditionalDependency = launcher.indexOf("if (localNativeBundleActive) {");
        assertTrue(conditionalDependency >= 0, "the staging dependency must be conditional");
        assertTrue(launcher.contains("dependsOn(\":veltis-native:stageLocalNativeBundle\")"),
                ":launcher must depend on the staging task when bundling is on");

        var conditionalExclusion = launcher.indexOf("if (!localNativeBundleActive) {");
        assertTrue(conditionalExclusion >= 0,
                "when bundling is off, the jar must actively exclude native entries");
        assertTrue(launcher.contains("exclude(\"META-INF/veltis/native/**\")"),
                "the exclusion must name the exact prefix the staging task writes");
    }

    @Test
    void theStagingTaskGuardsItselfAndNeverPackagesStaleBytes() {
        var nativeScript = withoutComments(read("native/build.gradle.kts"));

        assertTrue(nativeScript.contains("val stageLocalNativeBundle by tasks.registering"),
                "the staging task must be registered by name the launcher depends on");
        assertTrue(nativeScript.contains("dependsOn(buildNative)"),
                "staging must compile through the existing native task, not a second build system");
        assertTrue(nativeScript.contains("localNativeBundlePolicy.get(\"veltisIsCiEnvironment\")"),
                ":veltis-native must read the same root policy, not a private copy");
        assertTrue(nativeScript.contains("\"disabled: CI environment (CI=true or GITHUB_ACTIONS=true)\""),
                "a CI skip must be stated as disabled, with the reason");
        assertTrue(nativeScript.contains("bundleRoot.deleteRecursively()"),
                "the staging task must clear earlier staging first, so a failed"
                        + " or skipped run can never leave yesterday's binaries to package");
        assertTrue(nativeScript.contains("expected native library missing or empty after buildNative"),
                "a module declared in the build metadata but not produced must"
                        + " fail the build rather than ship an incomplete bundle");
    }

    // ------------------------------------------------------------------
    // The jar: inclusion, manifest, platform, ABI, checksums
    // ------------------------------------------------------------------

    @Test
    void theDistributableMatchesTheBundleDecision() throws Exception {
        var entries = distributableEntries();
        var nativeEntries = entries.stream().filter(e -> e.startsWith(NATIVE_PREFIX)).toList();
        var stagedRoot = REPO.resolve("build/generated-resources").resolve(NATIVE_PREFIX);
        var stagedManifests = listManifests(stagedRoot);

        if (!bundlingActive()) {
            assertEquals(List.of(), nativeEntries,
                    "a build that does not bundle (CI, or -PveltisLocalNativeBundle=false)"
                            + " must ship no native entries, even when an earlier local build"
                            + " left staged files in generated-resources");
            return;
        }

        if (stagedManifests.isEmpty()) {
            // Bundling was on but the toolchain skipped the compile (no CMake,
            // no compiler, unsupported or cross target): the jar must be
            // Java-only, and it must say so rather than ship nothing silently.
            assertEquals(List.of(), nativeEntries,
                    "nothing was staged, so nothing native may be in the jar");
            return;
        }

        assertEquals(1, stagedManifests.size(),
                "exactly one platform directory is staged for the host this jar was built on");
        var stagedManifest = stagedManifests.get(0);
        var manifestText = Files.readString(stagedManifest, StandardCharsets.UTF_8);
        var manifest = JsonParser.parseString(manifestText).getAsJsonObject();

        // --- the manifest describes this host and this loader ---
        assertEquals("veltis-local-native-bundle", manifest.get("kind").getAsString());
        var platform = manifest.get("platform").getAsString();
        assertEquals(NativeLoader.platformKey(), platform,
                "the bundle must target the platform the build host reports,"
                        + " which is the platform the runtime will detect");
        assertEquals(NativeLoader.EXPECTED_ABI_VERSION, manifest.get("abiVersion").getAsInt(),
                "the jar must carry the ABI version the loader demands");

        // --- every staged file is in the jar, byte for byte ---
        var stagedFiles = listFiles(stagedRoot);
        assertFalse(stagedFiles.isEmpty());
        var jarEntryBytes = distributableEntryBytes();
        for (var staged : stagedFiles) {
            var relative = NATIVE_PREFIX + stagedRoot.relativize(staged).toString().replace('\\', '/');
            assertTrue(jarEntryBytes.containsKey(relative),
                    "staged file missing from the jar: " + relative);
            assertEquals(sha256(Files.readAllBytes(staged)),
                    sha256(jarEntryBytes.get(relative)),
                    "jar entry differs from the staged file: " + relative);
        }

        // --- every module in the manifest is in the jar, with the recorded digest ---
        var modules = manifest.getAsJsonArray("modules");
        assertTrue(modules.size() > 0, "a bundled manifest must name at least one module");
        var expectedPrefix = NATIVE_PREFIX + platform + "/";
        for (var element : modules) {
            JsonObject module = element.getAsJsonObject();
            var name = module.get("name").getAsString();
            var library = module.get("library").getAsString();
            var sha = module.get("sha256").getAsString();
            assertEquals(NativeLoader.EXPECTED_ABI_VERSION, module.get("abiVersion").getAsInt(),
                    "module " + name + " must carry the loader's ABI version");

            var entry = expectedPrefix + name + "/" + library;
            var bytes = jarEntryBytes.get(entry);
            assertNotNull(bytes, "manifest module " + name + " is not packaged: " + entry);
            assertEquals(sha, sha256(bytes),
                    "the manifest digest must describe the bytes actually packaged in " + entry);
        }

        // --- and nothing else native snuck in ---
        for (var entry : nativeEntries) {
            // Zip directory entries ("META-INF/veltis/native/") carry no bytes;
            // only files can be for the wrong platform.
            if (entry.endsWith("/")) {
                continue;
            }
            assertTrue(entry.startsWith(expectedPrefix),
                    "the jar carries native entries for a platform other than "
                            + platform + ": " + entry);
        }
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static Path distributableJar() {
        var dir = REPO.resolve("build/distributions");
        var jar = dir.resolve(DISTRIBUTION_ARTIFACT);
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("the distributable has not been built: " + jar);
        }
        return jar;
    }

    private static List<String> distributableEntries() {
        try (var zip = new ZipFile(distributableJar().toFile())) {
            return zip.stream().map(e -> e.getName()).sorted().toList();
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + distributableJar(), e);
        }
    }

    /** Every jar entry name mapped to its bytes, so digests can be checked. */
    private static java.util.Map<String, byte[]> distributableEntryBytes() {
        var bytes = new java.util.HashMap<String, byte[]>();
        try (var zip = new ZipFile(distributableJar().toFile())) {
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                var entry = entries.nextElement();
                try (var in = zip.getInputStream(entry)) {
                    bytes.put(entry.getName(), in.readAllBytes());
                }
            }
            return bytes;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + distributableJar(), e);
        }
    }

    private static List<Path> listManifests(Path root) {
        var found = new ArrayList<Path>();
        if (!Files.isDirectory(root)) {
            return found;
        }
        try (var walk = Files.walk(root)) {
            walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().equals("manifest.json"))
                    .forEach(found::add);
        } catch (IOException e) {
            throw new IllegalStateException("cannot list " + root, e);
        }
        return found;
    }

    private static List<Path> listFiles(Path root) {
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).toList();
        } catch (IOException e) {
            throw new IllegalStateException("cannot list " + root, e);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
