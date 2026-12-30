package reader.windows

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

internal fun demoReadingSamples(appPath: String?): List<Path> =
    demoSamples(appPath, listOf("reader-lab-battery.md", "reader-lab-thermal.md"))

internal fun demoScanSample(appPath: String?): Path? =
    demoSamples(appPath, listOf("synthetic-scan.pdf")).singleOrNull()

private fun demoSamples(appPath: String?, names: List<String>): List<Path> {
    if (appPath.isNullOrBlank()) return emptyList()
    val launcher = try {
        Path.of(appPath)
    } catch (_: InvalidPathException) {
        return emptyList()
    }
    if (!launcher.isAbsolute || launcher != launcher.normalize()) return emptyList()

    val appDirectory = launcher.parent ?: return emptyList()
    val packageDirectory = appDirectory.parent ?: return emptyList()
    val demoDirectory = packageDirectory.resolve("demo")
    val samples = names.map(demoDirectory::resolve)
    return try {
        if (!Files.isDirectory(appDirectory, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isDirectory(packageDirectory, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isDirectory(demoDirectory, LinkOption.NOFOLLOW_LINKS) ||
            samples.any { !Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
        ) emptyList() else samples
    } catch (_: SecurityException) {
        emptyList()
    }
}
