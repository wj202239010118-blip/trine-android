package com.wangzan101.mika.settings

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Password proof and end-to-end encryption for the account-scoped settings vault. */
object AccountVaultCrypto {
    private const val VERIFIER_ITERATIONS = 100_000
    private const val VAULT_ITERATIONS = 310_000
    private const val KEY_BITS = 256
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val VAULT_LABEL = "trine-account-vault-v1"

    fun randomSalt(): String = ByteArray(32).also(SecureRandom()::nextBytes).toHex()

    /** Matches the Worker's PBKDF2 password hash without sending the password over the network. */
    fun passwordVerifier(password: String, accountSalt: String): String = pbkdf2(
        password.toCharArray(), accountSalt.toByteArray(Charsets.UTF_8), VERIFIER_ITERATIONS,
    ).toHex()

    /** The server never receives this key. A distinct salt and domain label prevent reuse of [passwordVerifier]. */
    fun deriveVaultKey(password: String, vaultSalt: String): ByteArray = pbkdf2(
        password.toCharArray(),
        "$VAULT_LABEL:${vaultSalt.trim().lowercase()}".toByteArray(Charsets.UTF_8),
        VAULT_ITERATIONS,
    )

    fun encrypt(vaultKey: ByteArray, plain: ByteArray, accountId: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(vaultKey, "AES"))
        cipher.updateAAD(additionalData(accountId))
        val sealed = ByteArray(IV_BYTES + cipher.getOutputSize(plain.size))
        cipher.iv.copyInto(sealed)
        val written = cipher.doFinal(plain, 0, plain.size, sealed, IV_BYTES)
        return Base64.getEncoder().encodeToString(sealed.copyOf(IV_BYTES + written))
    }

    fun decrypt(vaultKey: ByteArray, encoded: String, accountId: String): ByteArray {
        val sealed = Base64.getDecoder().decode(encoded)
        require(sealed.size > IV_BYTES) { "加密密钥库内容过短" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(vaultKey, "AES"), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        cipher.updateAAD(additionalData(accountId))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    private fun pbkdf2(password: CharArray, salt: ByteArray, iterations: Int): ByteArray = try {
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password, salt, iterations, KEY_BITS)).encoded
    } finally {
        password.fill('\u0000')
    }

    private fun additionalData(accountId: String) = "$VAULT_LABEL:$accountId".toByteArray(Charsets.UTF_8)
    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
