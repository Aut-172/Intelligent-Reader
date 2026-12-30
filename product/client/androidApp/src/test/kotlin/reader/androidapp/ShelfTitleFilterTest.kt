package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Test

class ShelfTitleFilterTest {
    private val documents = listOf(
        LocalDocument("a", "Android Notes.txt", false, "one"),
        LocalDocument("b", "Reading Guide.md", true, "two"),
        LocalDocument("c", "Project Plan.txt", false, "three"),
    )

    @Test fun filtersOnlyExistingTitlesIgnoringCaseAndSurroundingWhitespace() {
        assertEquals(listOf("a"), filterShelfTitles(documents, "  android  ").map { it.id })
        assertEquals(listOf("b"), filterShelfTitles(documents, "GUIDE").map { it.id })
        assertEquals(emptyList<String>(), filterShelfTitles(documents, "content in a note").map { it.id })
    }

    @Test fun blankFilterPreservesOrderAndDoesNotMutateDocuments() {
        assertEquals(documents, filterShelfTitles(documents, " \n "))
        assertEquals(listOf("c"), filterShelfTitles(documents, "Plan").map { it.id })
        assertEquals(documents, filterShelfTitles(documents, ""))
    }
}
