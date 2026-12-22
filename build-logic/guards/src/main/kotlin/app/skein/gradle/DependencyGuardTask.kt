package app.skein.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction

/**
 * Fails the build (spec §2.2) if the resolved dependency groups of a runtime
 * classpath include Google Play Services, Firebase, Google Play (Core), or
 * ML Kit — directly or transitively.
 *
 * [resolvedGroups] is computed by the wiring plugin from
 * `configuration.incoming.resolutionResult`, but is a plain [SetProperty] here
 * so the check logic itself can be unit-tested without resolving a real
 * dependency graph.
 */
abstract class DependencyGuardTask : DefaultTask() {

    @get:Input
    abstract val configurationName: Property<String>

    @get:Input
    abstract val resolvedGroups: SetProperty<String>

    /** skein-ot8k: path of the module being checked, and every project on this classpath. */
    @get:Input
    abstract val modulePath: Property<String>

    @get:Input
    abstract val resolvedProjectPaths: SetProperty<String>

    @TaskAction
    fun checkDependencies() {
        val configuration = configurationName.get()
        val violations = resolvedGroups.get()
            .filter { group -> BANNED_GROUPS.any { banned -> group == banned || group.startsWith("$banned.") } }
            .sorted()
            .map { group ->
                "GUARD VIOLATION: banned dependency group '$group' resolved on classpath " +
                    "'$configuration'. Spec §2.2 forbids Google Play Services / Firebase / ML Kit."
            }.toMutableList()

        // Private Skein must never link Skein Field's code (its network client
        // in particular). Only modules under `:field` may depend on `:field`.
        val module = modulePath.getOrElse("")
        if (!module.startsWith(FIELD_PREFIX)) {
            violations +=
                resolvedProjectPaths.getOrElse(emptySet())
                    .filter { it.startsWith(FIELD_PREFIX) }
                    .sorted()
                    .map { path ->
                        "GUARD VIOLATION: Skein Field module '$path' resolved on classpath '$configuration' " +
                            "of '$module'. Private Skein must not depend on network-capable Field code."
                    }
            // Test classpaths carry tools (Robolectric and friends) that never ship.
            if (!configuration.contains("Test")) {
                violations +=
                    resolvedGroups.get()
                        .filter { group -> NETWORK_GROUPS.any { group == it || group.startsWith("$it.") } }
                        .sorted()
                        .map { group ->
                            "GUARD VIOLATION: network library group '$group' resolved on classpath " +
                                "'$configuration' of '$module'. Private Skein ships no network code."
                        }
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(violations.joinToString("\n"))
        }
    }

    companion object {
        const val FIELD_PREFIX = ":field:"

        val NETWORK_GROUPS = listOf(
            "com.squareup.okhttp3",
            "com.squareup.retrofit2",
            "io.ktor",
            "org.apache.httpcomponents",
            "com.android.volley",
        )

        val BANNED_GROUPS = listOf(
            "com.google.android.gms",
            "com.google.firebase",
            "com.google.android.play",
            "com.google.mlkit",
        )
    }
}
