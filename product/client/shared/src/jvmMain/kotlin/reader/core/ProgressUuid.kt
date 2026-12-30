package reader.core

import java.util.UUID

internal actual fun platformNameUuidFromBytes(bytes: ByteArray): String = UUID.nameUUIDFromBytes(bytes).toString()
