package reader.windows

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemoReadingSamplesTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun findsOnlyTheTwoPackagedSamplesInOrder() {
        val (launcher, demo) = packagedPaths()
        val battery = Files.createFile(demo.resolve("reader-lab-battery.md"))
        val thermal = Files.createFile(demo.resolve("reader-lab-thermal.md"))
        Files.createFile(demo.resolve("unrelated.md"))

        assertEquals(listOf(battery, thermal), demoReadingSamples(launcher.toString()))
    }

    @Test fun returnsNothingWhenEitherSampleIsMissing() {
        val (launcher, demo) = packagedPaths()
        Files.createFile(demo.resolve("reader-lab-battery.md"))

        assertTrue(demoReadingSamples(launcher.toString()).isEmpty())
        assertTrue(demoReadingSamples(null).isEmpty())
        assertTrue(demoReadingSamples("").isEmpty())
    }

    @Test fun rejectsRelativeAndNonNormalizedLauncherPaths() {
        val (launcher, demo) = packagedPaths()
        Files.createFile(demo.resolve("reader-lab-battery.md"))
        Files.createFile(demo.resolve("reader-lab-thermal.md"))

        assertTrue(demoReadingSamples("windowsApp/IntelligentReaderDemo.exe").isEmpty())
        assertTrue(demoReadingSamples(launcher.parent.resolve("..").resolve("windowsApp")
            .resolve(launcher.fileName).toString()).isEmpty())
    }

    @Test fun rejectsDirectoriesInsteadOfRegularSampleFiles() {
        val (launcher, demo) = packagedPaths()
        Files.createDirectory(demo.resolve("reader-lab-battery.md"))
        Files.createFile(demo.resolve("reader-lab-thermal.md"))

        assertTrue(demoReadingSamples(launcher.toString()).isEmpty())
    }

    @Test fun rejectsMissingDemoDirectory() {
        val (launcher, demo) = packagedPaths()
        Files.delete(demo)

        assertTrue(demoReadingSamples(launcher.toString()).isEmpty())
    }

    @Test fun requiresTheExactPackagedScanAsARegularFile() {
        val (launcher, demo) = packagedPaths()
        Files.createFile(demo.resolve("unrelated.pdf"))
        assertNull(demoScanSample(launcher.toString()))
        val scan = Files.createFile(demo.resolve("synthetic-scan.pdf"))
        assertEquals(scan, demoScanSample(launcher.toString()))
        assertNull(demoScanSample("windowsApp/IntelligentReaderDemo.exe"))
        Files.delete(scan)
        Files.createDirectory(scan)
        assertNull(demoScanSample(launcher.toString()))
    }

    private fun packagedPaths(): Pair<Path, Path> {
        val packageDirectory = temporaryFolder.newFolder("portable").toPath()
        val appDirectory = Files.createDirectory(packageDirectory.resolve("windowsApp"))
        val demoDirectory = Files.createDirectory(packageDirectory.resolve("demo"))
        return appDirectory.resolve("IntelligentReaderDemo.exe") to demoDirectory
    }
}
