package com.kinde.playground.sdk

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import au.kinde.sdk.KindeClient
import au.kinde.sdk.model.TokenType
import au.kinde.sdk.store.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** logout(): the end-session round trip, cancellation, and what is cleared. */
class LogoutTest : SdkTestBase() {

    @Before
    fun browser() = installFakeBrowser()

    private fun startLogout(f: Facade): Intent {
        f.sdk.logout()
        val started = awaitStartedForResult(f.activity)
        assertNotNull("end-session page opened", started)
        return started!!
    }

    @Test
    fun `logout opens Kinde's end-session page with the logout redirect`() {
        seedSession()
        val f = facade()

        val url = browserUrl(startLogout(f))

        assertEquals("${kinde.base}/logout", url.buildUpon().clearQuery().build().toString())
        assertEquals(LOGOUT_REDIRECT, url.getQueryParameter("redirect"))
        assertEquals(LOGOUT_REDIRECT, url.getQueryParameter("post_logout_redirect_uri"))
    }

    @Test
    fun `completing logout clears the session and notifies the listener`() {
        seedSession()
        val f = facade()
        val started = startLogout(f)

        deliverResult(f, started, Activity.RESULT_OK, Intent())

        assertTrue(awaitCondition { listener.logoutCount == 1 })
        assertFalse(client().isAuthenticated())
        assertNull(client().getToken(TokenType.ACCESS_TOKEN))
        assertNull(client().getRefreshToken())
        assertNull("session removed from storage", store().getState())
        assertNotNull("signing keys are kept", store().getKeys())
    }

    @Test
    fun `cancelling the end-session page keeps the session`() {
        val issued = seedSession()
        val f = facade()
        val started = startLogout(f)

        deliverResult(f, started, Activity.RESULT_CANCELED, null)
        idle()

        assertEquals(0, listener.logoutCount)
        assertTrue(client().isAuthenticated())
        assertEquals(issued.access, client().getToken(TokenType.ACCESS_TOKEN))
    }

    @Test
    fun `logout can be started again after a cancel`() {
        seedSession()
        val f = facade()
        deliverResult(f, startLogout(f), Activity.RESULT_CANCELED, null)

        assertNotNull(startLogout(f))
    }

    @Test
    fun `every facade hears the logout`() {
        seedSession()
        val other = RecordingListener()
        facade(other)
        val f = facade()

        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())

        assertTrue(awaitCondition { listener.logoutCount == 1 && other.logoutCount == 1 })
    }

    @Test
    fun `logout from a second activity signs out the first`() {
        seedSession()
        val first = facade()
        val second = facade(RecordingListener())

        deliverResult(second, startLogout(second), Activity.RESULT_OK, Intent())

        assertTrue(awaitCondition { listener.logoutCount == 1 })
        assertFalse(first.sdk.isAuthenticated())
    }

    @Test
    fun `logout revokes the refresh token`() {
        val issued = seedSession()
        val f = facade()
        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())

        assertTrue("requests: ${kinde.paths()}", awaitCondition { kinde.revokeRequests().isNotEmpty() })
        val form = kinde.form(kinde.revokeRequests().single())
        assertEquals(issued.refresh, form["token"])
        assertEquals("refresh_token", form["token_type_hint"])
        assertEquals(kinde.clientId, form["client_id"])
        assertFalse("Kinde no longer accepts it", issued.refresh in kinde.validRefreshTokens)
    }

    @Test
    fun `cancelling the end-session page doesn't revoke anything`() {
        val issued = seedSession()
        val f = facade()
        deliverResult(f, startLogout(f), Activity.RESULT_CANCELED, null)
        idle()
        Thread.sleep(300)

        assertTrue("requests: ${kinde.paths()}", kinde.revokeRequests().isEmpty())
        assertTrue(issued.refresh in kinde.validRefreshTokens)
    }

    @Test
    fun `logout still completes when revocation fails`() {
        seedSession()
        kinde.overrides["/oauth2/revoke"] = { okhttp3.mockwebserver.MockResponse().setResponseCode(503) }
        val f = facade()
        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())

        assertTrue(awaitCondition { listener.logoutCount == 1 })
        assertFalse(client().isAuthenticated())
        assertNull(store().getState())
        assertTrue(awaitCondition { kinde.revokeRequests().isNotEmpty() })
    }

    @Test
    fun `a revocation that didn't get through is retried on the next launch`() {
        val issued = seedSession()
        kinde.overrides["/oauth2/revoke"] = { okhttp3.mockwebserver.MockResponse().setResponseCode(503) }
        val f = facade()
        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())
        assertTrue(awaitCondition { kinde.revokeRequests().isNotEmpty() })
        idle()
        assertNotNull("kept for a retry", store().getPendingRevocations())

        kinde.overrides.remove("/oauth2/revoke")
        resetKindeClient()
        client()

        assertTrue(awaitCondition { kinde.revokeRequests().size == 2 })
        assertEquals(issued.refresh, kinde.form(kinde.revokeRequests().last())["token"])
        assertTrue(awaitCondition { store().getPendingRevocations() == null })
        assertFalse(issued.refresh in kinde.validRefreshTokens)
    }

    @Test
    fun `the token is revoked for the client that issued it, even after a restart`() {
        seedSession(clientId = "client_from_login_override")
        val f = facade()
        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())

        assertTrue(awaitCondition { kinde.revokeRequests().isNotEmpty() })
        assertEquals("client_from_login_override", kinde.form(kinde.revokeRequests().single())["client_id"])
    }

    private fun pendingTokens(): List<String> = store().getPendingRevocations()?.let { raw ->
        org.json.JSONArray(raw).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("token") } }
    } ?: emptyList()

    @Test
    fun `a second logout doesn't replace a revocation still waiting to be retried`() {
        kinde.overrides["/oauth2/revoke"] = { okhttp3.mockwebserver.MockResponse().setResponseCode(503) }
        val first = seedSession()
        val f1 = facade()
        deliverResult(f1, startLogout(f1), Activity.RESULT_OK, Intent())
        assertTrue(awaitCondition { kinde.revokeRequests().isNotEmpty() })

        val second = seedSession()
        resetKindeClient()
        val f2 = facade()
        deliverResult(f2, startLogout(f2), Activity.RESULT_OK, Intent())
        assertTrue(awaitCondition { kinde.revokeRequests().any { kinde.form(it)["token"] == second.refresh } })
        idle()
        assertEquals("both kept", setOf(first.refresh, second.refresh), pendingTokens().toSet())

        kinde.overrides.remove("/oauth2/revoke")
        resetKindeClient()
        client()

        assertTrue(awaitCondition { store().getPendingRevocations() == null })
        assertFalse(first.refresh in kinde.validRefreshTokens)
        assertFalse(second.refresh in kinde.validRefreshTokens)
    }

    @Test
    fun `a revocation Kinde rate-limits or times out is kept for a retry`() {
        for (code in listOf(429, 408)) {
            resetKindeClient()
            store().savePendingRevocations(null)
            val issued = seedSession()
            kinde.overrides["/oauth2/revoke"] = { okhttp3.mockwebserver.MockResponse().setResponseCode(code) }
            val before = kinde.revokeRequests().size
            val f = facade()
            deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())
            assertTrue(awaitCondition { kinde.revokeRequests().size > before })
            idle()

            assertEquals("HTTP $code", listOf(issued.refresh), pendingTokens())
        }
    }

    @Test
    fun `a logout from a runtime domain is revoked on the next launch, even if the app doesn't use that domain again`() {
        FakeKinde().use { other ->
            // login(domain = …) rejects a host with a port, so a runtime domain can't point at a
            // local fake. Recreate what a runtime-domain logout whose revocation failed leaves
            // behind instead: the record in that domain's store, and the SDK's index of domains
            // with pending revocations (an SDK internal, named here on purpose).
            val refresh = other.issue().refresh
            Store(context, other.domain).savePendingRevocations(
                """[{"token":"$refresh","client_id":"${other.clientId}"}]"""
            )
            context.getSharedPreferences("kinde_pending_revocation_domains", android.content.Context.MODE_PRIVATE)
                .edit().putStringSet("domains", setOf(other.domain)).commit()

            // The next launch only knows the configured domain.
            client()

            assertTrue("requests: ${other.paths()}", awaitCondition { other.revokeRequests().isNotEmpty() })
            assertEquals(refresh, other.form(other.revokeRequests().single())["token"])
            assertEquals(other.clientId, other.form(other.revokeRequests().single())["client_id"])
            assertTrue(awaitCondition { Store(context, other.domain).getPendingRevocations() == null })
            assertFalse(refresh in other.validRefreshTokens)
            assertTrue("nothing sent to the configured domain", kinde.revokeRequests().isEmpty())
        }
    }

    @Test
    fun `an unreadable pending revocation doesn't stop the app starting`() {
        seedSession()
        // Storage the SDK can't decrypt, e.g. after the app's key was lost.
        val prefs = Store::class.java.getDeclaredField("authPrefs").apply { isAccessible = true }
            .get(store()) as android.content.SharedPreferences
        prefs.edit().putString("pending_revocation", "bm90IGVuY3J5cHRlZA==").commit()

        resetKindeClient()
        val started = runCatching { client(); facade(); idle() }

        assertTrue("startup threw ${started.exceptionOrNull()}", started.isSuccess)
        assertTrue(client().isAuthenticated())
        assertEquals("left in storage", "bm90IGVuY3J5cHRlZA==", prefs.getString("pending_revocation", null))
    }

    @Test
    fun `logout still signs out and revokes when an unreadable revocation is stored`() {
        val issued = seedSession()
        val prefs = Store::class.java.getDeclaredField("authPrefs").apply { isAccessible = true }
            .get(store()) as android.content.SharedPreferences
        prefs.edit().putString("pending_revocation", "bm90IGVuY3J5cHRlZA==").commit()
        resetKindeClient()
        val f = facade()

        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())

        assertTrue(awaitCondition { listener.logoutCount == 1 })
        assertFalse(client().isAuthenticated())
        assertTrue("requests: ${kinde.paths()}", awaitCondition { kinde.revokeRequests().isNotEmpty() })
        assertEquals(issued.refresh, kinde.form(kinde.revokeRequests().last())["token"])
    }

    @Test
    fun `a logout's revocation replaces an unreadable record and is still retried`() {
        val issued = seedSession()
        val prefs = Store::class.java.getDeclaredField("authPrefs").apply { isAccessible = true }
            .get(store()) as android.content.SharedPreferences
        prefs.edit().putString("pending_revocation", "bm90IGVuY3J5cHRlZA==").commit()
        kinde.overrides["/oauth2/revoke"] = { okhttp3.mockwebserver.MockResponse().setResponseCode(503) }
        resetKindeClient()
        val f = facade()

        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())
        assertTrue(awaitCondition { kinde.revokeRequests().isNotEmpty() })
        idle()

        assertEquals("kept for a retry", listOf(issued.refresh), pendingTokens())
    }

    @Test
    fun `a runtime domain whose record can't be read stays on the startup list`() {
        FakeKinde().use { other ->
            val otherStore = Store(context, other.domain)
            val prefs = Store::class.java.getDeclaredField("authPrefs").apply { isAccessible = true }
                .get(otherStore) as android.content.SharedPreferences
            prefs.edit().putString("pending_revocation", "bm90IGVuY3J5cHRlZA==").commit()
            val index = context.getSharedPreferences("kinde_pending_revocation_domains", android.content.Context.MODE_PRIVATE)
            index.edit().putStringSet("domains", setOf(other.domain)).commit()

            client()
            idle()

            assertTrue("nothing could be sent", other.revokeRequests().isEmpty())
            assertEquals("kept for later launches", setOf(other.domain), index.getStringSet("domains", null))
            assertEquals("record left untouched", "bm90IGVuY3J5cHRlZA==", prefs.getString("pending_revocation", null))
        }
    }

    /** Wraps the client's own preferences: [onPendingCommit] decides what commit() of the pending record does. */
    private fun hookPendingWrites(onPendingCommit: (write: () -> Boolean) -> Boolean) {
        val clientStore = KindeClient::class.java.getDeclaredField("store").apply { isAccessible = true }.get(client())
        val field = Store::class.java.getDeclaredField("authPrefs").apply { isAccessible = true }
        val real = field.get(clientStore) as SharedPreferences
        field.set(clientStore, object : SharedPreferences by real {
            override fun edit(): SharedPreferences.Editor {
                val editor = real.edit()
                return object : SharedPreferences.Editor by editor {
                    var pending = false
                    override fun putString(key: String?, value: String?) = apply {
                        pending = pending || key == "pending_revocation"
                        editor.putString(key, value)
                    }
                    override fun remove(key: String?) = apply {
                        pending = pending || key == "pending_revocation"
                        editor.remove(key)
                    }
                    override fun commit() = if (pending) onPendingCommit { editor.commit() } else editor.commit()
                }
            }
        })
    }

    @Test
    fun `a revocation that can't be saved is still sent once`() {
        val issued = seedSession()
        val f = facade()
        // commit() reports a failed write, as it does when the disk is full.
        hookPendingWrites { false }

        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())

        assertTrue(awaitCondition { listener.logoutCount == 1 })
        assertTrue("requests: ${kinde.paths()}", awaitCondition { kinde.revokeRequests().isNotEmpty() })
        assertEquals(issued.refresh, kinde.form(kinde.revokeRequests().single())["token"])
    }

    @Test
    fun `the domain is on the startup list whenever its record is in storage`() {
        seedSession()
        val f = facade()
        val index = context.getSharedPreferences("kinde_pending_revocation_domains", android.content.Context.MODE_PRIVATE)
        // Whether the domain is listed at each write of the record: first saving it, then clearing it.
        val listed = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        hookPendingWrites { write ->
            listed += kinde.domain in index.getStringSet("domains", emptySet()).orEmpty()
            write()
        }

        deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())

        assertTrue("record writes: $listed", awaitCondition { listed.size == 2 })
        assertEquals(listOf(true, true), listed.toList())
        assertTrue("unlisted once cleared", awaitCondition { index.getStringSet("domains", emptySet()).orEmpty().isEmpty() })
    }

    /** The startup list as Android keeps it: a failed commit() still changes memory, but not the disk. */
    private inner class StartupList {
        private val real = context.getSharedPreferences("kinde_pending_revocation_domains", android.content.Context.MODE_PRIVATE)
        @Volatile var failWrites = false
        @Volatile var memory = emptySet<String>()
        @Volatile var disk = emptySet<String>()

        /** Makes the current client use this list. */
        fun install() {
            val prefs = object : SharedPreferences by real {
                override fun getStringSet(key: String?, defValues: MutableSet<String>?) = memory.toMutableSet()
                override fun edit(): SharedPreferences.Editor {
                    val editor = real.edit()
                    var written = memory
                    return object : SharedPreferences.Editor by editor {
                        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { written = values.orEmpty().toSet() }
                        override fun commit(): Boolean {
                            memory = written
                            if (failWrites) return false
                            disk = written
                            return true
                        }
                    }
                }
            }
            KindeClient::class.java.getDeclaredField("revocationDomainPrefs\$delegate").apply { isAccessible = true }
                .set(client(), lazyOf<SharedPreferences>(prefs))
        }
    }

    @Test
    fun `a domain whose first listing didn't reach storage is listed by the next logout`() {
        kinde.overrides["/oauth2/revoke"] = { okhttp3.mockwebserver.MockResponse().setResponseCode(503) }
        val list = StartupList()
        val first = seedSession()
        val f1 = facade()
        list.install()
        list.failWrites = true
        deliverResult(f1, startLogout(f1), Activity.RESULT_OK, Intent())
        assertTrue(awaitCondition { kinde.revokeRequests().any { kinde.form(it)["token"] == first.refresh } })
        idle()
        assertEquals("listed in memory only", setOf(kinde.domain) to emptySet<String>(), list.memory to list.disk)

        list.failWrites = false
        val second = seedSession()
        resetKindeClient()
        val f2 = facade()
        list.install()
        deliverResult(f2, startLogout(f2), Activity.RESULT_OK, Intent())
        assertTrue(awaitCondition { kinde.revokeRequests().any { kinde.form(it)["token"] == second.refresh } })
        idle()

        assertEquals("kept for a retry", listOf(second.refresh), pendingTokens())
        assertEquals("the next launch can find it", setOf(kinde.domain), list.disk)
    }

    private val nextLoginToken = "access-token-of-the-next-login"

    /**
     * Gives the shared API client the next login's access token and keeps it there, so a
     * revocation sent at any later moment would carry it. Set directly: login(domain = …)
     * rejects a host with a port, so a test can't sign in to a second local domain.
     */
    private fun pinNextLoginToken() {
        val api = KindeClient::class.java.getDeclaredField("apiClient").apply { isAccessible = true }
            .get(client()) as au.kinde.sdk.infrastructure.ApiClient
        api.setBearerToken(nextLoginToken)
        val auths = au.kinde.sdk.infrastructure.ApiClient::class.java.getDeclaredField("apiAuthorizations")
            .apply { isAccessible = true }.get(api) as MutableMap<*, *>
        assertEquals("the shared bearer token", 1, auths.size)
        auths.clear()
    }

    private fun assertRevokedWithoutBearer(refresh: String) {
        assertTrue("requests: ${kinde.paths()}", awaitCondition { kinde.revokeRequests().isNotEmpty() })
        val request = kinde.revokeRequests().single()
        assertEquals(refresh, kinde.form(request)["token"])
        assertEquals(kinde.clientId, kinde.form(request)["client_id"])
        assertNull("no access token sent", request.getHeader("Authorization"))
    }

    @Test
    fun `a revocation that had to wait doesn't send the next login's access token`() {
        FakeKinde().use { other ->
            // Another domain's revocation is still in flight, so the logout's has to wait for it.
            val gate = java.util.concurrent.CountDownLatch(1)
            other.overrides["/oauth2/revoke"] = {
                gate.await(8, java.util.concurrent.TimeUnit.SECONDS)
                okhttp3.mockwebserver.MockResponse().setResponseCode(200)
            }
            Store(context, other.domain).savePendingRevocations(
                """[{"token":"${other.issue().refresh}","client_id":"${other.clientId}"}]"""
            )
            context.getSharedPreferences("kinde_pending_revocation_domains", android.content.Context.MODE_PRIVATE)
                .edit().putStringSet("domains", setOf(other.domain)).commit()
            try {
                val issued = seedSession()
                val f = facade()
                assertTrue(awaitCondition { other.revokeRequests().isNotEmpty() })
                deliverResult(f, startLogout(f), Activity.RESULT_OK, Intent())
                assertTrue(awaitCondition { listener.logoutCount == 1 })
                assertTrue("still waiting", kinde.revokeRequests().isEmpty())

                pinNextLoginToken()
                gate.countDown()

                assertRevokedWithoutBearer(issued.refresh)
            } finally {
                gate.countDown()
            }
        }
    }

    @Test
    fun `a revocation sent without being saved doesn't send the next login's access token`() {
        val issued = seedSession()
        val f = facade()
        hookPendingWrites { false }
        val started = startLogout(f)
        pinNextLoginToken()

        deliverResult(f, started, Activity.RESULT_OK, Intent())

        assertRevokedWithoutBearer(issued.refresh)
    }

    @Test
    fun `a revocation retried when the SDK returns to its domain doesn't send an access token`() {
        val refresh = kinde.issue().refresh
        client()
        pinNextLoginToken()
        store().savePendingRevocations("""[{"token":"$refresh","client_id":"${kinde.clientId}"}]""")

        // What startup and a switch back to this domain both call.
        KindeClient::class.java.getDeclaredMethod("initializeStoreData").apply { isAccessible = true }.invoke(client())

        assertRevokedWithoutBearer(refresh)
        assertTrue(awaitCondition { store().getPendingRevocations() == null })
    }

    @Test
    fun `a record that can't be read after one token is revoked keeps the tokens still waiting`() {
        val (first, second) = kinde.issue().refresh to kinde.issue().refresh
        val clientStore = KindeClient::class.java.getDeclaredField("store").apply { isAccessible = true }.get(client())
        val field = Store::class.java.getDeclaredField("authPrefs").apply { isAccessible = true }
        val real = field.get(clientStore) as SharedPreferences
        val failNextRead = java.util.concurrent.atomic.AtomicBoolean(false)
        field.set(clientStore, object : SharedPreferences by real {
            override fun getString(key: String?, defValue: String?) =
                if (key == "pending_revocation" && failNextRead.getAndSet(false)) "bm90IGVuY3J5cHRlZA==" else real.getString(key, defValue)
        })
        // The first token is revoked, then the record can't be read once; the second has to be retried.
        kinde.overrides["/oauth2/revoke"] = { request ->
            val sent = kinde.form(request)["token"]
            if (sent == first) failNextRead.set(true)
            okhttp3.mockwebserver.MockResponse().setResponseCode(if (sent == first) 200 else 503)
        }
        store().savePendingRevocations(
            """[{"token":"$first","client_id":"${kinde.clientId}"},{"token":"$second","client_id":"${kinde.clientId}"}]"""
        )
        KindeClient::class.java.getDeclaredMethod("initializeStoreData").apply { isAccessible = true }.invoke(client())
        assertTrue(awaitCondition { kinde.revokeRequests().size == 2 })
        idle()
        assertFalse("the failed read happened", failNextRead.get())
        assertTrue("waiting: ${pendingTokens()}", second in pendingTokens())

        kinde.overrides.remove("/oauth2/revoke")
        resetKindeClient()
        client()

        assertTrue("sent on the next launch", awaitCondition { store().getPendingRevocations() == null })
        assertFalse(second in kinde.validRefreshTokens)
    }
}
