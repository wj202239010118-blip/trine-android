package com.wangzan101.mika.settings

import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountVaultCryptoTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun passwordProofIsStableButVaultKeyIsDomainSeparated() {
        val verifier = AccountVaultCrypto.passwordVerifier("password123", "00112233445566778899aabbccddeeff")
        assertEquals("534d63178682791ba9c4d392868e182b6db3a3854479e8f77dbf5d9577e810aa", verifier)
        val keyA = AccountVaultCrypto.deriveVaultKey("password123", "aabb")
        val keyB = AccountVaultCrypto.deriveVaultKey("password123", "aabb")
        assertArrayEquals(keyA, keyB)
        assertNotEquals(verifier, keyA.joinToString("") { "%02x".format(it) })
    }

    @Test fun vaultRoundTripBindsCiphertextToAccount() {
        val key = AccountVaultCrypto.deriveVaultKey("password123", "00112233")
        val encoded = AccountVaultCrypto.encrypt(key, "secret payload".toByteArray(), "account-a")
        assertEquals("secret payload", String(AccountVaultCrypto.decrypt(key, encoded, "account-a")))
        val failed = runCatching { AccountVaultCrypto.decrypt(key, encoded, "account-b") }.isFailure
        assertTrue(failed)
    }

    @Test fun providerVaultHydratesACompletelyNewDevice() {
        val cipherA = AesGcmKeyCipher { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
        val cipherB = AesGcmKeyCipher { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
        val source = ProviderStore(tmp.newFolder("source"), cipherA)
        val provider = source.connect(
            "DeepSeek", ProviderConfig.Kind.OpenAiCompat, "https://api.deepseek.com",
            "sk-source", emptyList(), untested = true,
        )
        val snapshot = source.exportProviderVault()

        val target = ProviderStore(tmp.newFolder("target"), cipherB)
        target.importProviderVault(snapshot, preferRemote = true)
        assertEquals("sk-source", target.providerKey(provider.id))
        assertEquals(snapshot.hash(), target.exportProviderVault().hash())
    }

    @Test fun encryptedVaultCarriesPrivateLanMirrorEndpoint() {
        val snapshot = ProviderVaultSnapshot(
            config = null,
            keys = emptyMap(),
            mirror = MirrorShareInfo("http://192.168.8.61:8765", "screen-token"),
        )
        val decoded = ProviderVaultSnapshot.decode(snapshot.encode())
        assertEquals("http://192.168.8.61:8765", decoded.mirror!!.baseUrl)
        assertEquals("screen-token", decoded.mirror!!.token)
    }

    @Test fun localKeysWinWhenTwoDevicesChangedDifferentProviders() {
        val key = SecretKeySpec(ByteArray(32) { 9 }, "AES")
        val local = ProviderStore(tmp.newFolder("local"), AesGcmKeyCipher { key })
        val remote = ProviderStore(tmp.newFolder("remote"), AesGcmKeyCipher { key })
        val one = local.connect("One", ProviderConfig.Kind.OpenAiCompat, "https://one.example", "local-one", emptyList(), untested = true)
        val two = remote.connect("Two", ProviderConfig.Kind.OpenAiCompat, "https://two.example", "remote-two", emptyList(), untested = true)

        local.importProviderVault(remote.exportProviderVault(), preferRemote = false)
        assertEquals("local-one", local.providerKey(one.id))
        assertEquals("remote-two", local.providerKey(two.id))
    }

    @Test fun remoteVaultNeverReplacesAnExistingLocalKey() {
        val key = SecretKeySpec(ByteArray(32) { 10 }, "AES")
        val local = ProviderStore(tmp.newFolder("local-same"), AesGcmKeyCipher { key })
        val remote = ProviderStore(tmp.newFolder("remote-same"), AesGcmKeyCipher { key })
        val localProvider = local.connect(
            "DeepSeek", ProviderConfig.Kind.OpenAiCompat, "https://api.deepseek.com",
            "sk-local", emptyList(), untested = true,
        )
        remote.importProviderVault(local.exportProviderVault(), preferRemote = true)
        remote.updateProviderKey(localProvider.id, "sk-remote")

        local.importProviderVault(remote.exportProviderVault(), preferRemote = false)

        assertEquals("sk-local", local.providerKey(localProvider.id))
    }
}
