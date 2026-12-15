package com.highlightrecorder.upload.auth

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.highlightrecorder.BuildConfig
import com.highlightrecorder.testing.FakeDataStore
import com.highlightrecorder.upload.BaseUrlValidator
import com.highlightrecorder.upload.UploadSettingsAccess
import com.highlightrecorder.upload.UploadSettingsRepository
import com.highlightrecorder.upload.UploadSettingsUpdateResult
import java.io.FileNotFoundException
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * D-96：配对地址与配对码的真实性检查。
 *
 * 用两个受控 mock 站点：A = 设置里原先保存的旧地址，B = 用户刚在输入框里改的新地址。
 * 断言兑换请求发往哪个站点、各发了几次；保存失败时不得退回旧地址兑换新码。
 */
class PairingCoordinatorTest {

    private lateinit var siteA: MockWebServer
    private lateinit var siteB: MockWebServer
    private val exchanges = ArrayList<Pair<String, String>>() // (site, pair_code)
    private val saved = ArrayList<Pair<String, String>>() // (base, deviceName)

    // 配对业务使用 BaseUrlValidator 允许的公网 HTTPS 测试域名（rc/release 变体
    // 拒绝 loopback HTTP）；测试内拦截器把这些域名的请求转到本地 MockWebServer，
    // 只隔离传输，不改动任何生产地址校验或网络规则。
    private val oldSiteAddress = "https://old-drive.example.com"
    private val newSiteAddress = "https://new-drive.example.com"
    private val siteRouting = HashMap<String, MockWebServer>()

    @Before
    fun setUp() {
        exchanges.clear()
        saved.clear()
        siteA = MockWebServer()
        siteB = MockWebServer()
        siteRouting["old-drive.example.com"] = siteA
        siteRouting["new-drive.example.com"] = siteB
    }

    /** 仅测试夹具：把公网 HTTPS 测试域名的请求重写到本地 MockWebServer 的 loopback HTTP。 */
    private fun loopbackRoutingInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val server = siteRouting[request.url.host.lowercase()]
        if (server == null) {
            chain.proceed(request)
        } else {
            val local = server.url("/")
            val rewritten = request.newBuilder()
                .url(
                    request.url.newBuilder()
                        .scheme(local.scheme)
                        .host(local.host)
                        .port(local.port)
                        .build(),
                )
                .build()
            chain.proceed(rewritten)
        }
    }

    @After
    fun tearDown() {
        runCatching { siteA.shutdown() }
        runCatching { siteB.shutdown() }
    }

    private fun enqueueOk(server: MockWebServer, device: Int) {
        server.enqueue(
            MockResponse().addHeader("Content-Type", "application/json").setBody(
                """{"code":0,"data":{"device_token":"sdkt_test_$device","device_id":$device,"expires_in":3600,""" +
                    """"ingest_uri":"cloudreve://my/x","ingest_target_id":"v1:${"a".repeat(64)}",""" +
                    """"ingest_target_label":"岗位"}}""",
            ),
        )
    }

    private fun repo(serverUrl: String, writeFailure: Throwable? = null): UploadSettingsRepository {
        val prefs = emptyPreferences().toMutablePreferences().apply {
            this[stringPreferencesKey("upload_server_url")] = serverUrl
        }.toPreferences()
        return UploadSettingsRepository(FakeDataStore(initial = prefs, writeFailure = writeFailure))
    }

    private fun coordinator(repo: UploadSettingsAccess) = PairingCoordinator(
        settingsRepo = repo,
        exchangeAt = { base, code, name ->
            val client = DevicePairingClient(
                baseUrl = base,
                client = OkHttpClient.Builder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .addInterceptor(loopbackRoutingInterceptor())
                    .build(),
            )
            client.exchange(code, name)
        },
        save = { _, base, name -> saved += base.toString().trimEnd('/') to name },
    )

    private fun count(server: MockWebServer): Int {
        var n = 0
        while (true) n += if (server.takeRequest(200, TimeUnit.MILLISECONDS) != null) 1 else return n
    }

    // ---- 刚把地址改成 B 就提交：兑换只发往 B，旧站 A 一次都不发
    @Test
    fun `submitting right after changing the address exchanges only with the new site`() = runTest {
        siteA.start()
        siteB.start()
        val a = oldSiteAddress
        val b = newSiteAddress
        enqueueOk(siteB, 9501)
        val repo = repo(a)
        assertEquals("precondition: persisted address is the old site", a, repo.snapshot().serverUrl)

        val outcome = coordinator(repo).pair("0a1b2c3d4e", "test-phone-01", b)

        assertTrue(outcome is PairingCoordinator.Outcome.Success)
        assertEquals(b, (outcome as PairingCoordinator.Outcome.Success).base.toString().trimEnd('/'))
        assertEquals("new site received exactly one exchange", 1, count(siteB))
        assertEquals("old site must never receive the new pairing code", 0, count(siteA))
        assertEquals(b, repo.snapshot().serverUrl.trimEnd('/'))
        assertEquals(1, saved.size)
    }

    // ---- 地址保存失败：不向任何站点兑换（尤其不会退回旧地址 A）
    @Test
    fun `address save failure exchanges nothing and never falls back to the old site`() = runTest {
        siteA.start()
        siteB.start()
        val a = oldSiteAddress
        val b = newSiteAddress
        enqueueOk(siteA, 1)
        enqueueOk(siteB, 2)
        val repo = repo(a, writeFailure = FileNotFoundException("EACCES"))

        val outcome = coordinator(repo).pair("0a1b2c3d4e", "test-phone-01", b)

        assertTrue(outcome is PairingCoordinator.Outcome.Rejected)
        assertEquals(PairingCoordinator.Reason.ADDRESS_NOT_SAVED, (outcome as PairingCoordinator.Outcome.Rejected).reason)
        assertEquals(0, count(siteA))
        assertEquals(0, count(siteB))
        assertTrue("no credential saved", saved.isEmpty())
        assertEquals("old address untouched on failed save", a, repo.snapshot().serverUrl.trimEnd('/'))
    }

    // ---- 读回的持久化地址与刚提交的不一致：不兑换
    @Test
    fun `read back address mismatch refuses to exchange`() = runTest {
        siteA.start()
        siteB.start()
        val a = oldSiteAddress
        val b = newSiteAddress
        enqueueOk(siteA, 1)
        val bogus = object : UploadSettingsAccess {
            override suspend fun update(transform: (com.highlightrecorder.upload.UploadSettings) -> com.highlightrecorder.upload.UploadSettings) =
                UploadSettingsUpdateResult.Success
            override suspend fun snapshot() = com.highlightrecorder.upload.UploadSettings(serverUrl = a)
        }

        val outcome = coordinator(bogus).pair("0a1b2c3d4e", "test-phone-01", b)

        assertEquals(PairingCoordinator.Reason.ADDRESS_MISMATCH, (outcome as PairingCoordinator.Outcome.Rejected).reason)
        assertEquals(0, count(siteA))
        assertEquals(0, count(siteB))
        assertTrue(saved.isEmpty())
    }

    // ---- 配对码不完整或含非十六进制字符：不兑换
    @Test
    fun `incomplete or non hex pairing code is refused without any request`() = runTest {
        siteA.start()
        siteB.start()
        val a = oldSiteAddress
        val b = newSiteAddress
        val c = coordinator(repo(a))
        for (bad in listOf("0a1b2c3d", "0a1b2c3d4e5f", "0a1b2c3d4g", "0a1b2c3d4 ", "０a1b2c3d4e")) {
            val outcome = c.pair(bad, "test-phone-01", b)
            assertEquals("code=[$bad]", PairingCoordinator.Reason.BAD_CODE, (outcome as PairingCoordinator.Outcome.Rejected).reason)
        }
        assertEquals(0, count(siteA))
        assertEquals(0, count(siteB))
        assertTrue(saved.isEmpty())
    }

    // ---- 配对码规范：10 位十六进制；空白与大写被规范化
    @Test
    fun `pairing code normalization follows the issuing rule`() {
        assertEquals("0a1b2c3d4e", PairingCode.normalize(" 0A1B 2C3D 4E "))
        assertNull(PairingCode.normalize("0a1b2c3d4"))
        assertNull(PairingCode.normalize("0a1b2c3d4e0"))
        assertNull(PairingCode.normalize("0a1b2c3d4z"))
        assertNull(PairingCode.normalize(""))
    }

    // ---- 设备名为空：不兑换
    @Test
    fun `blank device name is refused without any request`() = runTest {
        siteB.start()
        val b = newSiteAddress
        val outcome = coordinator(repo("https://old.example.com")).pair("0a1b2c3d4e", "   ", b)

        assertEquals(PairingCoordinator.Reason.BAD_DEVICE_NAME, (outcome as PairingCoordinator.Outcome.Rejected).reason)
        assertEquals(0, count(siteB))
    }

    // ---- 服务端按设备名防冒领：名称不一致 → 403，不保存凭据，且只请求了核对过的地址
    @Test
    fun `server rejects a mismatching device name and nothing is saved`() = runTest {
        siteB.start()
        siteB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return if (body.contains("\"device_name\":\"expected-name\"")) {
                    MockResponse().addHeader("Content-Type", "application/json")
                        .setBody("""{"code":0,"data":{"device_token":"sdkt_ok","device_id":7,"expires_in":3600}}""")
                } else {
                    MockResponse().addHeader("Content-Type", "application/json")
                        .setBody("""{"code":40301,"msg":"device name mismatch"}""")
                }
            }
        }
        val b = newSiteAddress

        val outcome = coordinator(repo("https://old.example.com")).pair("0a1b2c3d4e", "wrong-name", b)

        assertTrue(outcome is PairingCoordinator.Outcome.Rejected)
        assertEquals(PairingCoordinator.Reason.EXCHANGE_FAILED, (outcome as PairingCoordinator.Outcome.Rejected).reason)
        assertTrue(outcome.message.contains("device name mismatch"))
        assertEquals(1, count(siteB))
        assertTrue(saved.isEmpty())
    }

    // ---- 兑换请求体里是规范化后的码与去空白的设备名
    @Test
    fun `exchange sends the normalized code and trimmed device name`() = runTest {
        siteB.start()
        enqueueOk(siteB, 3)
        val b = newSiteAddress

        val outcome = coordinator(repo("https://old.example.com")).pair(" 0A1B2C3D4E ", "  test-phone-01  ", b)

        assertTrue(outcome is PairingCoordinator.Outcome.Success)
        val req = siteB.takeRequest()
        assertEquals("/api/v4/sodayo/device/token", req.path)
        val body = req.body.readUtf8()
        assertTrue(body, body.contains("\"pair_code\":\"0a1b2c3d4e\""))
        assertTrue(body, body.contains("\"device_name\":\"test-phone-01\""))
        assertFalse(body, body.contains("0A1B"))
        assertNotNull(saved.single().second)
        assertEquals("test-phone-01", saved.single().second)
    }

    // ---- 反例：地址策略本身未被削弱。rc/release 必须拒绝 loopback HTTP，
    // 只有 debug 隔离旁路（BuildConfig.ALLOW_PRIVATE_BASE_URL）才放行。
    @Test
    fun `loopback http address is rejected outside the debug private url bypass`() = runTest {
        siteA.start()
        val loopback = siteA.url("/").toString().trimEnd('/')
        val bypass = BuildConfig.DEBUG && BuildConfig.ALLOW_PRIVATE_BASE_URL
        if (bypass) {
            assertNotNull("debug bypass should admit loopback http: $loopback", BaseUrlValidator.validate(loopback))
            enqueueOk(siteA, 42)
            val outcome = coordinator(repo(oldSiteAddress)).pair("0a1b2c3d4e", "test-phone-01", loopback)
            assertTrue(outcome is PairingCoordinator.Outcome.Success)
            assertEquals(1, count(siteA))
        } else {
            assertNull("rc/release must reject loopback http: $loopback", BaseUrlValidator.validate(loopback))
            val outcome = coordinator(repo(oldSiteAddress)).pair("0a1b2c3d4e", "test-phone-01", loopback)
            assertEquals(
                PairingCoordinator.Reason.BAD_ADDRESS,
                (outcome as PairingCoordinator.Outcome.Rejected).reason,
            )
            assertEquals(0, count(siteA))
            assertTrue("no credential saved", saved.isEmpty())
        }
    }
}
