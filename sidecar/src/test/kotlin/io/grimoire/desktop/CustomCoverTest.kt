package io.grimoire.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.nio.file.Files
import java.util.Base64
import java.util.Random
import javax.imageio.ImageIO

class CustomCoverTest {
    @get:Rule val temp = TemporaryFolder()

    private fun png(width: Int, height: Int, noisy: Boolean = false) = temp.newFile().toPath().also { path ->
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        if (noisy) {
            val random = Random(7)
            for (x in 0 until width) for (y in 0 until height) image.setRGB(x, y, random.nextInt())
        }
        ImageIO.write(image, "png", path.toFile())
    }

    @Test
    fun smallImageIsKeptAsIs() {
        val path = png(20, 30)
        val url = customCoverDataUrl(path)
        assertTrue(url.startsWith("data:image/png;base64,"))
        assertEquals(Files.readAllBytes(path).toList(), Base64.getDecoder().decode(url.substringAfter(",")).toList())
    }

    @Test
    fun largeImageIsShrunkToAThumbnail() {
        val url = customCoverDataUrl(png(1200, 1800, noisy = true))
        assertTrue(url.startsWith("data:image/jpeg;base64,"))
        val bytes = Base64.getDecoder().decode(url.substringAfter(","))
        assertTrue(bytes.size <= 96 * 1024)
        val thumbnail = ImageIO.read(ByteArrayInputStream(bytes))
        assertTrue(thumbnail.width <= 256 && thumbnail.height <= 384)
    }

    @Test
    fun filesOverTwentyMegabytesAreRejected() {
        val big = temp.newFile("big.png").toPath()
        RandomAccessFile(big.toFile(), "rw").use { it.setLength(20L * 1024 * 1024 + 1) }
        val failure = assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(big) }
        assertEquals("The image must be smaller than 20 MB", failure.message)
    }

    @Test
    fun truncatedSmallImagesAreRejected() {
        val whole = Files.readAllBytes(png(20, 30))
        val truncated = temp.newFile("cut.png").toPath().also { Files.write(it, whole.copyOf(whole.size / 2)) }
        val failure = assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(truncated) }
        assertEquals("This image could not be read", failure.message)
    }

    @Test
    fun hugeDimensionsAreRejectedFromTheHeader() {
        // Only a header claiming 10000×10000: decoding it would need ~400 MB, so the size must come first.
        val header = ByteBuffer.allocate(13).putInt(10_000).putInt(10_000).put(byteArrayOf(8, 2, 0, 0, 0)).array()
        val crc = CRC32().apply { update("IHDR".toByteArray()); update(header) }.value.toInt()
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            ByteBuffer.allocate(4).putInt(13).array() + "IHDR".toByteArray() + header + ByteBuffer.allocate(4).putInt(crc).array()
        val path = temp.newFile("huge.png").toPath().also { Files.write(it, bytes) }
        val failure = assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(path) }
        assertEquals("The image is too large; use one under 64 megapixels", failure.message)
    }

    @Test
    fun webpIsNotAccepted() {
        val webp = temp.newFile("cover.webp").toPath().also {
            Files.write(it, "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1))
        }
        val failure = assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(webp) }
        assertEquals("Use a JPEG, PNG or GIF image", failure.message)
    }

    @Test
    fun nonImagesAreRejected() {
        val text = temp.newFile("notes.png").toPath().also { Files.writeString(it, "not an image") }
        assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(text) }
        assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(temp.root.toPath()) }
    }
}
