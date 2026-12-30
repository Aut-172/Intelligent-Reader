package reader.windows

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopPackageLauncherTest {
    @Test fun supportsOnlyTheNormalAndIsolatedDemoEntries() {
        assertEquals(DesktopLaunchMode.LIBRARY, DesktopLaunchMode.fromArguments(emptyArray()))
        assertEquals(DesktopLaunchMode.OFFLINE_DEMO, DesktopLaunchMode.fromArguments(arrayOf("--demo")))
        assertNull(DesktopLaunchMode.fromArguments(arrayOf("--demo", "reader.db")))
        assertNull(DesktopLaunchMode.fromArguments(arrayOf("import")))
    }

    @Test fun isolatedDemoDoesNotConsultTheRegularLibrary() {
        val library = Path.of("existing-library", "reader.db")
        val demo = Path.of("temporary-demo")
        assertEquals(library, DesktopLaunchMode.LIBRARY.database({ library }, { error("demo must not be created") }))
        assertEquals(demo.resolve("reader.db"),
            DesktopLaunchMode.OFFLINE_DEMO.database({ error("regular library must not be accessed") }, { demo }))
    }
}
