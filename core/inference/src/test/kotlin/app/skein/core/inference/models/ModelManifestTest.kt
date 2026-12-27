// skein-st1r: §2.4's `ManifestValidatorTest` — the manifest refuses at parse
// time whatever the load flow would otherwise have to trust at run time.

package app.skein.core.inference.models

import app.skein.core.model.Blake3
import app.skein.core.verify.ModelFileRole
import app.skein.core.verify.ModelVerification
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ModelManifestTest {
    @Test
    fun `complete manifest parses`() {
        val manifest = parsedManifest()

        assertThat(manifest.id).isEqualTo(MODEL_ID)
    }

    @Test
    fun `parsed manifest covers main plus every companion`() {
        val manifest = parsedManifest()

        assertThat(manifest.files.map { it.role })
            .containsExactly(ModelFileRole.MAIN, ModelFileRole.TOKENIZER, ModelFileRole.LICENSE)
    }

    @Test
    fun `every parsed file carries a sha256`() {
        val manifest = parsedManifest()

        assertThat(manifest.files.map { it.sha256.length }).containsExactly(64, 64, 64)
    }

    @Test
    fun `declared blake3 is preserved`() {
        val files = defaultFixtureFiles().withRole(ModelFileRole.MAIN) { it.copy(declareBlake3 = true) }

        assertThat(parsedManifest(files).main.blake3).isEqualTo(Blake3.hex(files.first().content))
    }

    @Test
    fun `companion without sha256 is refused as CompanionMissing`() {
        val document =
            manifestJson(defaultFixtureFiles())
                .replace(Regex("\"sha256\": \"[a-f0-9]{64}\",\n      \"size_bytes\": 512"), "\"size_bytes\": 512")

        val result = ModelManifest.parse(document)

        assertThat((result as ManifestParse.Refused).refusal)
            .isEqualTo(ModelVerification.CompanionMissing(ModelFileRole.TOKENIZER, TOKENIZER_FILE))
    }

    @Test
    fun `unknown companion role is refused`() {
        val document = manifestJson(defaultFixtureFiles()).replace("\"role\": \"tokenizer\"", "\"role\": \"weights2\"")

        val result = ModelManifest.parse(document)

        assertThat(
            (result as ManifestParse.Refused).refusal,
        ).isInstanceOf(ModelVerification.MalformedManifest::class.java)
    }

    @Test
    fun `manifest version 1 is refused`() {
        val result = ModelManifest.parse(manifestJson(defaultFixtureFiles(), manifestVersion = 1))

        assertThat((result as ManifestParse.Refused).refusal)
            .isEqualTo(ModelVerification.MalformedManifest("manifest_version 1 is not supported"))
    }

    @Test
    fun `file name that escapes the store directory is refused`() {
        val files = defaultFixtureFiles().withRole(ModelFileRole.TOKENIZER) { it.copy(name = "../tokenizer.json") }

        val result = ModelManifest.parse(manifestJson(files))

        assertThat((result as ManifestParse.Refused).refusal)
            .isEqualTo(ModelVerification.MalformedManifest("file name must be a plain name, not a path"))
    }

    @Test
    fun `duplicate companion role is refused`() {
        val files = defaultFixtureFiles() + FixtureFile(ModelFileRole.TOKENIZER, "other.json", bytesOf(9, 8))

        val result = ModelManifest.parse(manifestJson(files))

        assertThat((result as ManifestParse.Refused).refusal)
            .isEqualTo(ModelVerification.MalformedManifest("duplicate role 'tokenizer'"))
    }

    @Test
    fun `main declared inside companions is refused`() {
        val document = manifestJson(defaultFixtureFiles()).replace("\"role\": \"license\"", "\"role\": \"main\"")

        val result = ModelManifest.parse(document)

        assertThat((result as ManifestParse.Refused).refusal)
            .isEqualTo(ModelVerification.MalformedManifest("'main' may not appear in companions"))
    }

    @Test
    fun `unparseable document is refused rather than thrown`() {
        val result = ModelManifest.parse("{ not json")

        assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
    }

    @Test
    fun `quoted integer fields are refused`() {
        val quotedVersion =
            manifestJson(defaultFixtureFiles()).replace(
                "\"manifest_version\": 2",
                "\"manifest_version\": \"2\"",
            )
        val quotedSize =
            manifestJson(defaultFixtureFiles()).replace(
                "\"size_bytes\": 4096",
                "\"size_bytes\": \"4096\"",
            )

        assertThat((ModelManifest.parse(quotedVersion) as ManifestParse.Refused).refusal)
            .isInstanceOf(ModelVerification.MalformedManifest::class.java)
        assertThat((ModelManifest.parse(quotedSize) as ManifestParse.Refused).refusal)
            .isInstanceOf(ModelVerification.MalformedManifest::class.java)
    }

    @Test
    fun `manifest_version outside 32-bit int range is refused without truncation`() {
        val overflowing =
            manifestJson(defaultFixtureFiles()).replace(
                "\"manifest_version\": 2",
                "\"manifest_version\": 4294967298",
            )

        val result = ModelManifest.parse(overflowing)

        assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
        assertThat((result as ManifestParse.Refused).refusal)
            .isInstanceOf(ModelVerification.MalformedManifest::class.java)
    }

    @Test
    fun `context_length outside 32-bit int range is refused without truncation`() {
        val overflowing =
            manifestJson(defaultFixtureFiles()).replace(
                "\"capabilities\": [\"text\"],",
                "\"capabilities\": [\"text\"],\n  \"context_length\": 4294967808,",
            )

        val result = ModelManifest.parse(overflowing)

        assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
        assertThat((result as ManifestParse.Refused).refusal)
            .isInstanceOf(ModelVerification.MalformedManifest::class.java)
    }

    @Test
    fun `malformed context_length is refused rather than defaulting`() {
        for (badValue in listOf("\"bad\"", "\"16384\"", "16384.5", "null", "true", "{}")) {
            val document =
                manifestJson(defaultFixtureFiles()).replace(
                    "\"capabilities\": [\"text\"],",
                    "\"capabilities\": [\"text\"],\n  \"context_length\": $badValue,",
                )

            val result = ModelManifest.parse(document)

            assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
            assertThat((result as ManifestParse.Refused).refusal)
                .isInstanceOf(ModelVerification.MalformedManifest::class.java)
        }
    }

    @Test
    fun `malformed companion required flag is refused rather than defaulting`() {
        for (badValue in listOf("\"false\"", "\"bad\"", "1", "null")) {
            val document =
                manifestJson(defaultFixtureFiles()).replaceFirst(
                    "\"required\": true",
                    "\"required\": $badValue",
                )

            val result = ModelManifest.parse(document)

            assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
            assertThat((result as ManifestParse.Refused).refusal)
                .isInstanceOf(ModelVerification.MalformedManifest::class.java)
        }
    }

    @Test
    fun `non-string optional blake3 field is refused rather than silently ignored`() {
        val document =
            manifestJson(defaultFixtureFiles()).replace(
                "\"capabilities\": [\"text\"],",
                "\"capabilities\": [\"text\"],\n  \"blake3\": 123,",
            )

        val result = ModelManifest.parse(document)

        assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
        assertThat((result as ManifestParse.Refused).refusal)
            .isInstanceOf(ModelVerification.MalformedManifest::class.java)
    }

    @Test
    fun `exponent-form numeric fields are refused consistently with validate-manifests`() {
        val expVersion =
            manifestJson(defaultFixtureFiles()).replace(
                "\"manifest_version\": 2",
                "\"manifest_version\": 2e0",
            )
        val expSize =
            manifestJson(defaultFixtureFiles()).replace(
                "\"size_bytes\": 4096",
                "\"size_bytes\": 4096e0",
            )
        val expContext =
            manifestJson(defaultFixtureFiles()).replace(
                "\"capabilities\": [\"text\"],",
                "\"capabilities\": [\"text\"],\n  \"context_length\": 512e0,",
            )

        for (doc in listOf(expVersion, expSize, expContext)) {
            val result = ModelManifest.parse(doc)
            assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
            assertThat((result as ManifestParse.Refused).refusal)
                .isInstanceOf(ModelVerification.MalformedManifest::class.java)
        }
    }

    @Test
    fun `non-RFC-8259 integer tokens are refused across numeric fields`() {
        val badVersions = listOf("+2", "02", "\u0662", "\uFF12", "2e0")
        for (token in badVersions) {
            val doc =
                manifestJson(defaultFixtureFiles()).replace(
                    "\"manifest_version\": 2",
                    "\"manifest_version\": $token",
                )
            val result = ModelManifest.parse(doc)
            assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
            assertThat((result as ManifestParse.Refused).refusal)
                .isInstanceOf(ModelVerification.MalformedManifest::class.java)
        }

        val badSizes = listOf("+4096", "04096", "\u0664\u0660\u0669\u0666", "\uFF14\uFF10\uFF19\uFF16")
        for (token in badSizes) {
            val doc =
                manifestJson(defaultFixtureFiles()).replace(
                    "\"size_bytes\": 4096",
                    "\"size_bytes\": $token",
                )
            val result = ModelManifest.parse(doc)
            assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
            assertThat((result as ManifestParse.Refused).refusal)
                .isInstanceOf(ModelVerification.MalformedManifest::class.java)
        }

        val badContexts = listOf("+512", "0512", "-0", "\u0665\u0661\u0662", "\uFF15\uFF11\uFF12")
        for (token in badContexts) {
            val doc =
                manifestJson(defaultFixtureFiles()).replace(
                    "\"capabilities\": [\"text\"],",
                    "\"capabilities\": [\"text\"],\n  \"context_length\": $token,",
                )
            val result = ModelManifest.parse(doc)
            assertThat(result).isInstanceOf(ManifestParse.Refused::class.java)
            assertThat((result as ManifestParse.Refused).refusal)
                .isInstanceOf(ModelVerification.MalformedManifest::class.java)
        }
    }
}
