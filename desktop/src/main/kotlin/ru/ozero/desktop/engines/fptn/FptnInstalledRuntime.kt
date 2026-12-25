package ru.ozero.desktop.engines.fptn

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

private val installedFptnDirectory = Path.of("/usr/libexec/ozero/fptn")
private const val FPTN_RUNNER = "fptn-desktop-host"
private const val FPTN_LIBRARY = "libfptn_desktop_host.so"
private const val FPTN_MANIFEST = "SHA256SUMS"
private const val MAX_FPTN_MANIFEST_BYTES = 8192
private const val UNSAFE_FPTN_MODE = 0xC12

/**
 * Installed Debian packages use exact root-owned executable bytes. A developer
 * run without the installed directory keeps the existing private extraction
 * fallback; an existing but invalid installation must never use that fallback.
 */
internal fun installedLinuxFptnRunner(resourceClass: Class<*>): Path? =
    validatedInstalledFptnRunner(installedFptnDirectory, expectedManifest = {
        resourceClass.getResourceAsStream("/native/fptn/linux-x86_64/$FPTN_MANIFEST")?.use {
            it.readNBytes(MAX_FPTN_MANIFEST_BYTES + 1)
        } ?: error("The bundled FPTN runtime manifest is unavailable")
    })

internal fun validatedInstalledFptnRunner(
    directory: Path,
    expectedManifest: () -> ByteArray,
    requireTrusted: (Path, Boolean) -> Unit = ::requireRootOwnedFptnPath,
): Path? {
    if (Files.notExists(directory, NOFOLLOW_LINKS)) return null
    generateSequence(directory.toAbsolutePath().normalize()) { it.parent }.forEach { requireTrusted(it, true) }
    val manifest = directory.resolve(FPTN_MANIFEST)
    requireTrusted(manifest, false)
    check(Files.size(manifest) <= MAX_FPTN_MANIFEST_BYTES) { "The installed FPTN runtime manifest is too large" }
    val original = expectedManifest()
    check(original.size <= MAX_FPTN_MANIFEST_BYTES && Files.readAllBytes(manifest).contentEquals(original)) {
        "The installed FPTN runtime manifest differs from the application"
    }
    val hashes = fptnRuntimeDigests(original)
    for (name in listOf(FPTN_RUNNER, FPTN_LIBRARY)) {
        val file = directory.resolve(name)
        requireTrusted(file, false)
        check(fptnFileSha256(file) == hashes[name]) {
            "The installed FPTN runtime checksum differs from the application"
        }
    }
    return directory.resolve(FPTN_RUNNER).also {
        check(Files.isExecutable(it)) { "The installed FPTN runner is not executable" }
    }
}

private fun fptnRuntimeDigests(content: ByteArray): Map<String, String> {
    val row = Regex("([a-f0-9]{64})  ([A-Za-z0-9_./-]+)")
    val hashes = mutableMapOf<String, String>()
    for (line in content.toString(Charsets.US_ASCII).lineSequence().filter(String::isNotEmpty)) {
        val match = checkNotNull(row.matchEntire(line)) { "The FPTN runtime manifest contains an invalid row" }
        val (sha256, name) = match.destructured
        check(hashes.put(name, sha256) == null) { "The FPTN runtime manifest contains a duplicate member" }
    }
    check(hashes.keys.containsAll(listOf(FPTN_RUNNER, FPTN_LIBRARY))) { "The FPTN runtime manifest is incomplete" }
    return hashes
}

internal fun requireRootOwnedFptnPath(path: Path, directory: Boolean) {
    val kindMatches = if (directory) {
        Files.isDirectory(path, NOFOLLOW_LINKS)
    } else {
        Files.isRegularFile(path, NOFOLLOW_LINKS)
    }
    check(kindMatches) { "The installed FPTN runtime path is not a regular component" }
    val uid = Files.getAttribute(path, "unix:uid", NOFOLLOW_LINKS) as Int
    val mode = Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS) as Int
    // No group/other write or setuid/setgid mode. The native process stays unprivileged.
    check(uid == 0 && (mode and UNSAFE_FPTN_MODE) == 0) {
        "The installed FPTN runtime path is not root-owned and immutable to users"
    }
}

private fun fptnFileSha256(path: Path): String {
    val sha = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path, NOFOLLOW_LINKS).use { stream ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val size = stream.read(buffer)
            if (size < 0) break
            sha.update(buffer, 0, size)
        }
    }
    return HexFormat.of().formatHex(sha.digest())
}
