package app.skein.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * skein-ot8k: private Skein ships no network code. Applied to `:app`, this
 * scans every shipped source set (main, debug, release, flavors, and the
 * edition directory; only test source sets are skipped) of every module
 * private Skein is built from. Skein Field's code lives under `field/`; the
 * dependency guard separately stops `:app` from linking it. Applied to
 * `:field:app`, it scans Field's own app and card code instead, so the only
 * place network code can live is `:field:net`.
 *
 * This is defence in depth. The barrier that matters is the manifest guard:
 * without the INTERNET permission the OS gives the app no sockets at all.
 */
class NoNetworkCodeGuardPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val root = project.rootProject.projectDir
        val roots = if (project.path == FIELD_APP_PATH) FIELD_SCANNED_ROOTS else SCANNED_ROOTS
        val taskProvider = project.tasks.register("checkNoNetworkCode", NoNetworkCodeGuardTask::class.java) {
            group = "verification"
            description = "Fails if private Skein's main sources reference a network API (spec §2.1)."
            roots.forEach { dir ->
                sourceFiles.from(
                    project.fileTree(root.resolve(dir)) {
                        include("**/src/**/*.kt", "**/src/**/*.java")
                        exclude("**/build/**")
                        TEST_SOURCE_SETS.forEach { exclude("**/src/$it/**") }
                    },
                )
            }
        }
        project.tasks.matching { it.name == "check" }.configureEach { dependsOn(taskProvider) }
        // An APK cannot be packaged, and so cannot be installed, without this passing.
        project.tasks.matching { APK_PACKAGING.matches(it.name) }.configureEach { dependsOn(taskProvider) }
    }

    companion object {
        /** Top-level directories holding modules that private Skein ships. `field/` must never be added. */
        val SCANNED_ROOTS =
            listOf("app", "core", "feature", "inference-service", "embedder-service", "testing-fakes")

        /** Field's code that must stay free of network APIs; `field/net` is the one exception. */
        const val FIELD_APP_PATH = ":field:app"
        val FIELD_SCANNED_ROOTS = listOf("field/app", "field/extrawork")

        /** Source sets that never ship. Everything else under `src/` is scanned. */
        val TEST_SOURCE_SETS =
            listOf("test", "androidTest", "test*", "androidTest*", "*Test", "syntheticBenchmark*")

        /** `packageDevDebug`, `packageFossRelease`, ...: the task that builds an installable APK. */
        val APK_PACKAGING = Regex("package[A-Z][A-Za-z]*(Debug|Release)")
    }
}
