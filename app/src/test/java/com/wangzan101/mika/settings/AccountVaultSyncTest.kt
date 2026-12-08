package com.wangzan101.mika.settings

import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountVaultSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private class ReverseCipher : KeyCipher {
        override fun encrypt(plain: ByteArray) = plain.reversedArray()
        override fun decrypt(data: ByteArray) = data.reversedArray()
    }

    private fun json(value: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("content-type", "application/json")
        .setBody(value)

    @Test fun encryptedVaultRoundTripsToAnotherDeviceWithoutPlaintextOnWire() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val localKey = SecretKeySpec(ByteArray(32) { 11 }, "AES")
        val sourceProviders = ProviderStore(tmp.newFolder("source"), AesGcmKeyCipher { localKey })
        val provider = sourceProviders.connect(
            "DeepSeek", ProviderConfig.Kind.OpenAiCompat, "https://api.deepseek.com",
            "sk-source-secret", emptyList(), untested = true,
        )
        val sourceMcp = McpServerStore(tmp.newFolder("mcp-a"), ReverseCipher(), OkHttpClient())
        sourceMcp.add(
            McpServerConfig(name = "device-sync", url = server.url("/mcp").toString(), allowLocalHttp = true),
            "old-token",
        ).getOrThrow()
        val source = AccountVaultSync(tmp.newFolder("vault-a"), sourceProviders, sourceMcp, ReverseCipher())

        server.enqueue(json("""{"salt":"00112233445566778899aabbccddeeff","iterations":100000}"""))
        server.enqueue(json("""{"ok":true,"token":"new-token","username":"owner"}"""))
        server.enqueue(json("""{"ok":true,"id":"account-1","username":"owner"}"""))
        server.enqueue(json("""{"exists":false,"revision":0}"""))
        server.enqueue(json("""{"ok":true,"revision":1}"""))

        source.connect("owner", "password123").getOrThrow()
        val uploaded = (1..5).map { server.takeRequest().body.readUtf8() }.last()
        assertFalse(uploaded.contains("sk-source-secret"))
        val uploadedRoot = Json.parseToJsonElement(uploaded).jsonObject
        val uploadedSalt = uploadedRoot.getValue("salt").jsonPrimitive.content
        val payload = uploadedRoot.getValue("payload").jsonPrimitive.content
        assertTrue(payload.isNotBlank())
        assertEquals("new-token", sourceMcp.token(sourceMcp.servers.value.single().id))
        assertTrue(source.state.value.configured)

        val targetProviders = ProviderStore(tmp.newFolder("target"), AesGcmKeyCipher { localKey })
        val targetMcp = McpServerStore(tmp.newFolder("mcp-b"), ReverseCipher(), OkHttpClient())
        targetMcp.add(
            McpServerConfig(name = "device-sync", url = server.url("/mcp").toString(), allowLocalHttp = true),
            "new-token",
        ).getOrThrow()
        val target = AccountVaultSync(tmp.newFolder("vault-b"), targetProviders, targetMcp, ReverseCipher())
        server.enqueue(json("""{"salt":"00112233445566778899aabbccddeeff","iterations":100000}"""))
        server.enqueue(json("""{"ok":true,"token":"new-token-2","username":"owner"}"""))
        server.enqueue(json("""{"ok":true,"id":"account-1","username":"owner"}"""))
        server.enqueue(json(buildJsonObject {
            put("exists", true)
            put("salt", uploadedSalt)
            put("revision", 1)
            put("payload", payload)
        }.toString()))

        target.connect("owner", "password123").getOrThrow()
        assertEquals("sk-source-secret", targetProviders.providerKey(provider.id))
        assertEquals(1, target.state.value.keyCount)
        assertEquals(1, target.state.value.revision)
        server.shutdown()
    }

    @Test fun accountRegistrationAutoConnectsServiceAndSignOutClearsDeviceSession() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val localKey = SecretKeySpec(ByteArray(32) { 22 }, "AES")
        val providers = ProviderStore(tmp.newFolder("register-providers"), AesGcmKeyCipher { localKey })
        providers.connect(
            "DeepSeek", ProviderConfig.Kind.OpenAiCompat, "https://api.deepseek.com",
            "sk-local-secret", emptyList(), untested = true,
        )
        val mcp = McpServerStore(tmp.newFolder("register-mcp"), ReverseCipher(), OkHttpClient())
        var signedOutDevice = false
        val vault = AccountVaultSync(
            tmp.newFolder("register-vault"), providers, mcp, ReverseCipher(),
            onSignOut = { signedOutDevice = true },
            serviceUrl = server.url("/mcp").toString(),
        )

        server.enqueue(json("""{"ok":true,"token":"register-token","username":"new-owner"}"""))
        server.enqueue(json("""{"ok":true,"id":"account-2","username":"new-owner"}"""))
        server.enqueue(json("""{"exists":false,"revision":0}"""))
        server.enqueue(json("""{"ok":true,"revision":1}"""))

        vault.register("new-owner", "password123").getOrThrow()

        val config = mcp.servers.value.single()
        assertEquals(server.url("/mcp").toString(), config.url)
        assertEquals("register-token", mcp.token(config.id))
        assertEquals("new-owner", vault.state.value.account)
        assertEquals("account-2", vault.state.value.accountId)

        vault.signOut()

        assertTrue(signedOutDevice)
        assertNull(mcp.token(config.id))
        assertFalse(mcp.servers.value.single().enabled)
        assertFalse(vault.state.value.configured)
        assertEquals("", vault.state.value.accountId)
        server.shutdown()
    }

    @Test fun emailVerificationLogsInWithoutPassword() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val localKey = SecretKeySpec(ByteArray(32) { 33 }, "AES")
        val providers = ProviderStore(tmp.newFolder("email-providers"), AesGcmKeyCipher { localKey })
        val mcp = McpServerStore(tmp.newFolder("email-mcp"), ReverseCipher(), OkHttpClient())
        val vault = AccountVaultSync(
            tmp.newFolder("email-vault"), providers, mcp, ReverseCipher(),
            serviceUrl = server.url("/mcp").toString(),
        )

        server.enqueue(json("""{"ok":true,"expiresAt":"2026-12-07T12:00:00Z"}"""))
        vault.requestEmailCode("owner@example.com").getOrThrow()
        server.enqueue(json("""{"ok":true,"token":"first-token","username":"owner@example.com","accountId":"account-email"}"""))
        server.enqueue(json("""{"ok":true,"id":"account-email","username":"owner@example.com"}"""))
        vault.verifyEmailCode("owner@example.com", "123456").getOrThrow()
        val config = mcp.servers.value.single()
        assertEquals("first-token", mcp.token(config.id))
        assertEquals("owner@example.com", vault.state.value.account)
        server.shutdown()
    }

    @Test fun emailUsernameCanSignInWithPasswordWithoutMailRelay() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val localKey = SecretKeySpec(ByteArray(32) { 34 }, "AES")
        val providers = ProviderStore(tmp.newFolder("password-email-providers"), AesGcmKeyCipher { localKey })
        val mcp = McpServerStore(tmp.newFolder("password-email-mcp"), ReverseCipher(), OkHttpClient())
        val vault = AccountVaultSync(
            tmp.newFolder("password-email-vault"), providers, mcp, ReverseCipher(),
            serviceUrl = server.url("/mcp").toString(),
        )

        server.enqueue(json("""{"salt":"00112233445566778899aabbccddeeff","iterations":100000}"""))
        server.enqueue(json("""{"ok":true,"token":"password-token","username":"owner@example.com"}"""))
        server.enqueue(json("""{"ok":true,"id":"account-email-password","username":"owner@example.com"}"""))
        server.enqueue(json("""{"exists":false,"revision":0}"""))
        server.enqueue(json("""{"ok":true,"revision":1}"""))

        vault.connect("owner@example.com", "password123").getOrThrow()

        val config = mcp.servers.value.single()
        assertEquals("password-token", mcp.token(config.id))
        assertEquals("owner@example.com", vault.state.value.account)
        assertEquals("account-email-password", vault.state.value.accountId)
        server.shutdown()
    }

    @Test fun legacyAccountEndpointMovesToServerWithoutDroppingItsSession() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val localKey = SecretKeySpec(ByteArray(32) { 44 }, "AES")
        val providers = ProviderStore(tmp.newFolder("migration-providers"), AesGcmKeyCipher { localKey })
        val mcp = McpServerStore(tmp.newFolder("migration-mcp"), ReverseCipher(), OkHttpClient())
        val legacyUrl = server.url("/legacy/mcp").toString()
        val serverUrl = server.url("/server/mcp").toString()
        val old = mcp.add(McpServerConfig(name = "Trine account", url = legacyUrl, allowLocalHttp = true), "legacy-session").getOrThrow()
        val vault = AccountVaultSync(
            tmp.newFolder("migration-vault"), providers, mcp, ReverseCipher(),
            serviceUrl = serverUrl,
            legacyServiceUrl = legacyUrl,
        )

        server.enqueue(json("""{"ok":true,"expiresAt":"2026-12-08T12:00:00Z"}"""))
        vault.requestEmailCode("owner@example.com").getOrThrow()

        val migrated = mcp.servers.value.single()
        assertEquals(old.id, migrated.id)
        assertEquals(serverUrl, migrated.url)
        assertEquals("legacy-session", mcp.token(migrated.id))
        assertEquals("/server/api/auth/email-code", server.takeRequest().path)
        server.shutdown()
    }
}
