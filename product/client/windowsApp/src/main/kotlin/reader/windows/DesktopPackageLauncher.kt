package reader.windows

import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

object DesktopPackageLauncher {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = DesktopLaunchMode.fromArguments(args)
        if (mode != null) {
            configurePackagedTokenizer(System.getProperty("jpackage.app-path"))
            openDesktopReader(mode)
        } else SwingUtilities.invokeLater { showDesktopStartupError() }
    }
}

internal fun configurePackagedTokenizer(appPath: String?) {
    val nativeLibrary = appPath?.let { Path.of(it).toAbsolutePath().parent }
        ?.resolve("app/tokenizer-native/tokenizers.dll")
    if (nativeLibrary != null && Files.isRegularFile(nativeLibrary)) {
        System.setProperty("RUST_LIBRARY_PATH", nativeLibrary.toString())
    }
}

internal enum class DesktopLaunchMode {
    LIBRARY, OFFLINE_DEMO;

    fun database(
        library: () -> Path = ::databasePath,
        temporaryDirectory: () -> Path = { Files.createTempDirectory("intelligent-reader-demo-") }
    ): Path = when (this) {
        LIBRARY -> library()
        OFFLINE_DEMO -> temporaryDirectory().resolve("reader.db")
    }

    companion object {
        fun fromArguments(args: Array<String>): DesktopLaunchMode? = when (args.toList()) {
            emptyList<String>() -> LIBRARY
            listOf("--demo") -> OFFLINE_DEMO
            else -> null
        }
    }
}

internal fun showDesktopStartupError() {
    JOptionPane.showMessageDialog(null, "无法打开智能阅读器。请确认应用目录完整，且本地数据目录可写。",
        "智能阅读器", JOptionPane.ERROR_MESSAGE)
}
