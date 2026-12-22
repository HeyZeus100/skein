package app.skein.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * skein-ot8k: private Skein ships no network code. Applied to `:app`, this
 * scans the main sources of every module private Skein is built from. Skein
 * Field's own code lives under `field/` and is deliberately not scanned; the
 * dependency guard separately stops `:app` from linking it.
 *
 * This is defence in depth. The barrier that matters is the manifest guard:
 * without the INTERNET permission the OS gives the app no sockets at all.
 */
class NoNetworkCodeGuardPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val root = project.rootProject.projectDir
        val taskProvider = project.tasks.register("checkNoNetworkCode", NoNetworkCodeGuardTask::class.java) {
            group = "verification"
            description = "Fails if private Skein's main sources reference a network API (spec §2.1)."
            SCANNED_ROOTS.forEach { dir ->
                sourceFiles.from(
                    project.fileTree(root.resolve(dir)) {
                        include("**/src/main/**/*.kt", "**/src/main/**/*.java")
                        exclude("**/build/**")
                    },
                )
            }
        }
        project.tasks.matching { it.name == "check" }.configureEach { dependsOn(taskProvider) }
    }

    companion object {
        /** Top-level directories holding modules that private Skein ships. `field/` must never be added. */
        val SCANNED_ROOTS = listOf("app", "core", "feature", "inference-service", "embedder-service")
    }
}
