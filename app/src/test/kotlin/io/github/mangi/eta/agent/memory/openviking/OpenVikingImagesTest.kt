package io.github.mangi.eta.agent.memory.openviking

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.OpenVikingSettings
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OpenVikingImagesTest {
    private fun photo(): AgentModelClient.ModelImage {
        val rng = Random(42)
        val pixels = IntArray(960 * 720) { rng.nextInt() or 0xff000000.toInt() }
        val bitmap = Bitmap.createBitmap(pixels, 960, 720, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 96, it))
            it.toByteArray()
        }
        bitmap.recycle()
        return AgentModelClient.ModelImage(
            "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(bytes)}", "image/jpeg", bytes.size,
            source = "user_attach",
        )
    }

    @Test fun optInOnlyTakesBoundedReencodedUserAttachments() {
        val photo = photo()
        assertFalse(OpenVikingSettings().captureUserImages)
        assertTrue(OpenVikingImages.attachments(listOf(photo), false).isEmpty())
        val excluded = listOf(
            photo.copy(source = "tool"), photo.copy(source = "screen"), photo.copy(preserveOriginal = true),
            photo.copy(reference = "https://example.invalid/unsafe.jpg"), photo.copy(reference = "file:///private"),
            photo.copy(reference = "data:image/jpeg;base64,invalid!"),
        )
        assertTrue(OpenVikingImages.attachments(excluded, true).isEmpty())
        val selected = OpenVikingImages.attachments(excluded.take(5) + listOf(photo, photo, photo), true)
        assertEquals(2, selected.size)
        for (url in selected) {
            assertNotEquals(photo.reference, url)
            val bytes = Base64.getDecoder().decode(url.substringAfter(','))
            assertTrue(bytes.size <= 72 * 1024)
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            assertTrue(bitmap.width <= 640 && bitmap.height <= 640)
            bitmap.recycle()
            assertEquals("openviking_memory", OpenVikingImages.forModel(bytes).source)
        }
    }

    @Test fun largePhotoRowUsesNativePartsAndCannotBlockTextOrLeakItsSourceId() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            val repo = OpenVikingCaptureRepository(f.database, f.cipher, f.clock::get)
            val photo = photo()
            val images = OpenVikingImages.attachments(listOf(photo, photo), true)
            assertTrue(images.sumOf { it.length } > AddMessageRequest.TEXT_BATCH_BYTES)
            repo.stage(f.connection, "scope", "run", listOf(
                OpenVikingCaptureRepository.Input("private-id", "我的自行车", images, 1_000L),
                OpenVikingCaptureRepository.Input("second", "上个月入手的"),
            ))
            assertEquals(2, repo.finish(f.connection, "scope", "run", 0, "eta", null, includeImages = true))
            val session = f.database.openVikingDao().sessions(f.connection).single()
            val row = f.database.openVikingDao().pending(session.id).first()
            assertFalse(row.payloadCipher.toString(Charsets.ISO_8859_1).contains("base64"))
            val api = FakeOpenVikingApi()
            val settings = f.settings.copy(captureUserImages = true)
            api.batchFailure = OpenVikingApiException(OpenVikingErrorCode.NETWORK_ERROR)
            assertEquals(OpenVikingSyncOutcome.WAITING, f.coordinator.sync(settings, api, force = true))
            assertEquals(1, api.batches.get())
            assertTrue(api.uploaded.isEmpty())
            val retry = f.outbox.dao.activeOperations(f.connection).single()
            assertEquals("RETRY", retry.state)
            val wire = f.cipher.decrypt(retry.requestCipher,
                "${f.connection}:operations:${retry.id}:v1").toString(Charsets.UTF_8)
            assertFalse(wire.contains("private-id"))
            assertFalse(wire.contains("\"content\""))
            assertTrue(wire.contains("\"image_url\":{\"url\":\"data:image/jpeg;base64,"))
            val retried = FakeOpenVikingApi()
            f.coordinator.sync(settings, retried, force = true)
            assertEquals(2, retried.batches.get())
            assertEquals(2, retried.uploaded.size)
            val first = retried.uploaded.first()
            val parts = checkNotNull(first.parts)
            assertEquals("1970-01-01T00:00:01Z", first.createdAt)
            assertNull(first.content)
            assertEquals(listOf("text", "image_url", "image_url"), parts.map { it.type })
            assertEquals("我的自行车", parts.first().text)
            assertEquals(images, parts.mapNotNull { it.imageUrl?.url })
            assertEquals("上个月入手的", retried.uploaded.last().content)
        }
    }

    @Test fun optOutBetweenStageAndCompletionStripsImagesAndDropsEmptyMessages() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            val repo = OpenVikingCaptureRepository(f.database, f.cipher, f.clock::get)
            val images = OpenVikingImages.attachments(listOf(photo()), true)
            repo.stage(f.connection, "scope", "run", listOf(OpenVikingCaptureRepository.Input("a", "保留文字", images)))
            assertEquals(1, repo.finish(f.connection, "scope", "run", 0, "eta", null))
            repo.stage(f.connection, "scope", "run2", listOf(OpenVikingCaptureRepository.Input("b", "", images)))
            assertEquals(0, repo.finish(f.connection, "scope", "run2", 0, "eta", null))
            val api = FakeOpenVikingApi()
            f.coordinator.sync(f.settings, api)
            assertEquals("保留文字", api.uploaded.single().content)
            assertNull(api.uploaded.single().parts)
        }
    }
}
