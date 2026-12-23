/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.server

import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.runtime.CleanUpListener
import com.google.ai.edge.gallery.runtime.LlmModelHelper
import com.google.ai.edge.gallery.runtime.ResultListener
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ToolProvider
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drives [LlmHttpServer] over a real socket with a scripted model runtime. */
class LlmHttpServerStreamingTest {
  private val model = Model(name = "fake", instance = Any())
  private val stopCalled = CountDownLatch(1)
  private var server: LlmHttpServer? = null

  @After
  fun tearDown() {
    server?.stop()
    ServerModelHolder.clearIfMatches(model)
  }

  @Test
  fun firstTokenArrivesBeforeGenerationFinishes_evenWhenClientAcceptsGzip() {
    val release = CountDownLatch(1)
    start { result, _, _ ->
      thread {
        result("Hel", false, null)
        release.await()
        result("lo", true, null)
      }
    }

    val conn = post("/v1/chat/completions", CHAT_STREAM, "Accept-Encoding" to "gzip")
    assertEquals("text/event-stream", conn.contentType)
    val reader = conn.inputStream.bufferedReader()
    assertEquals("assistant", delta(reader.nextData()).getString("role"))
    // The model is still blocked on `release`, so this only passes if tokens are not buffered.
    assertEquals("Hel", delta(reader.nextData()).getString("content"))

    release.countDown()
    assertEquals("lo", delta(reader.nextData()).getString("content"))
  }

  @Test
  fun chatStreamFollowsOpenAiChunkFormat() {
    start { result, _, _ ->
      thread {
        result("Hé", false, null)
        result("<ctrl99>", false, null)
        result("llo", true, null)
      }
    }

    val data = post("/v1/chat/completions", CHAT_STREAM).allData()
    assertEquals("[DONE]", data.last())
    val chunks = data.dropLast(1).map { JSONObject(it) }
    assertEquals(1, chunks.map { it.getString("id") to it.getLong("created") }.distinct().size)
    assertTrue(chunks.all { it.getString("object") == "chat.completion.chunk" })
    assertEquals("Héllo", chunks.joinToString("") { delta(it.toString()).optString("content") })
    assertTrue(chunks.dropLast(1).all { choice(it).has("finish_reason") && choice(it).isNull("finish_reason") })
    assertEquals("stop", choice(chunks.last()).getString("finish_reason"))
    assertEquals(0, delta(chunks.last().toString()).length())
  }

  @Test
  fun textCompletionStreams() {
    start { result, _, _ ->
      thread {
        result("a", false, null)
        result("b", true, null)
      }
    }

    val data = post("/v1/completions", """{"prompt":"hi","stream":true}""").allData()
    assertEquals("[DONE]", data.last())
    val chunks = data.dropLast(1).map { JSONObject(it) }
    assertTrue(chunks.all { it.getString("object") == "text_completion" })
    assertEquals(listOf("a", "b", ""), chunks.map { choice(it).getString("text") })
    assertEquals("stop", choice(chunks.last()).getString("finish_reason"))
  }

  @Test
  fun errorBeforeFirstTokenIsAnHttp500() {
    start { _, onError, _ -> onError("needs foreground") }

    val conn = post("/v1/chat/completions", CHAT_STREAM)
    assertEquals(500, conn.responseCode)
    assertTrue(conn.errorStream.reader().readText().contains("needs foreground"))
  }

  @Test
  fun errorAfterFirstTokenIsSentInTheStream() {
    start { result, onError, _ ->
      result("x", false, null)
      onError("boom")
    }

    val data = post("/v1/chat/completions", CHAT_STREAM).allData()
    assertEquals("boom", JSONObject(data.last()).getJSONObject("error").getString("message"))
  }

  @Test
  fun clientDisconnectStopsGeneration() {
    start { result, _, scope ->
      scope.launch {
        while (true) {
          result("x", false, null)
          delay(20)
        }
      }
    }

    val conn = post("/v1/chat/completions", CHAT_STREAM)
    conn.inputStream.bufferedReader().nextData()
    conn.disconnect()
    assertTrue(stopCalled.await(5, TimeUnit.SECONDS))
  }

  @Test
  fun supersededInferenceEndsTheStreamWithoutStoppingTheNewerOne() {
    // AICoreModelHelper cancels the running job when a new request arrives and calls no listener.
    start { result, _, scope ->
      val job =
        scope.launch {
          result("x", false, null)
          awaitCancellation()
        }
      thread {
        Thread.sleep(200)
        job.cancel()
      }
    }

    val data = post("/v1/chat/completions", CHAT_STREAM).allData()
    assertTrue(JSONObject(data.last()).has("error"))
    assertFalse(stopCalled.await(300, TimeUnit.MILLISECONDS))
  }

  @Test
  fun withoutStreamFlagTheReplyIsStillOneJsonBody() {
    start { result, _, _ ->
      result("Hel", false, null)
      result("lo", true, null)
    }

    val conn = post("/v1/chat/completions", """{"messages":[{"role":"user","content":"hi"}]}""")
    val json = JSONObject(conn.inputStream.reader().readText())
    assertEquals("chat.completion", json.getString("object"))
    assertEquals("Hello", choice(json).getJSONObject("message").getString("content"))
  }

  // -- helpers ------------------------------------------------------------------------------------

  private fun start(infer: (ResultListener, (String) -> Unit, CoroutineScope) -> Unit) {
    ServerModelHolder.publish(model)
    server = LlmHttpServer(0) { FakeHelper(infer) }.also { it.start() }
  }

  private fun post(
    path: String,
    body: String,
    vararg headers: Pair<String, String>,
  ): HttpURLConnection {
    val conn = URL("http://127.0.0.1:${server!!.listeningPort}$path").openConnection() as HttpURLConnection
    conn.readTimeout = 5_000
    conn.doOutput = true
    conn.setRequestProperty("Content-Type", "application/json")
    headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
    conn.outputStream.use { it.write(body.toByteArray()) }
    return conn
  }

  private fun BufferedReader.nextData(): String =
    generateSequence { readLine() }.first { it.startsWith("data: ") }.removePrefix("data: ")

  private fun HttpURLConnection.allData(): List<String> =
    inputStream.bufferedReader().readLines().filter { it.startsWith("data: ") }.map { it.removePrefix("data: ") }

  private fun choice(json: JSONObject) = json.getJSONArray("choices").getJSONObject(0)

  private fun delta(data: String) = choice(JSONObject(data)).getJSONObject("delta")

  private inner class FakeHelper(
    private val infer: (ResultListener, (String) -> Unit, CoroutineScope) -> Unit
  ) : LlmModelHelper {
    override fun runInference(
      model: Model,
      input: String,
      resultListener: ResultListener,
      cleanUpListener: CleanUpListener,
      onError: (message: String) -> Unit,
      images: List<Bitmap>,
      audioClips: List<ByteArray>,
      coroutineScope: CoroutineScope?,
      extraContext: Map<String, String>?,
    ) = infer(resultListener, onError, coroutineScope!!)

    override fun stopResponse(model: Model) = stopCalled.countDown()

    override fun initialize(
      context: Context,
      model: Model,
      supportImage: Boolean,
      supportAudio: Boolean,
      onDone: (String) -> Unit,
      systemInstruction: Contents?,
      tools: List<ToolProvider>,
      enableConversationConstrainedDecoding: Boolean,
      coroutineScope: CoroutineScope?,
    ) = error("unused")

    override fun resetConversation(
      model: Model,
      supportImage: Boolean,
      supportAudio: Boolean,
      systemInstruction: Contents?,
      tools: List<ToolProvider>,
      enableConversationConstrainedDecoding: Boolean,
    ) = error("unused")

    override fun cleanUp(model: Model, onDone: () -> Unit) = error("unused")
  }

  private companion object {
    const val CHAT_STREAM = """{"messages":[{"role":"user","content":"hi"}],"stream":true}"""
  }
}
