package io.grimoire.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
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
        assertTrue(Base64.getDecoder().decode(url.substringAfter(",")).size <= 96 * 1024)
    }

    @Test
    fun nonImagesAreRejected() {
        val text = temp.newFile("notes.png").toPath().also { Files.writeString(it, "not an image") }
        assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(text) }
        assertThrows(IllegalArgumentException::class.java) { customCoverDataUrl(temp.root.toPath()) }
    }
}
