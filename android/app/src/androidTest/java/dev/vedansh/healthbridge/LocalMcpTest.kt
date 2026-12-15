package dev.vedansh.healthbridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalMcpTest {
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

    private fun fixture(): Report {
        val date = LocalDate.of(2025, 1, 1)
        val request = ReportRequest("example.fixture", ZoneId.of("UTC"), DateSpan(date, date), setOf("steps"))
        val day = JSONObject().put("day", date.toString()).put("captured_at", "2025-01-02T00:00:00Z")
            .put("checked", JSONArray().put("steps"))
            .put("metrics", JSONObject().put("steps", JSONObject().put("total", 1234)))
        return Report(request, listOf(day))
    }

    @Test fun deviceTransportAndScope() = runBlocking {
        val session = PhoneMcp(fixture())
        val url = session.start()
        assertTrue(url.startsWith("http://127.0.0.1:"))
        fun rpc(method: String, params: JSONObject = JSONObject(), token: String = session.token,
                origin: String? = null, status: Int = 200): JSONObject {
            val input = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
            if (!method.startsWith("notifications/")) input.put("id", 1)
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", "2025-11-25")
                .post(input.toString().toRequestBody("application/json".toMediaType()))
            if (origin != null) request.header("Origin", origin)
            http.newCall(request.build()).execute().use {
                assertEquals(status, it.code)
                if (it.code != 200) return JSONObject()
                val content = JSONObject(it.body!!.string())
                assertFalse(content.toString(), content.has("error"))
                return content.getJSONObject("result")
            }
        }
        try {
            rpc("tools/list", token = "invalid", status = 401)
            rpc("tools/list", origin = "https://other.example.org", status = 403)
            val input = JSONObject().put("protocolVersion", "2025-11-25").put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "test").put("version", "1"))
            assertTrue(rpc("initialize", input).has("capabilities"))
            rpc("notifications/initialized", status = 202)
            val tools = rpc("tools/list").getJSONArray("tools")
            assertEquals(3, tools.length())
            for (i in 0 until tools.length()) {
                assertTrue(tools.getJSONObject(i).getJSONObject("annotations").getBoolean("readOnlyHint"))
            }
            fun invoke(name: String, args: JSONObject = JSONObject()) =
                rpc("tools/call", JSONObject().put("name", name).put("arguments", args))
            val observed = invoke("list_metrics").getJSONObject("structuredContent").getJSONArray("observed")
            assertEquals(1, observed.length())
            assertEquals("steps", observed.getString(0))
            assertTrue(invoke("get_report").getJSONObject("structuredContent").getString("report").contains("1234"))
            val daily = invoke("read_daily_metric", JSONObject().put("metric", "steps"))
            assertEquals(1234, daily.getJSONObject("structuredContent").getJSONArray("days")
                .getJSONObject(0).getJSONObject("value").getInt("total"))
            assertTrue(invoke("read_daily_metric", JSONObject().put("metric", "weight_kg")).getBoolean("isError"))
        } finally {
            session.stop()
        }
        val failure = runCatching { rpc("tools/list") }.exceptionOrNull()
        assertTrue("Endpoint should be closed", failure is IOException)
    }
}
