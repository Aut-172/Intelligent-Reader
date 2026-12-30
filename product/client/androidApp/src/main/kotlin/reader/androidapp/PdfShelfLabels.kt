package reader.androidapp

internal fun pdfShelfLabels(ids: List<String>, displayName: (String) -> String): Map<String, String> {
    val names = ids.associateWith(displayName)
    val counts = names.values.groupingBy { it }.eachCount()
    return names.mapValues { (id, name) ->
        if (counts.getValue(name) == 1) name
        else {
            val prefixLength = (8..id.length).firstOrNull { length ->
                val prefix = id.take(length)
                names.none { (otherId, otherName) ->
                    otherId != id && otherName == name && otherId.startsWith(prefix)
                } && "$name · $prefix" !in names.values
            } ?: id.length
            "$name · ${id.take(prefixLength)}"
        }
    }
}
