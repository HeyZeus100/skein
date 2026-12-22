package app.skein.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Fails when a scanned source file names a network API. Comments and string
 * literals are blanked first (the same scrubber the logging guard uses), so
 * prose that mentions an API does not trip it and an import or a
 * fully-qualified use always does.
 *
 * Known limits: code inside a string template (a `\${}` expression),
 * reflection and native code are not seen. The manifest guard is the barrier
 * that holds regardless: without INTERNET the OS hands the app no sockets.
 */
abstract class NoNetworkCodeGuardTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection

    @TaskAction
    fun checkNoNetworkCode() {
        val violations = mutableListOf<String>()
        sourceFiles.files.sortedBy { it.path }.forEach { file -> violations += scan(file) }
        if (violations.isNotEmpty()) {
            throw GradleException(violations.joinToString("\n"))
        }
    }

    private fun scan(file: File): List<String> {
        val scrubbed = NoRawLoggingGuardTask.stripCommentsAndLiterals(file.readText())
        val violations = mutableListOf<String>()
        scrubbed.lineSequence().forEachIndexed { index, line ->
            BANNED.forEach { (label, pattern) ->
                if (pattern.containsMatchIn(line)) {
                    violations += "GUARD VIOLATION: network API '$label' at ${file.path}:${index + 1} — " +
                        "private Skein ships no network code (NoNetworkCode, spec §2.1). " +
                        "Network code belongs in Skein Field, under field/."
                }
            }
        }
        return violations
    }

    companion object {
        private val NETWORK_CLASSES =
            listOf(
                "HttpURLConnection", "URLConnection", "URL", "Socket", "ServerSocket", "DatagramSocket",
                "MulticastSocket", "InetSocketAddress", "InetAddress", "Proxy", "Authenticator",
            ).joinToString("|")

        val BANNED: List<Pair<String, Regex>> =
            listOf(
                "java.net socket/HTTP class" to Regex("""\bjava\.net\.(?:$NETWORK_CLASSES)\b"""),
                "java.net.*" to Regex("""\bjava\.net\.\*"""),
                "java.net.http" to Regex("""\bjava\.net\.http\b"""),
                "javax.net" to Regex("""\bjavax\.net\b"""),
                "java.nio socket channel" to
                    Regex(
                        """\bjava\.nio\.channels\.(?:(?:Asynchronous)?(?:Server)?SocketChannel|DatagramChannel|\*)""",
                    ),
                "okhttp3" to Regex("""\bokhttp3\b"""),
                "okio socket" to Regex("""\bokio\.(?:Socket|Okio\.socket)\b"""),
                "retrofit2" to Regex("""\bretrofit2\b"""),
                "io.ktor" to Regex("""\bio\.ktor\b"""),
                "org.apache.http" to Regex("""\borg\.apache\.http\b"""),
                "android.net.http" to Regex("""\bandroid\.net\.http\b"""),
                "android network stack" to
                    Regex("""\bandroid\.net\.(?:ConnectivityManager|Network|NetworkRequest|LocalSocket|TrafficStats)\b"""),
                "android.webkit" to Regex("""\bandroid\.webkit\.(?:WebView|WebViewClient|CookieManager)\b"""),
                "android.app.DownloadManager" to Regex("""\bandroid\.app\.DownloadManager\b"""),
                "android.system.Os socket" to Regex("""\bOs\.(?:socket|connect|bind)\s*\("""),
                "openConnection()" to Regex("""\.openConnection\s*\("""),
                "toURL()" to Regex("""\.toURL\s*\("""),
            )
    }
}
