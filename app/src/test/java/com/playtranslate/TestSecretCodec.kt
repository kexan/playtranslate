package com.playtranslate

import com.playtranslate.security.SecretCodec

/**
 * Reversible, inspectable stand-in for AndroidKeyStore AES-GCM, shared by the
 * Jiten prefs/repository tests. The blob embeds the [context] (`"enc:<slot>|<plaintext>"`)
 * so the fake models the real cipher's per-slot AAD binding: a value encrypted
 * for one preference key won't decrypt under another.
 *
 * [encrypt] returns null when [encryptWorks] is false (a broken keystore);
 * [decrypt] returns null when [decryptWorks] is false (key lost after a value
 * was already encrypted).
 */
class TestSecretCodec(
    var encryptWorks: Boolean = true,
    var decryptWorks: Boolean = true,
) : SecretCodec {
    override fun encrypt(context: String, plaintext: String): String? =
        if (encryptWorks) enc(context, plaintext) else null

    override fun decrypt(context: String, stored: String): String? {
        val prefix = "$PREFIX$context|"
        return if (decryptWorks && stored.startsWith(prefix)) stored.removePrefix(prefix) else null
    }

    companion object {
        const val PREFIX = "enc:"
        fun enc(context: String, plaintext: String) = "$PREFIX$context|$plaintext"
    }
}
