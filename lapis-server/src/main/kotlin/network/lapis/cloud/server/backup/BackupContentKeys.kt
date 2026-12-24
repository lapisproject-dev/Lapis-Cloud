package network.lapis.cloud.server.backup

import network.lapis.cloud.server.config.SecretEnv
import network.lapis.cloud.server.crypto.SecretBox
import java.util.Base64

/**
 * V1.9.388 -- the key that seals the private texts (direct messages, group chat texts, preparation notes, direct-message attachments) inside a
 * backup. Deliberately NOT `LAPIS_SECRET_ENCRYPTION_KEY`: that key is bound to this instance's own sealed columns, this one belongs to the BACKUP
 * and is kept by the operator separately from the database (whoever holds only the backup file must not be able to read the texts).
 *
 * `LAPIS_BACKUP_CONTENT_KEY` = base64 of 32 random bytes (`openssl rand -base64 32`). `LAPIS_BACKUP_CONTENT_KEY_PREVIOUS` is optional and only
 * serves to OPEN older bundles after a rotation; bundles are always sealed with the current key. A set but invalid value fails the start
 * (never a silent downgrade to "no key"). Not a data class on purpose: no `toString`/`copy` that could ever print key material. A key
 * identifier ([currentKeyId]) is the first 16 hex characters of an HMAC of the key, enough to pick the right key, useless for anything else.
 */
class BackupContentKeys private constructor(
    private val current: SecretBox,
    val currentKeyId: String,
    private val previous: SecretBox?,
    private val previousKeyId: String?,
) {
    /** The box for [keyId] (the current key, or the previous one), or `null` when this instance holds no such key. */
    fun boxFor(keyId: String?): SecretBox? =
        when (keyId) {
            currentKeyId -> current
            previousKeyId -> previous
            else -> null
        }

    fun currentBox(): SecretBox = current

    override fun toString(): String = "BackupContentKeys(keyId=$currentKeyId)"

    companion object {
        const val ENV_KEY = "LAPIS_BACKUP_CONTENT_KEY"
        const val ENV_KEY_PREVIOUS = "LAPIS_BACKUP_CONTENT_KEY_PREVIOUS"

        /** `null` when no key is configured; throws [IllegalStateException] (without the value) when one is set but unusable. */
        fun load(env: (String) -> String? = SecretEnv::get): BackupContentKeys? {
            val currentRaw = env(ENV_KEY)?.trim().orEmpty()
            val previousRaw = env(ENV_KEY_PREVIOUS)?.trim().orEmpty()
            if (currentRaw.isEmpty()) {
                check(previousRaw.isEmpty()) { "$ENV_KEY_PREVIOUS is set but $ENV_KEY is not" }
                return null
            }
            val current = box(name = ENV_KEY, raw = currentRaw)
            val previous = if (previousRaw.isEmpty()) null else box(name = ENV_KEY_PREVIOUS, raw = previousRaw)
            return BackupContentKeys(
                current = current,
                currentKeyId = keyId(current),
                previous = previous,
                previousKeyId = previous?.let { keyId(it) },
            )
        }

        /** Test/tooling entry: keys from raw 32-byte arrays. */
        fun of(
            current: ByteArray,
            previous: ByteArray? = null,
        ): BackupContentKeys {
            val currentBox = SecretBox(current)
            val previousBox = previous?.let { SecretBox(it) }
            return BackupContentKeys(
                current = currentBox,
                currentKeyId =
                    keyId(
                        currentBox,
                    ),
                previous = previousBox,
                previousKeyId =
                    previousBox?.let {
                        keyId(it)
                    },
            )
        }

        private fun box(
            name: String,
            raw: String,
        ): SecretBox {
            val bytes = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
            check(bytes != null && bytes.size == SecretBox.KEY_SIZE_BYTES) {
                "$name must be the base64 encoding of exactly ${SecretBox.KEY_SIZE_BYTES} bytes (generate with: openssl rand -base64 32)"
            }
            return SecretBox(bytes)
        }

        private fun keyId(box: SecretBox): String = box.hmacSha256Hex(purpose = "backup-content-key-id", data = "kid").take(16)
    }
}
