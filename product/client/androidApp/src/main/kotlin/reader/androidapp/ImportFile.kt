package reader.androidapp

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import reader.core.TextParser

internal const val MAX_IMPORT_BYTES = 10 * 1024 * 1024

internal fun importProcessingError(failure: IOException): String? =
    if (failure is FileNotFoundException) "本地副本丢失或不可读；请丢弃任务并重新导入" else null

internal fun copyImportBytes(input: InputStream, output: OutputStream, limit: Int = MAX_IMPORT_BYTES) {
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return
        if (total + count > limit) throw UserFacingFailure("文件超过 10 MiB 限制")
        output.write(buffer, 0, count)
        total += count
    }
}

internal fun validatedImportFingerprint(bytes: ByteArray, markdown: Boolean): String {
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        throw UserFacingFailure("文件不是有效的 UTF-8 文本")
    }
    if ('\u0000' in text) throw UserFacingFailure("文件包含二进制内容，无法作为文本导入")
    if (TextParser.parse(text, markdown).none { it.text.isNotBlank() }) {
        throw UserFacingFailure("文件没有可阅读的文本")
    }
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
