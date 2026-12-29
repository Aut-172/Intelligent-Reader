package reader.windows.local

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

internal sealed interface OcrResult {
    data class Text(val value: String) : OcrResult
    data object Unavailable : OcrResult
    data object Failed : OcrResult
    data object SkippedLimit : OcrResult
}

internal interface OcrEngine {
    val available: Boolean
    fun recognize(image: BufferedImage, timeoutMillis: Long): OcrResult
}

internal class TesseractOcr private constructor(
    private val executable: Path,
    private val tessdata: Path,
    private val language: String
) : OcrEngine {
    override val available = true

    override fun recognize(image: BufferedImage, timeoutMillis: Long): OcrResult {
        if (timeoutMillis <= 0 || image.width.toLong() * image.height > 6_000_000L) return OcrResult.SkippedLimit
        var process: Process? = null
        val directory = try { Files.createTempDirectory("reader-ocr-") } catch (_: Exception) { return OcrResult.Failed }
        val input = directory.resolve("page.png")
        val output = directory.resolve("text.txt")
        val error = directory.resolve("error.txt")
        try {
            if (!ImageIO.write(image, "png", input.toFile()) || Files.size(input) > 24_000_000L) return OcrResult.Failed
            val command = listOf(executable.toString(), input.toString(), "stdout", "--tessdata-dir",
                tessdata.toString(), "-l", language, "--psm", "3")
            process = ProcessBuilder(command).directory(directory.toFile())
                .redirectOutput(output.toFile()).redirectError(error.toFile()).apply {
                    environment().remove("TESSDATA_PREFIX")
                    environment()["OMP_THREAD_LIMIT"] = "1"
                }.start()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (process.isAlive) {
                if (Files.size(output) > 200_000 || Files.size(error) > 50_000 || System.nanoTime() >= deadline) {
                    return OcrResult.Failed
                }
                process.waitFor(minOf(100L, maxOf(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))),
                    TimeUnit.MILLISECONDS)
            }
            if (process.exitValue() != 0 || Files.size(output) > 200_000 || Files.size(error) > 50_000) {
                return OcrResult.Failed
            }
            return OcrResult.Text(Files.readString(output))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return OcrResult.Failed
        } catch (_: Exception) {
            return OcrResult.Failed
        } finally {
            process?.let { running ->
                if (running.isAlive) {
                    running.descendants().forEach { it.destroyForcibly() }
                    running.destroyForcibly()
                    try { running.waitFor(1, TimeUnit.SECONDS) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
            listOf(input, output, error).forEach { try { Files.deleteIfExists(it) } catch (_: Exception) { } }
            try { Files.deleteIfExists(directory) } catch (_: Exception) { }
        }
    }

    companion object {
        private val languagePattern = Regex("[A-Za-z0-9_]+(?:\\+[A-Za-z0-9_]+){0,2}")
        private val unavailable = object : OcrEngine {
            override val available = false
            override fun recognize(image: BufferedImage, timeoutMillis: Long) = OcrResult.Unavailable
        }

        fun fromEnvironment(environment: Map<String, String> = System.getenv()): OcrEngine {
            val executable = environment["READER_OCR_TESSERACT"] ?: return unavailable
            val tessdata = environment["READER_OCR_TESSDATA"] ?: return unavailable
            val language = environment["READER_OCR_LANG"] ?: return unavailable
            if (!languagePattern.matches(language)) return unavailable
            return try {
                val binary = Path.of(executable)
                val directory = Path.of(tessdata)
                if (!binary.isAbsolute || !directory.isAbsolute || !Files.isRegularFile(binary) ||
                    !Files.isExecutable(binary) || !Files.isDirectory(directory) ||
                    binary.fileName.toString().lowercase() !in setOf("tesseract.exe", "tesseract")) return unavailable
                val realDirectory = directory.toRealPath()
                if (language.split('+').any { lang ->
                    val asset = realDirectory.resolve("$lang.traineddata")
                    !Files.isRegularFile(asset) || asset.toRealPath().parent != realDirectory
                }) return unavailable
                TesseractOcr(binary.toRealPath(), realDirectory, language)
            } catch (_: Exception) {
                unavailable
            }
        }
    }
}
