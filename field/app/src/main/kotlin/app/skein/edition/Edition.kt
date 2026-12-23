// skein-ot8k — Skein Field's side of the edition seam. Private Skein's file of
// the same name lives in `app/src/skeinOnly` and draws nothing.

package app.skein.edition

import android.content.Context
import androidx.compose.runtime.Composable
import app.skein.field.card.FieldOverlay
import app.skein.field.chat.FieldMacChatBackend
import app.skein.vault.VaultSession

/** Drawn over the unlocked shell: Field's entry to the extra-work card. */
@Composable
internal fun EditionOverlay(session: VaultSession) {
    FieldOverlay(session)
}

/** Exposes Field's Mac-backed chat engine over Tailscale. */
internal fun createEditionChatBackend(context: Context): EditionChatBackend? = FieldMacChatBackend(context)
