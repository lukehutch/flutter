// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.embedding.engine;

import static io.flutter.Build.API_LEVELS;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;

@RunWith(AndroidJUnit4.class)
@Config(sdk = API_LEVELS.API_34)
public class FlutterLibraryLoaderTest {
  private static final String TEST_PACKAGE = "com.example.flutterapp";

  @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

  private static final class RecordingBridge implements FlutterLibraryLoader.NativeLibraryBridge {
    final List<String> loadLibraryCalls = new ArrayList<>();
    final List<String> loadPathCalls = new ArrayList<>();
    private final boolean is64Bit;
    private final String[] abis;
    UnsatisfiedLinkError loadLibraryError;
    final Map<String, UnsatisfiedLinkError> pathErrors = new HashMap<>();
    int failFirstNPathLoads = 0;

    RecordingBridge(boolean is64Bit, String... abis) {
      this.is64Bit = is64Bit;
      this.abis = abis;
    }

    @Override
    public void loadLibrary(@NonNull String libraryName) {
      loadLibraryCalls.add(libraryName);
      if (loadLibraryError != null) {
        throw loadLibraryError;
      }
    }

    @Override
    public void load(@NonNull String absolutePath) {
      loadPathCalls.add(absolutePath);
      if (failFirstNPathLoads > 0) {
        failFirstNPathLoads--;
        throw new UnsatisfiedLinkError("simulated transient dlopen failure: " + absolutePath);
      }
      UnsatisfiedLinkError err = pathErrors.get(absolutePath);
      if (err != null) {
        throw err;
      }
    }

    @Override
    public boolean is64BitProcess() {
      return is64Bit;
    }

    @NonNull
    @Override
    public String[] supportedAbis(boolean is64Bit) {
      return abis;
    }
  }

  private Context createMockContext(
      ApplicationInfo cachedAppInfo,
      ApplicationInfo freshAppInfo,
      PackageInfo packageInfo,
      File workaroundDir)
      throws Exception {
    Context context = mock(Context.class);
    PackageManager pm = mock(PackageManager.class);
    when(context.getPackageName()).thenReturn(TEST_PACKAGE);
    when(context.getPackageManager()).thenReturn(pm);
    when(context.getApplicationInfo()).thenReturn(cachedAppInfo);
    when(context.getDir("lib", Context.MODE_PRIVATE)).thenReturn(workaroundDir);

    if (Build.VERSION.SDK_INT >= API_LEVELS.API_33) {
      when(pm.getApplicationInfo(eq(TEST_PACKAGE), any(PackageManager.ApplicationInfoFlags.class)))
          .thenReturn(freshAppInfo);
      when(pm.getPackageInfo(eq(TEST_PACKAGE), any(PackageManager.PackageInfoFlags.class)))
          .thenReturn(packageInfo);
    } else {
      stubLegacyPackageManager(pm, freshAppInfo, packageInfo);
    }
    return context;
  }

  @SuppressWarnings("deprecation")
  private static void stubLegacyPackageManager(
      PackageManager pm, ApplicationInfo freshAppInfo, PackageInfo packageInfo) throws Exception {
    when(pm.getApplicationInfo(TEST_PACKAGE, 0)).thenReturn(freshAppInfo);
    when(pm.getPackageInfo(TEST_PACKAGE, 0)).thenReturn(packageInfo);
  }

  private static PackageInfo createPackageInfo(long versionCode, long lastUpdateTime) {
    PackageInfo info = new PackageInfo();
    info.packageName = TEST_PACKAGE;
    info.lastUpdateTime = lastUpdateTime;
    if (Build.VERSION.SDK_INT >= API_LEVELS.API_28) {
      info.setLongVersionCode(versionCode);
    } else {
      setLegacyVersionCode(info, (int) versionCode);
    }
    return info;
  }

  @SuppressWarnings("deprecation")
  private static void setLegacyVersionCode(PackageInfo info, int versionCode) {
    info.versionCode = versionCode;
  }

  private File createApkWithEntry(String fileName, String entryPath, byte[] data, int method)
      throws IOException {
    return createApkWithEntries(fileName, Collections.singletonMap(entryPath, data), method);
  }

  private File createApkWithEntries(String fileName, Map<String, byte[]> entries, int method)
      throws IOException {
    File apk = tempFolder.newFile(fileName);
    try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apk))) {
      for (Map.Entry<String, byte[]> item : entries.entrySet()) {
        ZipEntry entry = new ZipEntry(item.getKey());
        byte[] content = item.getValue();
        entry.setMethod(method);
        if (method == ZipEntry.STORED) {
          entry.setSize(content.length);
          entry.setCompressedSize(content.length);
          CRC32 crc = new CRC32();
          crc.update(content);
          entry.setCrc(crc.getValue());
        }
        zos.putNextEntry(entry);
        zos.write(content);
        zos.closeEntry();
      }
    }
    return apk;
  }

  @Test
  public void loadLibrary_succeedsOnFastPathWithoutTouchingContext() {
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");

    FlutterLibraryLoader.loadLibrary(/*context=*/ null, bridge);

    assertEquals(Collections.singletonList("flutter"), bridge.loadLibraryCalls);
    assertTrue(bridge.loadPathCalls.isEmpty());
  }

  @Test
  public void loadLibrary_rethrowsPrimaryErrorWhenContextIsNull() {
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    UnsatisfiedLinkError primary = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");
    bridge.loadLibraryError = primary;

    UnsatisfiedLinkError thrown =
        assertThrows(
            UnsatisfiedLinkError.class, () -> FlutterLibraryLoader.loadLibrary(null, bridge));
    assertSame(primary, thrown);
  }

  @Test
  public void loadLibrary_fallsBackToFreshNativeLibraryDir() throws Exception {
    File freshNativeDir = tempFolder.newFolder("fresh_native");
    File freshLib = new File(freshNativeDir, "libflutter.so");
    Files.write(freshLib.toPath(), "fake-elf".getBytes(StandardCharsets.UTF_8));

    ApplicationInfo cached = new ApplicationInfo();
    cached.nativeLibraryDir =
        new File(tempFolder.getRoot(), "deleted_old_native").getAbsolutePath();
    ApplicationInfo fresh = new ApplicationInfo();
    fresh.nativeLibraryDir = freshNativeDir.getAbsolutePath();

    Context ctx =
        createMockContext(
            cached, fresh, createPackageInfo(10, 1000L), tempFolder.newFolder("app_lib"));
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    bridge.loadLibraryError =
        new UnsatisfiedLinkError("dlopen failed: library \"libflutter.so\" not found");

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    assertEquals(Collections.singletonList(freshLib.getAbsolutePath()), bridge.loadPathCalls);
  }

  @Test
  public void loadLibrary_loadsDirectlyFromFreshStoredSplitApkAfterDontKillMove() throws Exception {
    byte[] payload = "arm64-flutter-binary".getBytes(StandardCharsets.UTF_8);
    File baseApk = createApkWithEntries("base.apk", Collections.emptyMap(), ZipEntry.STORED);
    File freshSplitApk =
        createApkWithEntry(
            "split_config.arm64_v8a.apk", "lib/arm64-v8a/libflutter.so", payload, ZipEntry.STORED);

    // Simulate INSTALL_DONT_KILL_APP: cached ApplicationInfo still points to deleted old paths.
    ApplicationInfo cached = new ApplicationInfo();
    cached.sourceDir = new File(tempFolder.getRoot(), "deleted_old/base.apk").getAbsolutePath();
    cached.splitSourceDirs =
        new String[] {
          new File(tempFolder.getRoot(), "deleted_old/split_config.arm64_v8a.apk").getAbsolutePath()
        };

    ApplicationInfo fresh = new ApplicationInfo();
    fresh.sourceDir = baseApk.getAbsolutePath();
    fresh.splitSourceDirs = new String[] {freshSplitApk.getAbsolutePath()};

    File workaroundDir = tempFolder.newFolder("app_lib");
    Context ctx = createMockContext(cached, fresh, createPackageInfo(42, 2000L), workaroundDir);
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    bridge.loadLibraryError =
        new UnsatisfiedLinkError(
            "dlopen failed: library \"/data/app/~~old/split_config.arm64_v8a.apk!/lib/arm64-v8a/libflutter.so\" not found");

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    String expectedPath = freshSplitApk.getAbsolutePath() + "!/lib/arm64-v8a/libflutter.so";
    assertEquals(Collections.singletonList(expectedPath), bridge.loadPathCalls);
    // Direct mmap load should not extract anything to app_lib.
    File[] extractedFiles = workaroundDir.listFiles();
    assertNotNull(extractedFiles);
    assertEquals(0, extractedFiles.length);
  }

  @Test
  public void loadLibrary_filtersAbisByProcessBitness_prefers32BitIn32BitProcess()
      throws Exception {
    Map<String, byte[]> entries = new HashMap<>();
    entries.put("lib/arm64-v8a/libflutter.so", "64bit-elf".getBytes(StandardCharsets.UTF_8));
    entries.put("lib/armeabi-v7a/libflutter.so", "32bit-elf".getBytes(StandardCharsets.UTF_8));
    File universalApk = createApkWithEntries("universal.apk", entries, ZipEntry.STORED);

    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = universalApk.getAbsolutePath();

    Context ctx =
        createMockContext(
            appInfo, appInfo, createPackageInfo(1, 100L), tempFolder.newFolder("app_lib"));
    RecordingBridge bridge = new RecordingBridge(/*is64Bit=*/ false, "armeabi-v7a", "armeabi");
    bridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    assertEquals(
        Collections.singletonList(
            universalApk.getAbsolutePath() + "!/lib/armeabi-v7a/libflutter.so"),
        bridge.loadPathCalls);
  }

  @Test
  public void loadLibrary_doesNotLoad64BitLibraryIn32BitProcess() throws Exception {
    File apkOnly64 =
        createApkWithEntry(
            "arm64_only.apk",
            "lib/arm64-v8a/libflutter.so",
            "64bit-elf".getBytes(StandardCharsets.UTF_8),
            ZipEntry.STORED);

    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = apkOnly64.getAbsolutePath();

    Context ctx =
        createMockContext(
            appInfo, appInfo, createPackageInfo(1, 100L), tempFolder.newFolder("app_lib"));
    RecordingBridge bridge = new RecordingBridge(/*is64Bit=*/ false, "armeabi-v7a");
    UnsatisfiedLinkError primary = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");
    bridge.loadLibraryError = primary;

    UnsatisfiedLinkError thrown =
        assertThrows(
            UnsatisfiedLinkError.class, () -> FlutterLibraryLoader.loadLibrary(ctx, bridge));
    assertTrue(bridge.loadPathCalls.isEmpty());
    assertSame(primary, thrown.getCause());
    assertTrue(thrown.getMessage().contains("availableApkAbis=[arm64-v8a]"));
  }

  @Test
  public void loadLibrary_respectsAbiPreferenceOrder() throws Exception {
    Map<String, byte[]> entries = new HashMap<>();
    entries.put("lib/arm64-v8a/libflutter.so", "arm64-elf".getBytes(StandardCharsets.UTF_8));
    entries.put("lib/x86_64/libflutter.so", "x86_64-elf".getBytes(StandardCharsets.UTF_8));
    File multiApk = createApkWithEntries("multi.apk", entries, ZipEntry.STORED);

    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = multiApk.getAbsolutePath();

    Context ctx =
        createMockContext(
            appInfo, appInfo, createPackageInfo(1, 100L), tempFolder.newFolder("app_lib"));
    RecordingBridge bridge = new RecordingBridge(/*is64Bit=*/ true, "x86_64", "arm64-v8a");
    bridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    assertEquals(
        Collections.singletonList(multiApk.getAbsolutePath() + "!/lib/x86_64/libflutter.so"),
        bridge.loadPathCalls);
  }

  @Test
  public void loadLibrary_extractsDeflatedLibraryReadOnlyAndCleansUpStaleFiles() throws Exception {
    byte[] payload = "compressed-flutter-elf-bytes".getBytes(StandardCharsets.UTF_8);
    File compressedApk =
        createApkWithEntry(
            "compressed.apk", "lib/arm64-v8a/libflutter.so", payload, ZipEntry.DEFLATED);

    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = compressedApk.getAbsolutePath();

    File workaroundDir = tempFolder.newFolder("app_lib");
    // Pre-existing legacy unversioned ReLinker file, stale versioned file, and unrelated SDK file.
    File legacyFile = new File(workaroundDir, "libflutter.so");
    File staleVersionFile = new File(workaroundDir, "libflutter.so.1_0_old_arm64-v8a");
    File unrelatedSdkFile = new File(workaroundDir, "libother_sdk.so");
    Files.write(legacyFile.toPath(), "old".getBytes(StandardCharsets.UTF_8));
    Files.write(staleVersionFile.toPath(), "stale".getBytes(StandardCharsets.UTF_8));
    Files.write(unrelatedSdkFile.toPath(), "keep".getBytes(StandardCharsets.UTF_8));

    Context ctx = createMockContext(appInfo, appInfo, createPackageInfo(99, 5555L), workaroundDir);
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    bridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    assertEquals(1, bridge.loadPathCalls.size());
    File extracted = new File(bridge.loadPathCalls.get(0));
    assertTrue(extracted.isFile());
    assertEquals(workaroundDir, extracted.getParentFile());
    assertTrue(extracted.getName().startsWith("libflutter.so.99_5555_"));
    assertTrue(extracted.getName().endsWith("_arm64-v8a"));
    // Verify extracted bytes match and file is read-only (Android 17 Safer DCL compliant).
    assertArrayEquals(payload, Files.readAllBytes(extracted.toPath()));
    assertFalse("Extracted library must be read-only", extracted.canWrite());
    // Stale Flutter files cleaned up; unrelated third-party library untouched.
    assertFalse(legacyFile.exists());
    assertFalse(staleVersionFile.exists());
    assertTrue(unrelatedSdkFile.exists());
  }

  @Test
  public void loadLibrary_fallsBackToReadOnlyExtractionWhenDirectApkLoadFails() throws Exception {
    byte[] payload = "unaligned-stored-elf".getBytes(StandardCharsets.UTF_8);
    File apk =
        createApkWithEntry(
            "unaligned.apk", "lib/arm64-v8a/libflutter.so", payload, ZipEntry.STORED);

    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = apk.getAbsolutePath();

    File workaroundDir = tempFolder.newFolder("app_lib");
    Context ctx = createMockContext(appInfo, appInfo, createPackageInfo(7, 700L), workaroundDir);
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    bridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");
    String directPath = apk.getAbsolutePath() + "!/lib/arm64-v8a/libflutter.so";
    bridge.pathErrors.put(directPath, new UnsatisfiedLinkError("zip alignment failure"));

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    assertEquals(2, bridge.loadPathCalls.size());
    assertEquals(directPath, bridge.loadPathCalls.get(0));
    File extracted = new File(bridge.loadPathCalls.get(1));
    assertTrue(extracted.isFile());
    assertFalse(extracted.canWrite());
    assertArrayEquals(payload, Files.readAllBytes(extracted.toPath()));
  }

  @Test
  public void loadLibrary_reusesCachedExtractionAndRecoversFromCorruptCache() throws Exception {
    byte[] payload = "valid-flutter-so-payload".getBytes(StandardCharsets.UTF_8);
    File apk =
        createApkWithEntry("app.apk", "lib/arm64-v8a/libflutter.so", payload, ZipEntry.DEFLATED);
    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = apk.getAbsolutePath();

    File workaroundDir = tempFolder.newFolder("app_lib");
    Context ctx = createMockContext(appInfo, appInfo, createPackageInfo(12, 3456L), workaroundDir);

    // First load extracts the library.
    RecordingBridge firstBridge = new RecordingBridge(true, "arm64-v8a");
    firstBridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");
    FlutterLibraryLoader.loadLibrary(ctx, firstBridge);
    assertEquals(1, firstBridge.loadPathCalls.size());
    File extracted = new File(firstBridge.loadPathCalls.get(0));
    assertTrue(extracted.isFile());

    // Simulate a cached file whose dlopen fails once (e.g. corrupt on disk); loader should delete,
    // re-extract freshly, and succeed on the retry.
    RecordingBridge recoveryBridge = new RecordingBridge(true, "arm64-v8a");
    recoveryBridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");
    recoveryBridge.failFirstNPathLoads = 1;
    FlutterLibraryLoader.loadLibrary(ctx, recoveryBridge);

    assertEquals(2, recoveryBridge.loadPathCalls.size());
    assertEquals(extracted.getAbsolutePath(), recoveryBridge.loadPathCalls.get(0));
    assertEquals(extracted.getAbsolutePath(), recoveryBridge.loadPathCalls.get(1));
    assertArrayEquals(payload, Files.readAllBytes(extracted.toPath()));
    assertFalse(extracted.canWrite());
  }

  @Test
  public void loadLibrary_rejectsEmptyEntryAndLeavesNoTempFiles() throws Exception {
    File emptyEntryApk =
        createApkWithEntry(
            "empty_so.apk", "lib/arm64-v8a/libflutter.so", new byte[0], ZipEntry.DEFLATED);
    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = emptyEntryApk.getAbsolutePath();

    File workaroundDir = tempFolder.newFolder("app_lib");
    Context ctx = createMockContext(appInfo, appInfo, createPackageInfo(1, 1L), workaroundDir);
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    bridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");

    assertThrows(UnsatisfiedLinkError.class, () -> FlutterLibraryLoader.loadLibrary(ctx, bridge));
    File[] leftover = workaroundDir.listFiles();
    assertNotNull(leftover);
    assertEquals("No empty or temporary files should remain", 0, leftover.length);
  }

  @Test
  @Config(sdk = API_LEVELS.API_31)
  public void loadLibrary_worksOnLegacyApiAndReportsMissingOrCorruptApks() throws Exception {
    File baseApkNoLibs = createApkWithEntries("base.apk", Collections.emptyMap(), ZipEntry.STORED);
    File corruptSplit = tempFolder.newFile("corrupt.apk");
    Files.write(corruptSplit.toPath(), "not-a-zip".getBytes(StandardCharsets.UTF_8));

    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = baseApkNoLibs.getAbsolutePath();
    appInfo.splitSourceDirs = new String[] {corruptSplit.getAbsolutePath()};

    Context ctx =
        createMockContext(
            appInfo, appInfo, createPackageInfo(5, 500L), tempFolder.newFolder("app_lib"));
    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    UnsatisfiedLinkError primary =
        new UnsatisfiedLinkError("dlopen failed: library \"libflutter.so\" not found");
    bridge.loadLibraryError = primary;

    UnsatisfiedLinkError thrown =
        assertThrows(
            UnsatisfiedLinkError.class, () -> FlutterLibraryLoader.loadLibrary(ctx, bridge));
    assertSame(primary, thrown.getCause());
    assertTrue(thrown.getMessage().contains(primary.getMessage()));
    assertTrue(thrown.getMessage().contains("availableApkAbis=[]"));
    assertTrue(thrown.getMessage().contains("unreadable APK(" + corruptSplit.getAbsolutePath()));
  }

  @Test
  @Config(sdk = API_LEVELS.API_26)
  public void loadLibrary_extractsVersionedLibraryOnApi26() throws Exception {
    byte[] payload = "api26-flutter-so".getBytes(StandardCharsets.UTF_8);
    File apk =
        createApkWithEntry(
            "api26.apk", "lib/armeabi-v7a/libflutter.so", payload, ZipEntry.DEFLATED);
    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = apk.getAbsolutePath();

    File workaroundDir = tempFolder.newFolder("app_lib");
    Context ctx = createMockContext(appInfo, appInfo, createPackageInfo(26, 2600L), workaroundDir);
    RecordingBridge bridge = new RecordingBridge(/*is64Bit=*/ false, "armeabi-v7a");
    bridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    assertEquals(1, bridge.loadPathCalls.size());
    File extracted = new File(bridge.loadPathCalls.get(0));
    assertTrue(extracted.getName().startsWith("libflutter.so.26_2600_"));
    assertTrue(extracted.getName().endsWith("_armeabi-v7a"));
    assertFalse(extracted.canWrite());
  }

  @Test
  public void loadLibrary_handlesNullPackageManagerGracefully() throws Exception {
    byte[] payload = "fallback-unknown-version".getBytes(StandardCharsets.UTF_8);
    File apk =
        createApkWithEntry(
            "noversion.apk", "lib/arm64-v8a/libflutter.so", payload, ZipEntry.DEFLATED);
    ApplicationInfo appInfo = new ApplicationInfo();
    appInfo.sourceDir = apk.getAbsolutePath();

    Context ctx = mock(Context.class);
    when(ctx.getPackageName()).thenReturn(TEST_PACKAGE);
    when(ctx.getPackageManager()).thenReturn(null);
    when(ctx.getApplicationInfo()).thenReturn(appInfo);
    File workaroundDir = tempFolder.newFolder("app_lib");
    when(ctx.getDir("lib", Context.MODE_PRIVATE)).thenReturn(workaroundDir);

    RecordingBridge bridge = new RecordingBridge(true, "arm64-v8a");
    bridge.loadLibraryError = new UnsatisfiedLinkError("couldn't find \"libflutter.so\"");

    FlutterLibraryLoader.loadLibrary(ctx, bridge);

    assertEquals(1, bridge.loadPathCalls.size());
    File extracted = new File(bridge.loadPathCalls.get(0));
    assertTrue(extracted.getName().startsWith("libflutter.so.unknown_"));
    assertFalse(extracted.canWrite());
  }
}
