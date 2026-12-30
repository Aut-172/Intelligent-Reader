package reader.windows

import java.awt.Font
import java.awt.GraphicsEnvironment

internal object ReaderFonts {
    private val preferredFamilies = listOf("Microsoft YaHei UI", "Microsoft YaHei")
    private const val characterSample = "阅读 Reader 123"

    val family: String by lazy {
        val available = GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toList()
        chooseFamily(available) { name ->
            Font(name, Font.PLAIN, 19).canDisplayUpTo(characterSample) == -1
        }
    }

    fun chooseFamily(available: Collection<String>, canDisplaySample: (String) -> Boolean): String =
        preferredFamilies.firstOrNull { preferred ->
            available.any { it.equals(preferred, ignoreCase = true) } && canDisplaySample(preferred)
        } ?: Font.SANS_SERIF
}
