// skein-3el (E3.I2) — orchestrates Layer-0 Keystore aliases + Layer-1
// wrapped-master storage into the [VaultKeyProvider] contract.
//
// Only the pieces documented in `ATTACHMENT_ENCRYPTION.md` §1.4 and §3.5
// live in this file. Wire-up (real AndroidKeystoreFacade / real
// AndroidBiometricAuthenticator / the key-envelope-file MasterKeyStorage)
// is `VaultKeyProviders.forDevice` (skein-txrh) — the module's only public
// factory; `:app` calls it from `VaultServices.forDevice`.
//
// Storage failures (skein-txrh): the backend reports a corrupt or
// unwritable envelope as a typed `MasterKeyStorageException`; every entry
// point maps it onto its own `Failed(reason)` variant with the bounded,
// payload-free `Kind.reason` phrase. `UnlockResult` gains no new variant —
// `UnlockManager`'s exhaustive `when` over it is owned elsewhere.
//
// Zeroing discipline: the master `ByteArray` is stored in a single
// volatile-visible field. `lock()` zeros the array in place BEFORE
// nulling the reference — see `LOCK_POLICY_INDEXING.md` §4.4 for why the
// zero-then-null order matters (the reference itself is hygiene; the
// zero-fill is the security property). The reference is `@Volatile` so a
// concurrent reader observes the null promptly on modern Android.
//
// Test bypass: the public API takes `FragmentActivity` +
// `BiometricPrompt.PromptInfo`, which are Android types not available on
// the host JVM. The orchestration is expressed in terms of an internal
// `suspend (Cipher) -> AuthResult` lambda; the public methods pass a
// lambda that calls the real `BiometricAuthenticator`, and JVM unit tests
// call `internal fun *NoUi(...)` variants that pass a lambda returning
// `AuthResult.Success(cipher)` unchanged. This keeps the crypto path
// (wrap / unwrap / rewrap / zero) unit-testable without Robolectric.

package app.skein.core.vault.key

import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import app.skein.core.model.AuthorizationToken
import app.skein.core.vault.lifecycle.VaultRecoveryExclusion
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher

/**
 * Real-Android implementation of [VaultKeyProvider]. Constructed with
 * three injected abstractions — [keystore], [biometric], [storage] — so
 * the orchestration is unit-testable on the JVM without a real Keystore.
 *
 * Not thread-safe against concurrent `unlock()` / `lock()` / `rewrap()`
 * calls — the caller (typically `UnlockManager`, `E3.I3`) serialises the
 * lifecycle transitions on its own coroutine.
 */
public class VaultKeyProviderImpl internal constructor(
    private val keystore: KeystoreFacade,
    private val biometric: BiometricAuthenticator,
    private val storage: MasterKeyStorage,
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
    recoveryExclusion: VaultRecoveryExclusion? = null,
) : VaultKeyProvider {
    @Volatile
    private var master: ByteArray? = null

    private val epoch = AtomicLong(0L)
    private val recoveryAdmission = recoveryExclusion?.let { RecoveryKeyAdmission({ master }, ::clearKey, it) }

    override suspend fun setup(
        activity: FragmentActivity,
        prompt: BiometricPrompt.PromptInfo,
    ): SetupResult =
        setupWith(existingMaster = null) { factor, cipher ->
            biometric.authenticate(activity, prompt, factor, cipher)
        }

    override suspend fun setup(
        activity: FragmentActivity,
        prompt: BiometricPrompt.PromptInfo,
        existingMaster: ByteArray,
    ): SetupResult =
        setupWith(existingMaster = existingMaster) { factor, cipher ->
            biometric.authenticate(activity, prompt, factor, cipher)
        }

    override suspend fun unlock(
        activity: FragmentActivity,
        prompt: BiometricPrompt.PromptInfo,
        factor: VaultKeyProvider.Factor,
    ): UnlockResult = unlockWith(factor) { f, cipher -> biometric.authenticate(activity, prompt, f, cipher) }

    override fun currentKey(): ByteArray? = if (recoveryAdmission == null) master else recoveryAdmission.currentKey()

    override fun isInitialised(): Boolean =
        try {
            storage.readActive() != null
        } catch (_: MasterKeyStorageException) {
            // An envelope is present but corrupt / unreadable. `setup()` is
            // refused in that state (below) and only a user-initiated reset
            // may discard it, so report "initialised": the gate then routes
            // to `unlock()`, which surfaces the typed, non-destructive
            // `Failed(kind.reason)` instead of inviting a re-setup.
            true
        }

    override fun lock() {
        if (recoveryAdmission == null) clearKey() else recoveryAdmission.lock()
    }

    private fun clearKey() {
        zero(master)
        master = null
        // Epoch is bumped on lock too so any AuthorizationToken captured
        // pre-lock does not equal the next unlock's token.
        epoch.incrementAndGet()
    }

    override suspend fun rewrapAfterInvalidation(
        activity: FragmentActivity,
        prompt: BiometricPrompt.PromptInfo,
        survivingFactor: VaultKeyProvider.Factor,
    ): RewrapResult = rewrapWith(survivingFactor) { f, cipher -> biometric.authenticate(activity, prompt, f, cipher) }

    // ---- test-only entry points ---------------------------------------
    //
    // Same orchestration as the public API but with the biometric prompt
    // bypassed — the injected auth lambda returns `AuthResult.Success(cipher)`
    // unchanged. Called from `VaultKeyProviderImplTest` on the JVM.

    internal suspend fun setupNoUi(existingMaster: ByteArray? = null): SetupResult =
        setupWith(existingMaster) { _, cipher -> AuthResult.Success(cipher) }

    internal suspend fun unlockNoUi(
        factor: VaultKeyProvider.Factor,
        authenticate: suspend (VaultKeyProvider.Factor, Cipher) -> AuthResult = { _, cipher ->
            AuthResult.Success(cipher)
        },
    ): UnlockResult = unlockWith(factor, authenticate)

    internal suspend fun rewrapNoUi(survivingFactor: VaultKeyProvider.Factor): RewrapResult =
        rewrapWith(survivingFactor) { _, cipher -> AuthResult.Success(cipher) }

    private suspend fun setupWith(
        existingMaster: ByteArray?,
        auth: AuthenticateFn,
    ): SetupResult =
        recoveryAdmission?.guarded(SetupResult.Failed(RECOVERY_BUSY), SetupResult.UserCancelled) {
            setupAdmitted(existingMaster, auth)
        } ?: setupAdmitted(existingMaster, auth)

    private suspend fun unlockWith(
        factor: VaultKeyProvider.Factor,
        auth: AuthenticateFn,
    ): UnlockResult =
        recoveryAdmission?.guarded(UnlockResult.Failed(RECOVERY_BUSY), UnlockResult.UserCancelled) {
            unlockAdmitted(factor, auth)
        } ?: unlockAdmitted(factor, auth)

    private suspend fun rewrapWith(
        survivingFactor: VaultKeyProvider.Factor,
        auth: AuthenticateFn,
    ): RewrapResult =
        recoveryAdmission?.guarded(RewrapResult.Failed(RECOVERY_BUSY), RewrapResult.UserCancelled) {
            rewrapAdmitted(survivingFactor, auth)
        } ?: rewrapAdmitted(survivingFactor, auth)

    // ---- shared orchestration -----------------------------------------

    /**
     * [existingMaster] non-null (skein-v9g) adopts those 32 bytes as
     * `master_key_material` instead of generating fresh ones — the
     * passphrase-import / device-migration path. Everything else about the
     * flow is identical, including the refusal once an envelope exists, so
     * an import can never overwrite a live vault's Layer-0 aliases. The
     * array is copied, never retained: the caller keeps ownership of the
     * buffer it passed in, and the copy this method makes is zeroed in the
     * same `finally` that zeroes a generated master.
     */
    private suspend fun setupAdmitted(
        existingMaster: ByteArray?,
        auth: AuthenticateFn,
    ): SetupResult {
        if (existingMaster != null && existingMaster.size != MASTER_KEY_LEN) {
            return SetupResult.Failed("imported master key has the wrong length")
        }
        // skein-txrh: setup is destructive for the Layer-0 aliases (deleted
        // and recreated below), so refuse it outright once a wrapped master
        // exists — a second setup would strand the vault.db that master
        // keys. A corrupt envelope is refused too: only a user-initiated
        // reset may discard it.
        val existing =
            try {
                storage.readActive()
            } catch (e: MasterKeyStorageException) {
                return SetupResult.Failed(e.kind.reason)
            }
        if (existing != null) return SetupResult.AlreadyInitialised

        // §3.2: BOTH factors must be provisioned from day one so recovery
        // never depends on lazily-created state. NoBiometricEnrolled is
        // surfaced early — DEVICE_CREDENTIAL alone is not a valid setup
        // (biometric enrolment is an OS precondition for enrolling the
        // credential factor on modern Android anyway).
        when (biometric.canAuthenticate(VaultKeyProvider.Factor.BIOMETRIC)) {
            is CanAuthenticate.NoneEnrolled -> return SetupResult.NoBiometricEnrolled
            is CanAuthenticate.HardwareUnavailable ->
                return SetupResult.Failed("biometric hardware unavailable")
            is CanAuthenticate.Unknown -> Unit
            CanAuthenticate.Yes -> Unit
        }

        val strongBoxAvailable = keystore.hasStrongBox()
        val strongBoxBacked =
            tryCreateBothKeys(strongBoxAvailable)
                ?: return SetupResult.Failed("failed to create Layer-0 Keystore entries")

        // A copy either way, so the `finally` below can zero it unconditionally
        // without ever touching a buffer the caller still owns.
        val newMaster = existingMaster?.copyOf() ?: ByteArray(MASTER_KEY_LEN).also(random::nextBytes)
        try {
            val bioWrap =
                when (val attempt = wrapUnder(VaultKeyProvider.Factor.BIOMETRIC, newMaster, auth)) {
                    is WrapAttempt.Wrapped -> attempt.wrap
                    WrapAttempt.UserCancelled -> {
                        if (!cleanupOnSetupFail()) {
                            return SetupResult.Failed("failed to clean up Layer-0 Keystore entries")
                        }
                        return SetupResult.UserCancelled
                    }
                    is WrapAttempt.Rejected -> {
                        // skein-f9ls: a keystore rejection (e.g.
                        // UserNotAuthenticatedException) used to propagate
                        // out of setup() uncaught, orphaning both freshly
                        // created aliases with no envelope ever written.
                        // Clean them up exactly like a user cancel.
                        cleanupOnSetupFail()
                        return SetupResult.Failed(
                            "${factorLabel(VaultKeyProvider.Factor.BIOMETRIC)} wrap rejected by keystore: " +
                                attempt.exceptionSimpleName,
                        )
                    }
                }
            val credWrap =
                when (val attempt = wrapUnder(VaultKeyProvider.Factor.DEVICE_CREDENTIAL, newMaster, auth)) {
                    is WrapAttempt.Wrapped -> attempt.wrap
                    WrapAttempt.UserCancelled -> {
                        if (!cleanupOnSetupFail()) {
                            return SetupResult.Failed("failed to clean up Layer-0 Keystore entries")
                        }
                        return SetupResult.UserCancelled
                    }
                    is WrapAttempt.Rejected -> {
                        cleanupOnSetupFail()
                        return SetupResult.Failed(
                            "${factorLabel(VaultKeyProvider.Factor.DEVICE_CREDENTIAL)} wrap rejected by keystore: " +
                                attempt.exceptionSimpleName,
                        )
                    }
                }

            val version =
                try {
                    storage.writeInitial(
                        MasterKeyRow(
                            keyVersion = 1,
                            wrappedBytesBiometric = bioWrap.wrappedBytes,
                            wrapIvBiometric = bioWrap.iv,
                            wrapTagBiometric = null,
                            wrappedBytesCredential = credWrap.wrappedBytes,
                            wrapIvCredential = credWrap.iv,
                            wrapTagCredential = null,
                            createdAt = clock(),
                            strongBoxBacked = strongBoxBacked,
                        ),
                    )
                } catch (e: MasterKeyStorageException) {
                    // Nothing persisted: the freshly created aliases wrap a
                    // master that is about to be zeroed, so drop them too.
                    cleanupOnSetupFail()
                    return SetupResult.Failed(e.kind.reason)
                }
            return if (strongBoxBacked) {
                SetupResult.Success(version, strongBoxBacked = true)
            } else {
                SetupResult.StrongBoxUnavailableFallback(version)
            }
        } finally {
            zero(newMaster)
        }
    }

    private suspend fun unlockAdmitted(
        factor: VaultKeyProvider.Factor,
        auth: AuthenticateFn,
    ): UnlockResult {
        val row =
            (
                try {
                    storage.readActive()
                } catch (e: MasterKeyStorageException) {
                    return UnlockResult.Failed(e.kind.reason)
                }
            ) ?: return UnlockResult.NotInitialised
        row.recoveryRecord?.let { return unlockRecovery(it, factor, auth) }
        val alias = aliasFor(factor)
        val iv =
            ivFor(row, factor)
                ?: return UnlockResult.Failed("no wrapped bytes for requested factor")
        val wrapped =
            wrappedBytesFor(row, factor)
                ?: return UnlockResult.Failed("no wrapped bytes for requested factor")

        val cipher =
            try {
                keystore.decryptCipher(alias, iv)
            } catch (_: KeyMaterialMissingException) {
                return UnlockResult.KeyMaterialGone(factor)
            } catch (_: KeyPermanentlyInvalidatedException) {
                return UnlockResult.KeyPermanentlyInvalidated(factor)
            } catch (t: Throwable) {
                if (isDeviceLockedFailure(t)) return UnlockResult.DeviceLocked
                return UnlockResult.Failed("cipher init failed: ${t.javaClass.simpleName}")
            }
        val authorized =
            when (val r = auth(factor, cipher)) {
                is AuthResult.Success -> r.cipher
                AuthResult.UserCancelled -> return UnlockResult.UserCancelled
                is AuthResult.Error -> return UnlockResult.Failed("biometric error code=${r.code}")
            }
        val bytes =
            try {
                authorized.doFinal(wrapped)
            } catch (_: KeyPermanentlyInvalidatedException) {
                return UnlockResult.KeyPermanentlyInvalidated(factor)
            } catch (t: Throwable) {
                return UnlockResult.Failed("unwrap failed: ${t.javaClass.simpleName}")
            }
        zero(master)
        master = bytes
        return UnlockResult.Success(AuthorizationToken(epoch.incrementAndGet()))
    }

    /** Reads v2 only. It cannot activate staged bytes, create aliases, rewrap, or bypass authentication. */
    private suspend fun unlockRecovery(
        record: RecoveryMasterKeyRecord,
        factor: VaultKeyProvider.Factor,
        auth: AuthenticateFn,
    ): UnlockResult {
        val envelope = record.decode()
        val isBiometric = factor == VaultKeyProvider.Factor.BIOMETRIC
        val wrap = if (isBiometric) envelope.biometric else envelope.credential
        val cipher =
            try {
                keystore.decryptCipher(envelope.alias(isBiometric), wrap.iv)
            } catch (_: KeyMaterialMissingException) {
                return UnlockResult.KeyMaterialGone(factor)
            } catch (_: KeyPermanentlyInvalidatedException) {
                return UnlockResult.KeyPermanentlyInvalidated(factor)
            } catch (t: Throwable) {
                if (isDeviceLockedFailure(t)) return UnlockResult.DeviceLocked
                return UnlockResult.Failed("cipher init failed: ${t.javaClass.simpleName}")
            }
        val authorized =
            when (val result = auth(factor, cipher)) {
                is AuthResult.Success -> result.cipher
                AuthResult.UserCancelled -> return UnlockResult.UserCancelled
                is AuthResult.Error -> return UnlockResult.Failed("biometric error code=${result.code}")
            }
        currentCoroutineContext().ensureActive()
        if (authorized !== cipher) return UnlockResult.Failed("authenticated cipher mismatch")
        val active =
            try {
                storage.readActive()?.recoveryRecord
            } catch (failure: MasterKeyStorageException) {
                return UnlockResult.Failed(failure.kind.reason)
            }
        if (active != record) return UnlockResult.Failed("key envelope changed during authentication")
        val bytes =
            try {
                // Bind the factor, UUID aliases and hardware/generation metadata from this exact
                // decoded record. A valid checksum alone is never authentication of that header.
                cipher.updateAAD(envelope.authenticationData(isBiometric))
                cipher.doFinal(wrap.ciphertext)
            } catch (_: KeyPermanentlyInvalidatedException) {
                return UnlockResult.KeyPermanentlyInvalidated(factor)
            } catch (t: Throwable) {
                return UnlockResult.Failed("unwrap failed: ${t.javaClass.simpleName}")
            }
        var transferred = false
        try {
            currentCoroutineContext().ensureActive()
            if (bytes.size != MASTER_KEY_LEN) return UnlockResult.Failed("unwrapped master key has the wrong length")
            zero(master)
            master = bytes
            transferred = true
            return UnlockResult.Success(AuthorizationToken(epoch.incrementAndGet()))
        } finally {
            if (!transferred) zero(bytes)
        }
    }

    private suspend fun rewrapAdmitted(
        survivingFactor: VaultKeyProvider.Factor,
        auth: AuthenticateFn,
    ): RewrapResult {
        val row =
            (
                try {
                    storage.readActive()
                } catch (e: MasterKeyStorageException) {
                    return RewrapResult.Failed(e.kind.reason)
                }
            ) ?: return RewrapResult.Failed("no active master row")
        // The legacy path deletes/recreates fixed v1 aliases before persisting. It must never
        // consume a v2 record or downgrade its authenticated metadata, even with a surviving factor.
        if (row.recoveryRecord != null) return RewrapResult.Failed("recovery envelope requires staged recovery")
        val survivingIv =
            ivFor(row, survivingFactor)
                ?: return RewrapResult.Failed("no wrapped bytes for surviving factor")
        val survivingWrapped =
            wrappedBytesFor(row, survivingFactor)
                ?: return RewrapResult.Failed("no wrapped bytes for surviving factor")

        val cipher =
            try {
                keystore.decryptCipher(aliasFor(survivingFactor), survivingIv)
            } catch (_: KeyMaterialMissingException) {
                return RewrapResult.KeyMaterialGone(survivingFactor)
            } catch (_: KeyPermanentlyInvalidatedException) {
                return RewrapResult.BothFactorsInvalidated
            } catch (t: Throwable) {
                return RewrapResult.Failed("cipher init failed: ${t.javaClass.simpleName}")
            }
        val authorized =
            when (val r = auth(survivingFactor, cipher)) {
                is AuthResult.Success -> r.cipher
                AuthResult.UserCancelled -> return RewrapResult.UserCancelled
                is AuthResult.Error -> return RewrapResult.Failed("biometric error code=${r.code}")
            }

        val recoveredMaster: ByteArray =
            try {
                authorized.doFinal(survivingWrapped)
            } catch (_: KeyPermanentlyInvalidatedException) {
                return RewrapResult.BothFactorsInvalidated
            } catch (t: Throwable) {
                return RewrapResult.Failed("unwrap failed: ${t.javaClass.simpleName}")
            }
        // Ownership of `recoveredMaster` transfers to the `master` field on
        // success (skein-22su) — the same in-memory slot `unlock()`
        // populates. Only zero it here on a path that does NOT reach
        // `RewrapResult.Success`; the caller (UnlockManager) zeroes it via
        // `lock()` once ownership has transferred.
        var ownershipTransferred = false
        try {
            val deadFactor = otherFactor(survivingFactor)
            keystore.deleteEntry(aliasFor(deadFactor))
            keystore.createKey(aliasFor(deadFactor), deadFactor, row.strongBoxBacked)

            val newWrap =
                when (val attempt = wrapUnder(deadFactor, recoveredMaster, auth)) {
                    is WrapAttempt.Wrapped -> attempt.wrap
                    WrapAttempt.UserCancelled -> return RewrapResult.UserCancelled
                    // skein-f9ls: same gap as setup()'s wrapUnder call, on the
                    // shared function — a keystore rejection here used to
                    // escape rewrapWith() uncaught instead of a typed Failed.
                    // The envelope still holds the previous generation (the
                    // surviving factor keeps working); the next recovery
                    // attempt starts over from step 1, same as any other
                    // Failed outcome from this method.
                    is WrapAttempt.Rejected ->
                        return RewrapResult.Failed(
                            "${factorLabel(deadFactor)} wrap rejected by keystore: ${attempt.exceptionSimpleName}",
                        )
                }

            val newVersion =
                try {
                    storage.rewrap(
                        currentVersion = row.keyVersion,
                        rewrappedFactor = deadFactor,
                        wrappedBytes = newWrap.wrappedBytes,
                        iv = newWrap.iv,
                        tag = null,
                        now = clock(),
                    )
                } catch (e: MasterKeyStorageException) {
                    // §3.7 row 2: the envelope still holds the previous
                    // generation, whose surviving factor keeps working; the
                    // next recovery attempt starts over from step 1.
                    return RewrapResult.Failed(e.kind.reason)
                }
            val mintedEpoch = epoch.incrementAndGet()
            zero(master)
            master = recoveredMaster
            ownershipTransferred = true
            return RewrapResult.Success(newVersion, AuthorizationToken(mintedEpoch))
        } finally {
            if (!ownershipTransferred) {
                zero(recoveredMaster)
            }
        }
    }

    private fun tryCreateBothKeys(strongBoxAvailable: Boolean): Boolean? {
        val aliases =
            listOf(
                ALIAS_BIOMETRIC to VaultKeyProvider.Factor.BIOMETRIC,
                ALIAS_CREDENTIAL to VaultKeyProvider.Factor.DEVICE_CREDENTIAL,
            )

        fun createAll(requireStrongBox: Boolean) {
            aliases.forEach { (alias, factor) ->
                keystore.deleteEntry(alias)
                keystore.createKey(alias, factor, requireStrongBox = requireStrongBox)
            }
        }

        if (strongBoxAvailable) {
            try {
                createAll(requireStrongBox = true)
                return true
            } catch (_: StrongBoxUnavailableException) {
                if (!cleanupOnSetupFail()) return null
            } catch (_: Throwable) {
                cleanupOnSetupFail()
                return null
            }
        }
        return try {
            createAll(requireStrongBox = false)
            false
        } catch (_: Throwable) {
            cleanupOnSetupFail()
            null
        }
    }

    private fun cleanupOnSetupFail(): Boolean {
        var allDeleted = true
        for (alias in listOf(ALIAS_BIOMETRIC, ALIAS_CREDENTIAL)) {
            try {
                keystore.deleteEntry(alias)
            } catch (_: Throwable) {
                allDeleted = false
            }
        }
        return allDeleted
    }

    /**
     * Wraps [masterBytes] under [factor]'s Layer-0 alias. Returns
     * [WrapAttempt.Rejected] (never throws) when the authorised cipher's
     * `doFinal` is rejected by the keystore (skein-f9ls secondary defect):
     * previously that exception propagated out of `setup()` / `rewrapWith()`
     * uncaught, past `cleanupOnSetupFail()`, orphaning the freshly created
     * Layer-0 aliases. [WrapAttempt.Rejected.exceptionSimpleName] is the
     * exception's class name ONLY — never its message, which on some
     * providers can echo constructor arguments — so no key material or
     * keystore-internal detail reaches a `Failed(reason)` the UI might log.
     */
    private suspend fun wrapUnder(
        factor: VaultKeyProvider.Factor,
        masterBytes: ByteArray,
        auth: AuthenticateFn,
    ): WrapAttempt {
        val cipher: Cipher =
            try {
                keystore.encryptCipher(aliasFor(factor))
            } catch (_: KeyPermanentlyInvalidatedException) {
                return WrapAttempt.UserCancelled
            }
        val authorized =
            when (val r = auth(factor, cipher)) {
                is AuthResult.Success -> r.cipher
                AuthResult.UserCancelled -> return WrapAttempt.UserCancelled
                is AuthResult.Error -> return WrapAttempt.UserCancelled
            }
        val wrapped =
            try {
                authorized.doFinal(masterBytes)
            } catch (t: Throwable) {
                return WrapAttempt.Rejected(t.javaClass.simpleName)
            }
        val iv = authorized.iv ?: error("Cipher did not expose an IV after doFinal")
        return WrapAttempt.Wrapped(Wrap(wrapped, iv))
    }

    private fun factorLabel(factor: VaultKeyProvider.Factor): String =
        when (factor) {
            VaultKeyProvider.Factor.BIOMETRIC -> "biometric"
            VaultKeyProvider.Factor.DEVICE_CREDENTIAL -> "device credential"
        }

    private fun aliasFor(factor: VaultKeyProvider.Factor): String =
        when (factor) {
            VaultKeyProvider.Factor.BIOMETRIC -> ALIAS_BIOMETRIC
            VaultKeyProvider.Factor.DEVICE_CREDENTIAL -> ALIAS_CREDENTIAL
        }

    private fun ivFor(
        row: MasterKeyRow,
        factor: VaultKeyProvider.Factor,
    ): ByteArray? =
        when (factor) {
            VaultKeyProvider.Factor.BIOMETRIC -> row.wrapIvBiometric
            VaultKeyProvider.Factor.DEVICE_CREDENTIAL -> row.wrapIvCredential
        }

    private fun wrappedBytesFor(
        row: MasterKeyRow,
        factor: VaultKeyProvider.Factor,
    ): ByteArray? =
        when (factor) {
            VaultKeyProvider.Factor.BIOMETRIC -> row.wrappedBytesBiometric
            VaultKeyProvider.Factor.DEVICE_CREDENTIAL -> row.wrappedBytesCredential
        }

    private fun otherFactor(f: VaultKeyProvider.Factor): VaultKeyProvider.Factor =
        when (f) {
            VaultKeyProvider.Factor.BIOMETRIC -> VaultKeyProvider.Factor.DEVICE_CREDENTIAL
            VaultKeyProvider.Factor.DEVICE_CREDENTIAL -> VaultKeyProvider.Factor.BIOMETRIC
        }

    private fun zero(bytes: ByteArray?) {
        if (bytes == null) return
        java.util.Arrays.fill(bytes, 0)
    }

    private data class Wrap(
        val wrappedBytes: ByteArray,
        val iv: ByteArray,
    )

    /** Outcome of [wrapUnder] — see its KDoc for the [Rejected] case. */
    private sealed class WrapAttempt {
        data class Wrapped(
            val wrap: Wrap,
        ) : WrapAttempt()

        /** User dismissed the prompt, or the cipher init itself was invalidated. */
        object UserCancelled : WrapAttempt()

        /** [exceptionSimpleName] only — never the exception's message. */
        data class Rejected(
            val exceptionSimpleName: String,
        ) : WrapAttempt()
    }

    /** Test-only accessor for asserting the master `ByteArray` was zeroed on `lock()`. */
    internal fun masterForTest(): ByteArray? = master

    /** Test-only accessor for the current epoch counter. */
    internal fun epochForTest(): Long = epoch.get()

    public companion object {
        private const val RECOVERY_BUSY = "vault recovery or reset in progress"
        internal const val ALIAS_BIOMETRIC: String = "skein_master_bio_v1"
        internal const val ALIAS_CREDENTIAL: String = "skein_master_cred_v1"
        internal const val MASTER_KEY_LEN: Int = 32
    }
}

/**
 * Signature of the biometric-authorisation step. Real code passes
 * [BiometricAuthenticator.authenticate] (curried on activity+prompt);
 * tests pass a lambda that returns `AuthResult.Success(cipher)` unchanged.
 */
private typealias AuthenticateFn = suspend (VaultKeyProvider.Factor, Cipher) -> AuthResult

/**
 * skein-9psb: true iff [t] is the platform reporting "the device is
 * currently locked" (equivalently: "the user has not authenticated within
 * the key's validity window") for a `setUnlockedDeviceRequired`/per-use-auth
 * Layer-0 alias — never a real cipher/key defect. Matched structurally —
 * exception type, and where available the typed `requiresUserAuthentication()`
 * accessor — NEVER by message text, which could carry caller-supplied
 * content (spec §9).
 *
 * Two shapes are recognised, both confirmed against this project's
 * min/target SDK range (30-37, `app/build.gradle.kts`):
 *  - [UserNotAuthenticatedException] (public API since 23, so always on the
 *    classpath at minSdk 30 — no version gate needed): `Cipher.init`'s
 *    declared `throws InvalidKeyException` is satisfied by this subclass,
 *    which is what the device-locked / auth-window-expired condition has
 *    surfaced as since keystore1. Matched directly by type.
 *  - `android.security.KeyStoreException` (public API since 33 — confirmed
 *    via `android-37.0`'s `api-versions.xml`; NOT available on this
 *    project's API 30-32 floor) reporting `requiresUserAuthentication() ==
 *    true`. HARDWARE-VERIFIED (bd skein-9psb, Pixel 9 Pro Fold) as the
 *    literal class `t.javaClass.simpleName` observed for this exact race.
 *    Its constructor is package-private to `android.security` (`javap
 *    android.security.KeyStoreException`), so it cannot be constructed from
 *    this module's tests — matched here by exact class name + reflection on
 *    the typed accessor, rather than a direct `is`/`catch` type reference,
 *    which would risk the verifier eagerly resolving (and failing to find)
 *    a type that does not exist below API 33 even on a device where this
 *    branch is never taken.
 */
internal fun isDeviceLockedFailure(t: Throwable): Boolean {
    if (t is UserNotAuthenticatedException) return true
    if (t.javaClass.name != ANDROID_KEYSTORE_EXCEPTION_CLASS_NAME) return false
    return runCatching {
        t.javaClass.getMethod("requiresUserAuthentication").invoke(t) as? Boolean
    }.getOrNull() == true
}

private const val ANDROID_KEYSTORE_EXCEPTION_CLASS_NAME = "android.security.KeyStoreException"
