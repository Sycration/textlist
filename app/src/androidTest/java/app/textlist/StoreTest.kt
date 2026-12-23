package app.textlist

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class StoreTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as App
    private val store get() = app.store

    @Test fun onlySavedMessagesSurvive() {
        val t = "+15005550001"
        fun add(state: State = State.RECEIVED) = store.insert(t, t, "x", -1, state, listOf(Pdu.Part("text/x-vcard", "../../a.vcf", byteArrayOf(1))))
        val unread = add(); val read = add(); val saved = add(); val pending = add(State.DOWNLOADING)
        store.markRead(listOf(read, saved)); store.setSaved(saved, true)
        val file = store.message(read)!!.attachments.single().file
        assertTrue(file.canonicalPath.startsWith(File(app.filesDir, "attachments").canonicalPath) && file.exists())

        store.purge(setOf(t), false)
        assertNotNull("kept while open", store.message(read))
        store.purge(emptySet(), false)
        assertNull(store.message(read)); assertFalse(file.exists())
        assertNotNull(store.message(unread)); assertNotNull(store.message(pending))
        assertTrue(store.message(saved)!!.filed)

        store.setSaved(saved, false)
        store.purge(emptySet(), true)
        assertNotNull("kept while the saved list is open", store.message(saved))
        store.purge(emptySet(), false)
        assertNull(store.message(saved))
        store.delete(unread); store.delete(pending)
    }

    @Test fun incomingMultimedia() {
        val image = ByteArrayOutputStream().also { out ->
            val b = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
            Canvas(b).run { drawColor(Color.rgb(70, 130, 180)); drawCircle(600f, 400f, 250f, Paint().apply { color = Color.YELLOW }) }
            b.compress(Bitmap.CompressFormat.JPEG, 80, out)
        }.toByteArray()
        val video = File("/data/local/tmp/clip.mp4").takeIf { it.canRead() }?.readBytes()
        val parts = listOfNotNull(
            Pdu.Part("image/jpeg", "sun.jpg", image), video?.let { Pdu.Part("video/mp4", "clip.mp4", it) },
            Pdu.Part("application/pdf", "plan.pdf", "%PDF-1.4".toByteArray()), Pdu.Part("text/plain", "t.txt", "Look at this".toByteArray()),
        )
        fun receive(from: String, to: List<String>): Message {
            val id = store.insert(from, from, "", -1, State.DOWNLOADING, location = "http://x", txn = "t${System.nanoTime()}")
            app.messaging.accept(store.message(id)!!, Pdu.parse(Pdu.sendRequest("T", to, parts))!!)
            return store.message(id)!!
        }
        val single = receive("+15005550103", listOf("+15005559999"))
        assertEquals("+15005550103", single.thread)
        assertEquals("Look at this", single.body)
        assertArrayEquals(image, single.attachments[0].file.readBytes())
        val group = receive("+15005550104", listOf("+15005550105", "+15005550106"))
        assertEquals("+15005550104;+15005550105;+15005550106", group.thread)
    }

    /** Covers the notification, the download request and the detection of repeated notifications. */
    @Test fun pushIsStoredOnce() {
        val url = InstrumentationRegistry.getArguments().getString("mmsUrl") ?: "http://127.0.0.1/none"
        val txn = "P${System.nanoTime()}"
        val push = byteArrayOf(0x8C.toByte(), 0x82.toByte(), 0x98.toByte()) + txn.toByteArray() + 0 +
            byteArrayOf(0x8D.toByte(), 0x92.toByte(), 0x89.toByte(), 0x18, 0x80.toByte()) + "+15005550120/TYPE=PLMN".toByteArray() + 0 +
            byteArrayOf(0x83.toByte()) + url.toByteArray() + 0
        app.messaging.onMmsPush(push, -1)
        app.messaging.onMmsPush(push, -1)
        val m = store.messages("txn=?", txn).single()
        assertEquals("+15005550120", m.thread)
        assertFalse(m.read)
    }

    @Test fun retriedMessageIsNotStale() {
        val id = store.insert("+15005550002", null, "x", -1, State.SEND_FAILED)
        store.writableDatabase.execSQL("UPDATE message SET time=0, started=0 WHERE id=$id")
        store.setState(id, State.SENDING)
        store.failStaleTransfers()
        assertEquals(State.SENDING, store.message(id)!!.state)
        store.writableDatabase.execSQL("UPDATE message SET started=0 WHERE id=$id")
        store.failStaleTransfers()
        assertEquals(State.SEND_FAILED, store.message(id)!!.state)
        store.delete(id)
    }
}
