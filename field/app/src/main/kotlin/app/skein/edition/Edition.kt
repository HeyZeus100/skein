// skein-ot8k — Skein Field's side of the edition seam. Private Skein's file of
// the same name lives in `app/src/skeinOnly` and draws nothing.

package app.skein.edition

import android.content.Context
import androidx.compose.runtime.Composable
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.feature.shell.host.SkeinCommand
import app.skein.field.card.FieldOverlay
import app.skein.field.card.FieldOverlayTrigger
import app.skein.field.chat.FieldMacChatBackend
import app.skein.vault.VaultSession

/** Drawn over the unlocked shell: Field's entry to the extra-work card and Mac settings. */
@Composable
internal fun EditionOverlay(session: VaultSession) {
    FieldOverlay(session)
}

/** Exposes Field's Mac-backed chat engine over Tailscale. */
internal fun createEditionChatBackend(context: Context): EditionChatBackend? = FieldMacChatBackend(context)

/** Field-only slash commands for the Extra Work card and Mac connection settings. */
internal fun editionCommands(): List<SkeinCommand> =
    listOf(
        SkeinCommand(
            id = "field-extra-work",
            slash = "/extra-work",
            title = "Extra work record",
            description = "Extract a grounded jobsite extra-work record using your Mac",
            icon = SkeinIcons.Note,
            onRun = { FieldOverlayTrigger.openExtraWork() },
        ),
        SkeinCommand(
            id = "field-mac",
            slash = "/mac",
            title = "Mac connection",
            description = "Configure and test your private Mac gateway over Tailscale",
            icon = SkeinIcons.Model,
            onRun = { FieldOverlayTrigger.openMacSettings() },
        ),
    )
