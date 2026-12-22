pluginManagement {
    // E1.I2: build-logic hosts the manifest/dependency/isolation Gradle guards
    // that enforce the no-INTERNET / no-GMS / isolated-process non-negotiables.
    includeBuild("build-logic")

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "skein"

include(
    ":app",
    ":core:agent",
    ":core:model",
    ":core:ipc",
    ":core:vault",
    ":core:security",
    ":core:inference",
    ":core:verify",
    ":core:rag",
    ":core:markdown",
    ":core:export",
    ":core:designsystem",
    ":core:navigation",
    ":inference-service",
    ":embedder-service",
    ":feature:shell",
    ":feature:timeline",
    ":feature:chat",
    ":feature:editor",
    ":feature:graph",
    ":feature:personas",
    ":feature:settings",
    ":feature:onboarding",
    ":feature:models",
    ":testing",
    ":testing-fakes",
    ":testing-ui",
    // Skein Field (skein-ot8k): a separate app. `:app` must never depend on these.
    ":field:extrawork",
    ":field:net",
    ":field:app",
)
