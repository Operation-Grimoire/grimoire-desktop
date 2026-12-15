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
