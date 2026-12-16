// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.embedding.engine;

import static io.flutter.Build.API_LEVELS;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import io.flutter.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads {@code libflutter.so} with resilient fallbacks when {@link System#loadLibrary(String)}
 * fails.
 *
 * <p>Fallback order:
 *
 * <ol>
 *   <li>Standard {@code System.loadLibrary("flutter")} fast path.
 *   <li>Direct {@code System.load} from the fresh {@link ApplicationInfo#nativeLibraryDir}.
 *   <li>Direct read-only {@code System.load} from {@code <apk>!/lib/<abi>/libflutter.so} for
 *       uncompressed ({@link ZipEntry#STORED}) APK entries, using fresh {@link PackageManager}
 *       metadata to recover from split-APK directory moves (e.g. {@code INSTALL_DONT_KILL_APP}).
 *   <li>Versioned, atomic, read-only extraction into {@code app_lib}, compatible with Android 17
 *       (API 37+) safer dynamic code loading requirements.
 * </ol>
 *
 * <p>Only ABIs matching the current process bitness ({@link Process#is64Bit()}) are considered.
 */
final class FlutterLibraryLoader {
  private static final String TAG = "FlutterLibraryLoader";
  private static final String FLUTTER_LIBRARY_NAME = "flutter";
  private static final String FLUTTER_LIBRARY_FILE_NAME = "libflutter.so";
  private static final String WORKAROUND_LIB_DIR = "lib";
  private static final int COPY_BUFFER_SIZE = 8192;

  private static final String[] KNOWN_ANDROID_ABIS = {
    "arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86", "riscv64"
  };

  private static final Set<String> KNOWN_64_BIT_ABIS =
      new LinkedHashSet<>(Arrays.asList("arm64-v8a", "x86_64", "riscv64", "mips64"));

  private static final Object LOAD_LOCK = new Object();

  @VisibleForTesting
  interface NativeLibraryBridge {
    void loadLibrary(@NonNull String libraryName);

    void load(@NonNull String absolutePath);

    boolean is64BitProcess();

    @NonNull
    String[] supportedAbis(boolean is64Bit);
  }

  private static final NativeLibraryBridge DEFAULT_BRIDGE =
      new NativeLibraryBridge() {
        @Override
        public void loadLibrary(@NonNull String libraryName) {
          System.loadLibrary(libraryName);
        }

        @Override
        public void load(@NonNull String absolutePath) {
          System.load(absolutePath);
        }

        @Override
        public boolean is64BitProcess() {
          return Process.is64Bit();
        }

        @NonNull
        @Override
        public String[] supportedAbis(boolean is64Bit) {
          String[] abis = is64Bit ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
          if (abis != null && abis.length > 0) {
            return abis;
          }
          // Defensive fallback if bitness-specific ABI arrays are empty on a non-standard build.
          String[] allAbis = Build.SUPPORTED_ABIS;
          if (allAbis == null) {
            return new String[0];
          }
          List<String> filtered = new ArrayList<>();
          for (String abi : allAbis) {
            if (abi != null && KNOWN_64_BIT_ABIS.contains(abi) == is64Bit) {
              filtered.add(abi);
            }
          }
          return filtered.toArray(new String[0]);
        }
      };

  private static final class ApkLibraryMatch {
    final File apkFile;
    final String abi;
    final boolean isStored;
    final long uncompressedSize;

    ApkLibraryMatch(File apkFile, String abi, boolean isStored, long uncompressedSize) {
      this.apkFile = apkFile;
      this.abi = abi;
      this.isStored = isStored;
      this.uncompressedSize = uncompressedSize;
    }
  }

  private FlutterLibraryLoader() {}

  static void loadLibrary(@Nullable Context context) {
    loadLibrary(context, DEFAULT_BRIDGE);
  }

  @VisibleForTesting
  static void loadLibrary(@Nullable Context context, @NonNull NativeLibraryBridge bridge) {
    final UnsatisfiedLinkError primaryError;
    try {
      bridge.loadLibrary(FLUTTER_LIBRARY_NAME);
      return;
    } catch (UnsatisfiedLinkError e) {
      primaryError = e;
      Log.w(
          TAG,
          "System.loadLibrary(\"" + FLUTTER_LIBRARY_NAME + "\") failed; attempting fallback load.",
          e);
    }

    if (context == null) {
      throw primaryError;
    }

    synchronized (LOAD_LOCK) {
      loadLibraryFallback(context, bridge, primaryError);
    }
  }

  private static void loadLibraryFallback(
      @NonNull Context context,
      @NonNull NativeLibraryBridge bridge,
      @NonNull UnsatisfiedLinkError primaryError) {
    ApplicationInfo freshAppInfo = getFreshApplicationInfo(context);
    ApplicationInfo cachedAppInfo = context.getApplicationInfo();

    boolean is64Bit = bridge.is64BitProcess();
    String[] compatibleAbis = bridge.supportedAbis(is64Bit);
    List<String> attemptErrors = new ArrayList<>();

    // 1. Try loading directly from fresh (then cached) nativeLibraryDir.
    Set<String> nativeLibDirs = new LinkedHashSet<>();
    addIfNonEmpty(nativeLibDirs, freshAppInfo != null ? freshAppInfo.nativeLibraryDir : null);
    addIfNonEmpty(nativeLibDirs, cachedAppInfo != null ? cachedAppInfo.nativeLibraryDir : null);
    for (String nativeLibDir : nativeLibDirs) {
      File nativeLibFile = new File(nativeLibDir, FLUTTER_LIBRARY_FILE_NAME);
      if (!nativeLibFile.isFile()) {
        continue;
      }
      try {
        bridge.load(nativeLibFile.getAbsolutePath());
        return;
      } catch (UnsatisfiedLinkError e) {
        attemptErrors.add("nativeLibraryDir(" + nativeLibFile.getAbsolutePath() + "): " + e);
      }
    }

    // 2. Inspect fresh (then cached) split and base APKs once for compatible library entries.
    Set<String> apkPaths = collectApkPaths(freshAppInfo, cachedAppInfo);
    Map<String, ApkLibraryMatch> matchesByAbi = new LinkedHashMap<>();
    Set<String> availableApkAbis = new LinkedHashSet<>();

    for (String apkPath : apkPaths) {
      File apkFile = new File(apkPath);
      if (!apkFile.isFile()) {
        attemptErrors.add("missing APK: " + apkPath);
        continue;
      }
      try (ZipFile zipFile = new ZipFile(apkFile)) {
        boolean foundCompatible = false;
        for (String abi : compatibleAbis) {
          if (abi == null || abi.isEmpty()) {
            continue;
          }
          ZipEntry entry = zipFile.getEntry(entryPathForAbi(abi));
          if (entry != null) {
            foundCompatible = true;
            availableApkAbis.add(abi);
            if (!matchesByAbi.containsKey(abi)) {
              matchesByAbi.put(
                  abi,
                  new ApkLibraryMatch(
                      apkFile, abi, entry.getMethod() == ZipEntry.STORED, entry.getSize()));
            }
          }
        }
        if (!foundCompatible) {
          // Record any incompatible ABIs present in this APK for diagnostics if all loads fail.
          for (String knownAbi : KNOWN_ANDROID_ABIS) {
            if (zipFile.getEntry(entryPathForAbi(knownAbi)) != null) {
              availableApkAbis.add(knownAbi);
            }
          }
        }
      } catch (IOException e) {
        attemptErrors.add("unreadable APK(" + apkPath + "): " + e.getMessage());
      }
    }

    // 3. Try direct read-only mmap loading (<apk>!/lib/<abi>/libflutter.so) for STORED entries.
    for (String abi : compatibleAbis) {
      ApkLibraryMatch match = matchesByAbi.get(abi);
      if (match == null || !match.isStored) {
        continue;
      }
      String apkLibPath = match.apkFile.getAbsolutePath() + "!/" + entryPathForAbi(abi);
      try {
        bridge.load(apkLibPath);
        return;
      } catch (UnsatisfiedLinkError e) {
        attemptErrors.add("apkDirect(" + apkLibPath + "): " + e.getMessage());
      }
    }

    // 4. Fall back to versioned, atomic, read-only extraction into app_lib.
    File workaroundDir = context.getDir(WORKAROUND_LIB_DIR, Context.MODE_PRIVATE);
    if (workaroundDir != null) {
      String versionPrefix = getPackageVersionKey(context);
      for (String abi : compatibleAbis) {
        ApkLibraryMatch match = matchesByAbi.get(abi);
        if (match == null) {
          continue;
        }
        String fileName = buildExtractedFileName(versionPrefix, match.apkFile, abi);
        File destFile = new File(workaroundDir, fileName);

        // Reuse an intact, read-only cached extraction for this exact package version & APK.
        if (isValidCachedExtraction(destFile, match.uncompressedSize) && ensureReadOnly(destFile)) {
          try {
            bridge.load(destFile.getAbsolutePath());
            cleanupStaleFiles(workaroundDir, destFile);
            return;
          } catch (UnsatisfiedLinkError e) {
            attemptErrors.add(
                "cachedExtract(" + destFile.getAbsolutePath() + "): " + e.getMessage());
            // Delete the failed cached file and retry once with a fresh extraction below.
            if (!destFile.delete()) {
              Log.w(TAG, "Failed to delete unusable cached library: " + destFile.getAbsolutePath());
            }
          }
        }

        try {
          extractLibraryAtomically(match, workaroundDir, destFile);
          cleanupStaleFiles(workaroundDir, destFile);
          bridge.load(destFile.getAbsolutePath());
          return;
        } catch (IOException e) {
          attemptErrors.add(
              "extract("
                  + match.apkFile.getAbsolutePath()
                  + "!/"
                  + entryPathForAbi(abi)
                  + "): "
                  + e.getMessage());
        } catch (UnsatisfiedLinkError e) {
          attemptErrors.add("extractedLoad(" + destFile.getAbsolutePath() + "): " + e.getMessage());
          if (!destFile.delete()) {
            Log.w(
                TAG,
                "Failed to delete unloadable extracted library: " + destFile.getAbsolutePath());
          }
        }
      }
    } else {
      attemptErrors.add("workaround lib directory unavailable");
    }

    StringBuilder message = new StringBuilder();
    if (primaryError.getMessage() != null && !primaryError.getMessage().isEmpty()) {
      message.append(primaryError.getMessage());
    } else {
      message.append("Failed to load ").append(FLUTTER_LIBRARY_FILE_NAME);
    }
    message
        .append(" [FlutterLibraryLoader: is64Bit=")
        .append(is64Bit)
        .append(", compatibleAbis=")
        .append(Arrays.toString(compatibleAbis))
        .append(", availableApkAbis=")
        .append(availableApkAbis)
        .append(", attempts=")
        .append(attemptErrors)
        .append("]");

    UnsatisfiedLinkError finalError = new UnsatisfiedLinkError(message.toString());
    finalError.initCause(primaryError);
    throw finalError;
  }

  private static String entryPathForAbi(@NonNull String abi) {
    return "lib/" + abi + "/" + FLUTTER_LIBRARY_FILE_NAME;
  }

  private static boolean isValidCachedExtraction(@NonNull File destFile, long expectedSize) {
    if (!destFile.isFile()) {
      return false;
    }
    long length = destFile.length();
    if (length <= 0) {
      return false;
    }
    return expectedSize < 0 || length == expectedSize;
  }

  private static boolean ensureReadOnly(@NonNull File file) {
    file.setReadable(true, /*ownerOnly=*/ true);
    file.setExecutable(true, /*ownerOnly=*/ true);
    return file.setReadOnly();
  }

  private static void extractLibraryAtomically(
      @NonNull ApkLibraryMatch match, @NonNull File workaroundDir, @NonNull File destFile)
      throws IOException {
    if (!workaroundDir.exists() && !workaroundDir.mkdirs()) {
      throw new IOException("Failed to create workaround dir: " + workaroundDir.getAbsolutePath());
    }
    File tmpFile = File.createTempFile(FLUTTER_LIBRARY_FILE_NAME + ".", ".tmp", workaroundDir);
    boolean moved = false;
    try {
      long copiedBytes = 0;
      try (ZipFile zipFile = new ZipFile(match.apkFile)) {
        ZipEntry entry = zipFile.getEntry(entryPathForAbi(match.abi));
        if (entry == null) {
          throw new IOException(
              "Entry " + entryPathForAbi(match.abi) + " disappeared from " + match.apkFile);
        }
        try (InputStream in = zipFile.getInputStream(entry);
            FileOutputStream out = new FileOutputStream(tmpFile)) {
          byte[] buffer = new byte[COPY_BUFFER_SIZE];
          int bytesRead;
          while ((bytesRead = in.read(buffer)) != -1) {
            out.write(buffer, 0, bytesRead);
            copiedBytes += bytesRead;
          }
          out.flush();
        }
      }

      if (copiedBytes <= 0) {
        throw new IOException("Extracted empty library from " + match.apkFile.getAbsolutePath());
      }
      if (match.uncompressedSize >= 0 && copiedBytes != match.uncompressedSize) {
        throw new IOException(
            "Truncated library extraction: expected "
                + match.uncompressedSize
                + " bytes, copied "
                + copiedBytes);
      }

      // Mark read-only BEFORE moving into place and loading to satisfy Android 17 (API 37+)
      // safer dynamic code loading requirements. Never call setWritable(true).
      if (!ensureReadOnly(tmpFile)) {
        throw new IOException(
            "Failed to mark extracted library read-only: " + tmpFile.getAbsolutePath());
      }

      if (!tmpFile.renameTo(destFile)) {
        if (destFile.exists() && !destFile.delete()) {
          throw new IOException(
              "Failed to replace existing library file: " + destFile.getAbsolutePath());
        }
        if (!tmpFile.renameTo(destFile)) {
          throw new IOException(
              "Failed to move extracted library into place: " + destFile.getAbsolutePath());
        }
      }
      moved = true;
    } finally {
      if (!moved && tmpFile.exists() && !tmpFile.delete()) {
        Log.w(TAG, "Failed to delete temporary extraction file: " + tmpFile.getAbsolutePath());
      }
    }
  }

  private static void cleanupStaleFiles(@NonNull File workaroundDir, @NonNull File keepFile) {
    File[] files = workaroundDir.listFiles();
    if (files == null) {
      return;
    }
    String keepName = keepFile.getName();
    for (File file : files) {
      String name = file.getName();
      if (name.startsWith(FLUTTER_LIBRARY_FILE_NAME) && !name.equals(keepName)) {
        if (!file.delete()) {
          Log.w(TAG, "Failed to clean up stale library file: " + file.getAbsolutePath());
        }
      }
    }
  }

  private static String buildExtractedFileName(
      @NonNull String versionPrefix, @NonNull File apkFile, @NonNull String abi) {
    String sanitizedAbi = abi.replaceAll("[^A-Za-z0-9._-]", "_");
    return FLUTTER_LIBRARY_FILE_NAME
        + "."
        + versionPrefix
        + "_"
        + apkFile.length()
        + "_"
        + apkFile.lastModified()
        + "_"
        + sanitizedAbi;
  }

  private static Set<String> collectApkPaths(
      @Nullable ApplicationInfo freshAppInfo, @Nullable ApplicationInfo cachedAppInfo) {
    Set<String> paths = new LinkedHashSet<>();
    addApkPaths(paths, freshAppInfo);
    addApkPaths(paths, cachedAppInfo);
    return paths;
  }

  private static void addApkPaths(@NonNull Set<String> out, @Nullable ApplicationInfo appInfo) {
    if (appInfo == null) {
      return;
    }
    if (appInfo.splitSourceDirs != null) {
      for (String splitPath : appInfo.splitSourceDirs) {
        addIfNonEmpty(out, splitPath);
      }
    }
    addIfNonEmpty(out, appInfo.sourceDir);
  }

  private static void addIfNonEmpty(@NonNull Set<String> out, @Nullable String value) {
    if (value != null && !value.isEmpty()) {
      out.add(value);
    }
  }

  @Nullable
  private static ApplicationInfo getFreshApplicationInfo(@NonNull Context context) {
    PackageManager pm = context.getPackageManager();
    String packageName = context.getPackageName();
    if (pm == null || packageName == null) {
      return null;
    }
    try {
      if (Build.VERSION.SDK_INT >= API_LEVELS.API_33) {
        return pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0));
      }
      return getApplicationInfoLegacy(pm, packageName);
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      Log.w(TAG, "Failed to query fresh ApplicationInfo from PackageManager.", e);
      return null;
    }
  }

  @SuppressWarnings("deprecation")
  private static ApplicationInfo getApplicationInfoLegacy(
      @NonNull PackageManager pm, @NonNull String packageName)
      throws PackageManager.NameNotFoundException {
    return pm.getApplicationInfo(packageName, 0);
  }

  @NonNull
  private static String getPackageVersionKey(@NonNull Context context) {
    PackageManager pm = context.getPackageManager();
    String packageName = context.getPackageName();
    if (pm == null || packageName == null) {
      return "unknown";
    }
    try {
      PackageInfo packageInfo;
      if (Build.VERSION.SDK_INT >= API_LEVELS.API_33) {
        packageInfo = pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0));
      } else {
        packageInfo = getPackageInfoLegacy(pm, packageName);
      }
      if (packageInfo == null) {
        return "unknown";
      }
      long versionCode =
          Build.VERSION.SDK_INT >= API_LEVELS.API_28
              ? packageInfo.getLongVersionCode()
              : getVersionCodeLegacy(packageInfo);
      return versionCode + "_" + packageInfo.lastUpdateTime;
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      return "unknown";
    }
  }

  @SuppressWarnings("deprecation")
  private static PackageInfo getPackageInfoLegacy(
      @NonNull PackageManager pm, @NonNull String packageName)
      throws PackageManager.NameNotFoundException {
    return pm.getPackageInfo(packageName, 0);
  }

  @SuppressWarnings("deprecation")
  private static long getVersionCodeLegacy(@NonNull PackageInfo packageInfo) {
    return packageInfo.versionCode;
  }
}
