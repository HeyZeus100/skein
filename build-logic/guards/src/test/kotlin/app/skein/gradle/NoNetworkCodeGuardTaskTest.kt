package app.skein.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** skein-ot8k: the guard is proven by breaking the rule on purpose. */
class NoNetworkCodeGuardTaskTest {

    private lateinit var sourceDir: File

    @Before
    fun setUp() {
        sourceDir = ProjectBuilder.builder().build().layout.buildDirectory.get().asFile
        sourceDir.mkdirs()
    }

    private fun failureFor(contents: String, name: String = "Probe.kt"): String? {
        val file = File(sourceDir, name)
        file.writeText(contents.trimIndent())
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.register("checkNoNetworkCodeTest", NoNetworkCodeGuardTask::class.java).get()
        task.sourceFiles.setFrom(file)
        return runCatching { task.checkNoNetworkCode() }.exceptionOrNull()?.message
    }

    @Test
    fun `passes for ordinary code, and for comments and strings that only mention network APIs`() {
        val failure =
            failureFor(
                """
                package app.skein.sample

                import java.net.URI
                import java.io.File

                // We never use java.net.HttpURLConnection or okhttp3 here.
                /* nor javax.net.ssl.SSLSocket */
                class Sample {
                    val note = "java.net.Socket is banned; url.openConnection() too"
                    fun parse(text: String): URI = URI(text)
                    fun open(file: File) = file.inputStream()
                }
                """,
            )

        assertTrue("expected no violation but got: $failure", failure == null)
    }

    @Test
    fun `fails on each way of reaching the network`() {
        val probes =
            listOf(
                "import java.net.HttpURLConnection",
                "import java.net.URL",
                "import java.net.Socket",
                "import java.net.*",
                "import java.net.http.HttpClient",
                "import javax.net.ssl.HttpsURLConnection",
                "import java.nio.channels.SocketChannel",
                "import java.nio.channels.AsynchronousSocketChannel",
                "import android.app.DownloadManager",
                "val fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)",
                "import okhttp3.OkHttpClient",
                "import retrofit2.Retrofit",
                "import io.ktor.client.HttpClient",
                "import android.net.ConnectivityManager",
                "import android.webkit.WebView",
                "val c = uri.toURL().openConnection()",
                "val s = java.net.Socket(host, 443)",
            )

        probes.forEach { probe ->
            val failure = failureFor("package app.skein.sample\n\n$probe\n")
            assertTrue("expected a violation for: $probe", failure != null && failure.contains("GUARD VIOLATION"))
        }
    }

    @Test
    fun `reports the file and line, and never scans Skein Field's directory`() {
        val failure = failureFor("package p\n\nimport okhttp3.OkHttpClient\n", name = "Leak.kt")

        assertTrue(failure!!.contains("Leak.kt:3"))
        assertFalse(NoNetworkCodeGuardPlugin.SCANNED_ROOTS.any { it == "field" || it.startsWith("field/") })
        assertFalse("field/net" in NoNetworkCodeGuardPlugin.FIELD_SCANNED_ROOTS)
        assertTrue(NoNetworkCodeGuardPlugin.APK_PACKAGING.matches("packageDevDebug"))
        assertTrue(NoNetworkCodeGuardPlugin.APK_PACKAGING.matches("packageFossRelease"))
        assertFalse(NoNetworkCodeGuardPlugin.APK_PACKAGING.matches("packageDebugResources"))
    }
}
