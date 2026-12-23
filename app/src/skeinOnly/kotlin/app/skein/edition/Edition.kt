// skein-ot8k — the edition seam. The sources under `app/src/main` are built
// into two apps: private Skein (`:app`) and Skein Field (`:field:app`). This
// directory is compiled ONLY into private Skein; Skein Field supplies its own
// file with the same package and names.
//
// Private Skein's edition adds nothing: no extra surface, and no network.

package app.skein.edition

import android.content.Context
import androidx.compose.runtime.Composable
import app.skein.feature.shell.host.SkeinCommand
import app.skein.vault.VaultSession

/** Drawn over the unlocked shell. Private Skein draws nothing here. */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun EditionOverlay(session: VaultSession) {
}

/** Private Skein has no remote chat backend and never talks over the network. */
@Suppress("UNUSED_PARAMETER")
internal fun createEditionChatBackend(context: Context): EditionChatBackend? = null

/** Private Skein adds no edition-specific slash commands. */
internal fun editionCommands(): List<SkeinCommand> = emptyList()
